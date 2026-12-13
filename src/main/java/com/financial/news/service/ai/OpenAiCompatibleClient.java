package com.financial.news.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.sse.EventSource;
import okhttp3.sse.EventSourceListener;
import okhttp3.sse.EventSources;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * OpenAI 兼容接口直连客户端
 *
 * <p>思考型模型（MiMo / DeepSeek-R1 等）在流式 delta 中以 {@code reasoning_content} 字段
 * 返回思考链，而 langchain4j 0.35 依赖的 openai4j 不映射该字段，反序列化时会静默丢弃，
 * 导致前端在模型思考期间收不到任何数据。因此 AI 对话链路绕开 langchain4j 直连 HTTP，
 * 同时解析 {@code reasoning_content} 与 {@code content}。</p>
 *
 * <p>多轮对话回传历史时只回传 user/assistant 的 {@code content}，
 * 不回传 {@code reasoning_content}（思考链不属于对话上下文）。</p>
 */
@Slf4j
@Component
public class OpenAiCompatibleClient {

    /** 对话入参：role 固定小写（user/assistant/system），内容为纯文本 */
    public record ChatParam(String role, String content) {}

    /** 搜索引用来源（MiMo web_search 的 url_citation 注解归一化） */
    public record Source(String title, String url, String summary, String siteName,
                         String publishTime, String logoUrl) {}

    /** 一次完成的对话结果：正文、思考链与搜索来源（后两者可能为空） */
    public record ChatResult(String content, String reasoning, List<Source> sources) {}

    /**
     * 流式回调。回调内抛出的任何异常都会中止上游请求并以该异常结束 {@link #stream}，
     * 用于持久化失败或主动取消时终止生成；浏览器连接不属于这个生命周期。
     */
    public interface StreamCallback {
        /** 思考链增量（reasoning_content） */
        default void onReasoning(String delta) {}

        /** 正文增量（content） */
        default void onContent(String delta) {}

        /** 搜索引用来源（web_search 首包 annotations，一次性全量） */
        default void onSources(List<Source> sources) {}
    }

    /** Explicit cancellation also works during silent reasoning, before the next token arrives. */
    public static class StreamCancellation {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicReference<Runnable> stop = new AtomicReference<>();
        public boolean isCancelled() { return cancelled.get(); }
        public void cancel() {
            cancelled.set(true);
            Runnable action = stop.get();
            if (action != null) action.run();
        }
        private void attach(Runnable action) {
            stop.set(action);
            if (cancelled.get()) action.run();
        }
        private void detach() { stop.set(null); }
    }

    /** 上游调用失败，消息只包含可记录的诊断信息。 */
    public static class AiRemoteException extends RuntimeException {
        public AiRemoteException(String message) { super(message); }
        public AiRemoteException(String message, Throwable cause) { super(message, cause); }
    }

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final int ERROR_BODY_LIMIT_BYTES = 4096;
    private static final Pattern PROVIDER_ERROR_CODE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}");
    /** 后台上游调用上限，独立于浏览器订阅超时。 */
    private static final long STREAM_AWAIT_SECONDS = 280;

    @Value("${ai.api-key:}") private String apiKey;
    @Value("${ai.api-base-url:https://api.openai.com/v1}") private String apiBaseUrl;
    @Value("${ai.model:gpt-3.5-turbo}") private String model;
    @Value("${ai.max-tokens:2000}") private int maxTokens;
    @Value("${ai.temperature:0.7}") private double temperature;
    /** 联网搜索可使用与默认对话不同的模型。 */
    @Value("${ai.web-search.model:mimo-v2.6-pro}") private String webSearchModel;
    @Value("${ai.web-search.max-keyword:3}") private int webSearchMaxKeyword;
    /** false=意图识别（模型自行判断是否搜索，省钱）；true=强制每次搜索 */
    @Value("${ai.web-search.force-search:false}") private boolean webSearchForce;

    private final ObjectMapper mapper = new ObjectMapper();
    private volatile OkHttpClient httpClient;

    /** 连接 15s / 读 240s（思考期间 reasoning 增量持续到达会不断重置）；callTimeout 由各方法按需覆盖 */
    private OkHttpClient client() {
        if (httpClient == null) {
            synchronized (this) {
                if (httpClient == null) {
                    httpClient = new OkHttpClient.Builder()
                            .connectTimeout(15, TimeUnit.SECONDS)
                            .readTimeout(240, TimeUnit.SECONDS)
                            .writeTimeout(15, TimeUnit.SECONDS)
                            .build();
                }
            }
        }
        return httpClient;
    }

    /**
     * 非流式对话，阻塞至完整响应。
     * callTimeout 60s 覆盖整个请求周期，与旧 langchain4j 非流式超时一致。
     *
     * @param webSearch true 时启用 MiMo Web Search 插件（tools: web_search）
     */
    public ChatResult chat(List<ChatParam> messages, boolean webSearch) {
        return chat(messages, webSearch, maxTokens, temperature);
    }

    /** 供分类、摘要等内部任务覆盖生成参数，不影响用户对话的全局参数。 */
    public ChatResult chat(List<ChatParam> messages, boolean webSearch, int requestMaxTokens,
                           double requestTemperature) {
        Request request = buildRequest(messages, false, webSearch, requestMaxTokens, requestTemperature);
        OkHttpClient callScoped = client().newBuilder()
                .callTimeout(60, TimeUnit.SECONDS)
                .build();
        try (Response response = callScoped.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw httpFailure(response);
            }
            if (response.body() == null) {
                throw new AiRemoteException("AI 上游响应体为空, httpStatus=" + response.code());
            }
            JsonNode message = mapper.readTree(response.body().string())
                    .path("choices").path(0).path("message");
            return new ChatResult(
                    message.path("content").asText(""),
                    message.path("reasoning_content").asText(""),
                    parseAnnotations(message.path("annotations")));
        } catch (IOException e) {
            throw new AiRemoteException("AI 接口调用失败, cause=" + e.getClass().getSimpleName(), e);
        }
    }

    /**
     * 流式对话，阻塞至生成完成；思考链与正文增量通过 callback 逐段推送。
     * 上游失败或 callback 抛异常时中止请求并以异常结束。
     */
    public ChatResult stream(List<ChatParam> messages, StreamCallback callback, boolean webSearch) {
        return stream(messages, callback, webSearch, new StreamCancellation());
    }

    public ChatResult stream(List<ChatParam> messages, StreamCallback callback, boolean webSearch,
                             StreamCancellation cancellation) {
        if (cancellation.isCancelled()) throw new AiRemoteException("AI 生成已取消");
        Request request = buildRequest(messages, true, webSearch, maxTokens, temperature);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        List<Source> sources = new ArrayList<>();
        AtomicBoolean completed = new AtomicBoolean();

        EventSourceListener listener = new EventSourceListener() {
            @Override
            public void onEvent(EventSource source, String id, String type, String data) {
                try {
                    if (cancellation.isCancelled()) { source.cancel(); done.countDown(); return; }
                    if ("[DONE]".equals(data.trim())) {
                        completed.set(true);
                        done.countDown();
                        source.cancel();
                        return;
                    }
                    JsonNode chunk = mapper.readTree(data);
                    if (chunk.has("error")) {
                        throw new AiRemoteException("AI 上游流返回错误" + providerErrorCode(chunk));
                    }
                    JsonNode choice = chunk.path("choices").path(0);
                    JsonNode delta = choice.path("delta");
                    // 部分 OpenAI 兼容实现（vLLM/中转站）最后会发一个 choices 为空的 usage 块，path() 天然跳过
                    String reasoningDelta = delta.path("reasoning_content").asText("");
                    if (!reasoningDelta.isEmpty()) {
                        reasoning.append(reasoningDelta);
                        callback.onReasoning(reasoningDelta);
                    }
                    String contentDelta = delta.path("content").asText("");
                    if (!contentDelta.isEmpty()) {
                        content.append(contentDelta);
                        callback.onContent(contentDelta);
                    }
                    // web_search 开启时搜索来源随首个含 annotations 的分片一次性返回
                    List<Source> chunkSources = parseAnnotations(delta.path("annotations"));
                    if (!chunkSources.isEmpty()) {
                        sources.addAll(chunkSources);
                        callback.onSources(List.copyOf(chunkSources));
                    }
                    if (!choice.path("finish_reason").isMissingNode() && !choice.path("finish_reason").isNull()) {
                        completed.set(true);
                    }
                } catch (Exception e) {
                    // 持久化失败、停止或响应体畸形：中止上游，向调用方透传。
                    failure.compareAndSet(null, e);
                    done.countDown();
                    source.cancel();
                }
            }

            @Override
            public void onClosed(EventSource source) {
                if (!completed.get() && !cancellation.isCancelled()) {
                    failure.compareAndSet(null, new AiRemoteException("AI 上游流在完成前中断"));
                }
                done.countDown();
            }

            @Override
            public void onFailure(EventSource source, Throwable t, Response response) {
                try {
                    failure.compareAndSet(null, streamFailure(t, response));
                } catch (RuntimeException e) {
                    failure.compareAndSet(null, e);
                } finally {
                    done.countDown();
                }
            }
        };

        EventSource eventSource = EventSources.createFactory(client()).newEventSource(request, listener);
        cancellation.attach(() -> { eventSource.cancel(); done.countDown(); });
        try {
            if (!done.await(STREAM_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                eventSource.cancel();
                throw new AiRemoteException("AI 流式响应等待超时");
            }
        } catch (InterruptedException e) {
            eventSource.cancel();
            Thread.currentThread().interrupt();
            throw new AiRemoteException("AI 流式响应等待被中断", e);
        } finally {
            cancellation.detach();
        }

        if (cancellation.isCancelled()) throw new AiRemoteException("AI 生成已取消");

        Throwable t = failure.get();
        if (t instanceof AiRemoteException ae) {
            throw ae;
        }
        if (t != null) {
            throw new AiRemoteException("AI 流式处理失败, cause=" + t.getClass().getSimpleName(), t);
        }
        return new ChatResult(content.toString(), reasoning.toString(), List.copyOf(sources));
    }

    private Request buildRequest(List<ChatParam> messages, boolean stream, boolean webSearch,
                                 int requestMaxTokens, double requestTemperature) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", webSearch ? webSearchModel : model);
        body.put("stream", stream);
        body.put("max_tokens", requestMaxTokens);
        body.put("temperature", requestTemperature);
        if (webSearch) {
            // MiMo Web Search 插件：tools.web_search + tool_choice=auto
            ObjectNode tool = body.putArray("tools").addObject();
            tool.put("type", "web_search");
            tool.put("max_keyword", webSearchMaxKeyword);
            tool.put("force_search", webSearchForce);
            body.put("tool_choice", "auto");
        }
        ArrayNode arr = body.putArray("messages");
        for (ChatParam m : messages) {
            ObjectNode node = arr.addObject();
            node.put("role", m.role());
            node.put("content", m.content());
        }
        return new Request.Builder()
                .url(apiBaseUrl.replaceAll("/$", "") + "/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .post(RequestBody.create(body.toString(), JSON))
                .build();
    }

    /**
     * 归一化 web_search 引用来源。标准形态为
     * {@code {type:"url_citation", url_citation:{url,title,summary,site_name,publish_time,logo_url}}}，
     * 部分实现会拍平在注解节点上，两种都兼容。
     */
    private List<Source> parseAnnotations(JsonNode annotations) {
        if (annotations == null || !annotations.isArray() || annotations.isEmpty()) {
            return List.of();
        }
        List<Source> result = new ArrayList<>();
        for (JsonNode ann : annotations) {
            JsonNode c = ann.path("url_citation");
            if (c.isMissingNode() || c.isNull()) {
                c = ann;
            }
            String url = c.path("url").asText("");
            if (url.isEmpty()) {
                continue;
            }
            result.add(new Source(
                    c.path("title").asText(""),
                    url,
                    c.path("summary").asText(""),
                    c.path("site_name").asText(""),
                    c.path("publish_time").asText(""),
                    c.path("logo_url").asText("")));
        }
        return result;
    }

    private AiRemoteException streamFailure(Throwable cause, Response response) {
        String causeDetail = cause == null ? "" : ", cause=" + cause.getClass().getSimpleName();
        if (response == null) {
            return new AiRemoteException("AI 流式接口连接失败" + causeDetail, cause);
        }
        if (!response.isSuccessful()) {
            return httpFailure(response);
        }
        MediaType contentType = MediaType.parse(response.header("Content-Type", ""));
        if (contentType == null || !"text".equals(contentType.type()) || !"event-stream".equals(contentType.subtype())) {
            return new AiRemoteException("AI 上游响应类型不是 text/event-stream, httpStatus=" + response.code(), cause);
        }
        return new AiRemoteException("AI 上游流读取失败, httpStatus=" + response.code() + causeDetail, cause);
    }

    private AiRemoteException httpFailure(Response response) {
        String diagnostic = "AI 上游拒绝请求, httpStatus=" + response.code();
        if (response.body() != null) {
            try {
                JsonNode body = mapper.readTree(response.peekBody(ERROR_BODY_LIMIT_BYTES).string());
                diagnostic += providerErrorCode(body);
            } catch (IOException ignored) {
                // 状态码仍可用于诊断，响应体可能为空、被截断或不是 JSON。
            }
        }
        return new AiRemoteException(diagnostic);
    }

    private String providerErrorCode(JsonNode body) {
        if (body == null) return "";
        JsonNode error = body.path("error");
        String code = error.path("code").asText("");
        if (code.isEmpty()) code = error.path("type").asText("");
        if (code.isEmpty()) code = body.path("code").asText("");
        if (!PROVIDER_ERROR_CODE.matcher(code).matches() || (apiKey != null && !apiKey.isBlank() && code.contains(apiKey))) {
            return "";
        }
        return ", providerCode=" + code;
    }
}
