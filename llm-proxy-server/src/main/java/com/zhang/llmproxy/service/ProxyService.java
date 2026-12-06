package com.zhang.llmproxy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.common.ApiError;
import com.zhang.llmproxy.common.ApiErrors;
import com.zhang.llmproxy.common.ClientFormat;
import com.zhang.llmproxy.common.HttpResponses;
import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.metrics.ProxyMetrics;
import com.zhang.llmproxy.plugin.PluginExchangeImpl;
import com.zhang.llmproxy.plugin.PluginManager;
import com.zhang.llmproxy.plugin.api.PluginRejectionException;
import com.zhang.llmproxy.router.ModelTarget;
import com.zhang.llmproxy.router.ProviderTarget;
import com.zhang.llmproxy.router.ProxyConfig;
import com.zhang.llmproxy.router.RouterRegistry;
import com.zhang.llmproxy.router.SessionKeys;
import com.zhang.llmproxy.router.UpstreamFailure;
import com.zhang.llmproxy.translate.AnthropicToOpenAiRequest;
import com.zhang.llmproxy.translate.OpenAiStreamAggregator;
import com.zhang.llmproxy.translate.OpenAiToAnthropicResponse;
import com.zhang.llmproxy.translate.OpenAiToAnthropicStream;
import com.zhang.llmproxy.translate.TokenEstimator;
import com.zhang.llmproxy.translate.TokenUsage;
import com.zhang.llmproxy.upstream.SseEvent;
import com.zhang.llmproxy.upstream.SseReader;
import com.zhang.llmproxy.upstream.UpstreamClient;
import com.zhang.llmproxy.util.JsonUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.Header;
import org.apache.http.HttpEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 对话请求的转发流程：解析模型 → 挑选上游 → 逐个尝试（失败则转移）→ 按客户端使用的规范写出响应。
 * <p>
 * 故障转移的边界是“响应尚未提交给客户端”：非流式请求在完整拿到上游响应之前都不会提交；
 * 流式请求会先把上游最开始的若干事件攒在内存里，等到第一个真正带内容的 chunk 才提交，
 * 之前的上游错误（HTTP 错误、连接失败、首个事件就是 error、空响应）都可以换上游重试
 */
@Slf4j
@Service
public class ProxyService {

    /**
     * 读取上游错误响应体的上限（字节）
     */
    private static final int ERROR_BODY_LIMIT = 64 * 1024;

    /**
     * 客户端提前断开连接时用于日志和指标的状态码，沿用 nginx 的惯例
     */
    private static final int CLIENT_CLOSED_STATUS = 499;

    private static final String PROVIDER_HEADER = "X-LLM-Proxy-Provider";

    @Autowired
    private RouterRegistry routerRegistry;

    @Autowired
    private UpstreamClient upstreamClient;

    @Autowired
    private ProxyMetrics metrics;

    @Autowired
    private PluginManager pluginManager;

    public void proxy(ClientFormat format, HttpServletRequest servletRequest, HttpServletResponse servletResponse) {
        Exchange exchange = new Exchange(format, servletRequest, servletResponse);
        try {
            doProxy(exchange);
        } catch (ClientAbortException e) {
            exchange.outcome = ProxyMetrics.OUTCOME_CLIENT_ABORTED;
            exchange.status = CLIENT_CLOSED_STATUS;
            log.debug("客户端提前断开连接 {} {} model={}", method(exchange), exchange.request.getRequestURI(), exchange.model);
        } catch (StreamInterruptedException e) {
            // 错误已经通过流告知客户端，失败的尝试也已经记录，这里只需要收尾
        } catch (RuntimeException e) {
            exchange.fail(500, e.getMessage());
            writeSafely(exchange, ApiErrors.internal("llm-proxy internal error"));
            log.error("代理请求异常 {} model={}", exchange.request.getRequestURI(), exchange.model, e);
        } finally {
            finish(exchange);
        }
    }

    /**
     * POST /v1/messages/count_tokens。上游是 OpenAI 规范的接口，没有精确计数的能力，按字符数估算
     */
    public void countTokens(HttpServletRequest servletRequest, HttpServletResponse servletResponse) throws IOException {
        ObjectNode body = readJsonObject(servletRequest);
        if (body == null || JsonUtils.isBlank(JsonUtils.text(body, "model")) || !body.path("messages").isArray()) {
            ApiErrors.write(servletResponse, ClientFormat.ANTHROPIC,
                    ApiErrors.badRequest("Request body must be a JSON object containing 'model' and 'messages'"));
            return;
        }
        ObjectNode result = JsonUtils.object();
        result.put("input_tokens", TokenEstimator.estimate(body));
        HttpResponses.writeJson(servletResponse, 200, result);
    }

    private void doProxy(Exchange exchange) {
        ObjectNode body = readJsonObject(exchange.request);
        if (body == null) {
            exchange.fail(400, "Request body must be a valid JSON object");
            writeSafely(exchange, ApiErrors.badRequest("Request body must be a valid JSON object"));
            return;
        }
        String model = JsonUtils.text(body, "model").trim();
        if (model.isEmpty()) {
            exchange.fail(400, "'model' is a required property");
            writeSafely(exchange, ApiErrors.badRequest("'model' is a required property"));
            return;
        }
        exchange.model = model;
        exchange.stream = body.path("stream").asBoolean(false);
        exchange.pluginView.update(model, exchange.stream);

        if (pluginManager.available()) {
            try {
                pluginManager.onRequest(exchange.pluginView, body);
            } catch (PluginRejectionException e) {
                exchange.fail(e.getStatus(), e.getMessage());
                writeSafely(exchange, ApiErrors.rejected(e.getStatus(), e.getMessage()));
                return;
            }
            // 插件可能改写了 model 与 stream（改 model 会改变路由），重新读取保持一致
            String rewritten = JsonUtils.text(body, "model").trim();
            if (rewritten.isEmpty()) {
                exchange.fail(400, "'model' is a required property");
                writeSafely(exchange, ApiErrors.badRequest("'model' is a required property"));
                return;
            }
            model = rewritten;
            exchange.model = model;
            exchange.stream = body.path("stream").asBoolean(false);
            exchange.pluginView.update(exchange.model, exchange.stream);
        }

        ProxyConfig config = routerRegistry.current();
        if (config.getRoutingTable().candidates(model).isEmpty()) {
            exchange.unresolved = true;
            exchange.fail(404, "模型不存在: " + model);
            writeSafely(exchange, ApiErrors.modelNotFound(model));
            return;
        }
        exchange.sessionKey = routerRegistry.isAffinityEnabled(config)
                ? SessionKeys.resolve(exchange.request.getHeader(SessionKeys.HEADER), body, exchange.format)
                : null;
        List<ModelTarget> plan = routerRegistry.plan(model, exchange.sessionKey);
        int maxAttempts = config.getProperties().getRouting().getMaxAttempts();
        int attempts = maxAttempts <= 0 ? plan.size() : Math.min(maxAttempts, plan.size());

        UpstreamFailure lastFailure = null;
        for (int i = 0; i < attempts; i++) {
            ModelTarget target = plan.get(i);
            exchange.provider = target.getProvider().getName();
            exchange.attempts++;
            UpstreamFailure failure = attempt(exchange, body, config, target, i == attempts - 1);
            if (failure == null) {
                routerRegistry.onSuccess(target, exchange.sessionKey);
                return;
            }
            lastFailure = failure;
            routerRegistry.onFailure(target, exchange.sessionKey, failure);
            if (!failure.isRetryable()) {
                break;
            }
        }
        exchange.fail(lastFailure.getClientStatus(), lastFailure.getMessage());
        try {
            ApiErrors.writeUpstream(exchange.response, exchange.format, lastFailure);
        } catch (IOException e) {
            throw new ClientAbortException(e);
        }
    }

    /**
     * 在一个上游上尝试一次。返回 null 表示已经把成功的响应写给客户端；
     * 返回失败信息表示还没有给客户端任何内容，可以换上游（或就此结束）
     */
    private UpstreamFailure attempt(Exchange exchange, ObjectNode clientBody, ProxyConfig config, ModelTarget target,
                                    boolean lastAttempt) {
        ProviderTarget provider = target.getProvider();
        exchange.pluginView.setUpstream(provider.getName(), target.getUpstreamModel());
        ObjectNode upstreamBody = exchange.format == ClientFormat.OPENAI
                ? openAiUpstreamBody(clientBody, target.getUpstreamModel())
                : AnthropicToOpenAiRequest.translate(clientBody, provider, target.getUpstreamModel(), exchange.stream);
        byte[] payload = JsonUtils.writeBytes(upstreamBody);
        long attemptStart = System.nanoTime();
        provider.getInFlight().incrementAndGet();
        // 上游请求头：按上游配置构造，插件可在发出去之前增删改（每次尝试都会触发）
        Map<String, String> upstreamHeaders = upstreamClient.upstreamHeaders(provider, exchange.stream);
        if (pluginManager.available()) {
            pluginManager.onUpstreamRequest(exchange.pluginView, upstreamHeaders);
        }
        CloseableHttpResponse upstream = null;
        try {
            try {
                upstream = upstreamClient.execute(provider, payload, exchange.stream, upstreamHeaders);
            } catch (IOException e) {
                return failAttempt(exchange, target, UpstreamFailure.io(e), attemptStart);
            }
            int status = upstream.getStatusLine().getStatusCode();
            if (status < 200 || status >= 300) {
                String rawBody;
                try {
                    rawBody = readLimited(upstream);
                } catch (IOException e) {
                    return failAttempt(exchange, target, UpstreamFailure.io(e), attemptStart);
                }
                boolean retryable = config.getProperties().getRouting().isRetryOnStatus(status);
                return failAttempt(exchange, target,
                        UpstreamFailure.http(status, rawBody, retryAfter(upstream), retryable), attemptStart);
            }
            // 只透出成功那次上游的响应头，失败尝试的响应头不带到客户端
            forwardUpstreamHeaders(exchange, upstream);
            exchange.writer.setHeader(PROVIDER_HEADER, provider.getName());
            UpstreamFailure failure;
            try {
                failure = exchange.stream
                        ? streamResponse(exchange, target, upstream, lastAttempt, config, attemptStart)
                        : nonStreamResponse(exchange, target, upstream, config);
            } catch (IOException e) {
                if (exchange.writer.isCommitted()) {
                    throw interrupted(exchange, target, UpstreamFailure.io(e), attemptStart);
                }
                return failAttempt(exchange, target, UpstreamFailure.io(e), attemptStart);
            }
            if (failure != null) {
                return failAttempt(exchange, target, failure, attemptStart);
            }
            metrics.recordAttempt(provider.getName(), exchange.model, target.getUpstreamModel(),
                    ProxyMetrics.OUTCOME_SUCCESS, status, null, System.nanoTime() - attemptStart);
            return null;
        } finally {
            closeQuietly(upstream);
            provider.getInFlight().decrementAndGet();
        }
    }

    /**
     * OpenAI 规范的请求原样透传，只把 model 换成上游的模型名，客户端带的其它参数全部保留
     */
    private static ObjectNode openAiUpstreamBody(ObjectNode clientBody, String upstreamModel) {
        ObjectNode upstreamBody = clientBody.deepCopy();
        upstreamBody.put("model", upstreamModel);
        return upstreamBody;
    }

    private UpstreamFailure nonStreamResponse(Exchange exchange, ModelTarget target, CloseableHttpResponse upstream,
                                              ProxyConfig config) throws IOException {
        HttpEntity entity = upstream.getEntity();
        if (entity == null) {
            return UpstreamFailure.invalidResponse("响应没有正文");
        }
        byte[] raw = readFully(entity.getContent());
        JsonNode node = JsonUtils.parse(raw);
        boolean eventStream = isEventStream(entity) || node == null && looksLikeSse(raw);
        if (eventStream) {
            // 上游没有理会 stream=false，按流式返回了：聚合成一个完整对象
            node = OpenAiStreamAggregator.aggregate(new String(raw, StandardCharsets.UTF_8));
            raw = JsonUtils.writeBytes(node);
        }
        if (node == null || !node.isObject() || !node.has("choices")) {
            if (node != null && node.isObject() && node.hasNonNull("error")) {
                return UpstreamFailure.streamError(node.get("error"), config.getProperties().getRouting());
            }
            return UpstreamFailure.invalidResponse("不是 chat.completion 对象");
        }
        exchange.usage = TokenUsage.fromOpenAi(node.get("usage"));
        boolean rewriteModel = isRewriteModel(config);
        if (pluginManager.available()) {
            // 插件看到的是内部统一的 OpenAI 规范响应，Anthropic 客户端的转换在其之后
            pluginManager.onResponse(exchange.pluginView, (ObjectNode) node);
            raw = JsonUtils.writeBytes(node);
        }
        if (exchange.format == ClientFormat.OPENAI) {
            if (rewriteModel) {
                ((ObjectNode) node).put("model", exchange.model);
                raw = JsonUtils.writeBytes(node);
            }
            exchange.writer.writeJson(200, raw);
        } else {
            exchange.writer.writeJson(200, JsonUtils.writeBytes(
                    OpenAiToAnthropicResponse.toMessage(node, exchange.model, rewriteModel)));
        }
        return null;
    }

    private UpstreamFailure streamResponse(Exchange exchange, ModelTarget target, CloseableHttpResponse upstream,
                                           boolean lastAttempt, ProxyConfig config, long attemptStart) throws IOException {
        HttpEntity entity = upstream.getEntity();
        if (entity == null) {
            return UpstreamFailure.invalidResponse("响应没有正文");
        }
        boolean rewriteModel = isRewriteModel(config);
        if (!isEventStream(entity)) {
            return streamFromCompleteResponse(exchange, entity, config, rewriteModel);
        }

        SseReader sseReader = new SseReader(entity.getContent());
        List<SseEvent> held = new ArrayList<>();
        // Anthropic 规范的流要经过一个有状态的转换器；OpenAI 规范的流原样透传
        OpenAiToAnthropicStream converter = exchange.format == ClientFormat.ANTHROPIC
                ? new OpenAiToAnthropicStream(exchange.model, rewriteModel) : null;
        // 上游给出的结束标记（data: [DONE]），流结束时原样转发
        SseEvent done = null;
        try {
            SseEvent event;
            while ((event = sseReader.next()) != null) {
                if (event.isComment()) {
                    if (exchange.writer.isCommitted()) {
                        forwardComment(exchange, event);
                    } else {
                        held.add(event);
                    }
                    continue;
                }
                if (event.getData().trim().isEmpty()) {
                    continue;
                }
                if (event.isDone()) {
                    done = event;
                    break;
                }
                JsonNode node = JsonUtils.parse(event.getData());
                if (node != null && node.isObject() && node.hasNonNull("error")) {
                    UpstreamFailure failure = UpstreamFailure.streamError(node.get("error"), config.getProperties().getRouting());
                    if (exchange.writer.isCommitted()) {
                        throw interrupted(exchange, target, failure, attemptStart);
                    }
                    return failure;
                }
                if (node != null && node.hasNonNull("usage")) {
                    exchange.usage = TokenUsage.fromOpenAi(node.get("usage"));
                }
                if (!exchange.writer.isCommitted()) {
                    if (!hasContentDelta(node)) {
                        // 只有角色、空内容等信息，先攒着，等第一个真正带内容的 chunk 再提交响应
                        held.add(event);
                        continue;
                    }
                    commitStream(exchange, held, converter, rewriteModel);
                    held.clear();
                }
                forwardEvent(exchange, event, node, converter, rewriteModel);
            }
        } catch (IOException e) {
            if (exchange.writer.isCommitted()) {
                throw interrupted(exchange, target, UpstreamFailure.io(e), attemptStart);
            }
            throw e;
        }
        if (!exchange.writer.isCommitted()) {
            // 上游的流已经结束，却没有产出任何内容
            if (!lastAttempt) {
                return UpstreamFailure.emptyStream();
            }
            // 已经是最后一个上游：把上游给出的（空）结果原样交给客户端
            commitStream(exchange, held, converter, rewriteModel);
        }
        if (converter != null) {
            for (String frame : converter.finish()) {
                exchange.writer.writeSse(frame);
            }
        } else if (done != null) {
            exchange.writer.writeSse(done.getRaw());
        } else {
            // 上游没有给结束标记，补一个，客户端才能正常结束迭代
            exchange.writer.writeSse("data: [DONE]\n\n");
        }
        return null;
    }

    /**
     * 客户端要求流式，上游却返回了一个完整的 JSON：把它展开成一条 SSE 流
     */
    private UpstreamFailure streamFromCompleteResponse(Exchange exchange, HttpEntity entity, ProxyConfig config,
                                                       boolean rewriteModel) throws IOException {
        byte[] raw = readFully(entity.getContent());
        JsonNode node = JsonUtils.parse(raw);
        if (node != null && node.isObject() && node.hasNonNull("error") && !node.has("choices")) {
            return UpstreamFailure.streamError(node.get("error"), config.getProperties().getRouting());
        }
        if (node == null || !node.isObject() || !node.has("choices")) {
            return UpstreamFailure.invalidResponse("不是 chat.completion 对象");
        }
        exchange.usage = TokenUsage.fromOpenAi(node.get("usage"));
        if (pluginManager.available()) {
            // 要求流式但上游返回了完整 JSON：响应钩子仍按一个完整对象触发
            pluginManager.onResponse(exchange.pluginView, (ObjectNode) node);
        }
        exchange.writer.startSse();
        exchange.ttfbNanos = System.nanoTime() - exchange.startNanos;
        if (exchange.format == ClientFormat.OPENAI) {
            if (rewriteModel) {
                ((ObjectNode) node).put("model", exchange.model);
            }
            exchange.writer.writeSse("data: " + JsonUtils.write(node) + "\n\n");
            exchange.writer.writeSse("data: [DONE]\n\n");
        } else {
            OpenAiToAnthropicStream converter = new OpenAiToAnthropicStream(exchange.model, rewriteModel);
            for (String frame : converter.fromCompleteMessage(node)) {
                exchange.writer.writeSse(frame);
            }
        }
        return null;
    }

    /**
     * 提交流式响应，并把提交之前攒下的事件补发出去
     */
    private void commitStream(Exchange exchange, List<SseEvent> held, OpenAiToAnthropicStream converter,
                              boolean rewriteModel) {
        exchange.writer.startSse();
        exchange.ttfbNanos = System.nanoTime() - exchange.startNanos;
        for (SseEvent event : held) {
            if (event.isComment()) {
                continue;
            }
            JsonNode node = JsonUtils.parse(event.getData());
            if (node != null) {
                forwardEvent(exchange, event, node, converter, rewriteModel);
            }
        }
    }

    private void forwardEvent(Exchange exchange, SseEvent event, JsonNode node, OpenAiToAnthropicStream converter,
                              boolean rewriteModel) {
        // 流式 chunk 钩子返回 false 表示插件要求丢弃该事件；提交前攒下的事件在这里补发时同样经过钩子
        if (pluginManager.available() && node.isObject()
                && !pluginManager.onResponseChunk(exchange.pluginView, (ObjectNode) node)) {
            return;
        }
        if (converter != null) {
            if (!node.isObject()) {
                return;
            }
            for (String frame : converter.onChunk(node)) {
                exchange.writer.writeSse(frame);
            }
        } else if (rewriteModel && node.isObject()) {
            ((ObjectNode) node).put("model", exchange.model);
            exchange.writer.writeSse("data: " + JsonUtils.write(node) + "\n\n");
        } else if (pluginManager.available() && node.isObject()) {
            // 插件可能已原地修改 chunk，按修改后的内容重新序列化
            exchange.writer.writeSse("data: " + JsonUtils.write(node) + "\n\n");
        } else {
            exchange.writer.writeSse(event.getRaw());
        }
    }

    /**
     * 上游的心跳注释。Anthropic 规范没有注释的说法，转成 ping 事件
     */
    private void forwardComment(Exchange exchange, SseEvent event) {
        if (exchange.format == ClientFormat.OPENAI) {
            exchange.writer.writeSse(event.getRaw());
        } else {
            exchange.writer.writeSse("event: ping\ndata: {\"type\":\"ping\"}\n\n");
        }
    }

    /**
     * 流已经提交给客户端后上游出错：没法再换上游，只能在流里下发一个 error 事件。
     * 失败的尝试在这里记录；返回的异常用来结束整个转发流程，调用方既不能再换上游，也不能把这次请求当成成功
     */
    private StreamInterruptedException interrupted(Exchange exchange, ModelTarget target, UpstreamFailure failure,
                                                   long attemptStart) {
        String outcome = failure.isRetryable()
                ? ProxyMetrics.OUTCOME_RETRYABLE_FAILURE : ProxyMetrics.OUTCOME_FAILURE;
        metrics.recordAttempt(target.getProvider().getName(), exchange.model, target.getUpstreamModel(), outcome,
                failure.getStatus(), failure.getReason(), System.nanoTime() - attemptStart);
        routerRegistry.onFailure(target, exchange.sessionKey, failure);
        exchange.fail(200, failure.getMessage());
        log.warn("上游流式响应中断 provider={} model={} reason={}: {}", target.getProvider().getName(), exchange.model,
                failure.getReason(), JsonUtils.truncate(failure.getMessage(), 300));
        if (exchange.format == ClientFormat.OPENAI) {
            ObjectNode error = JsonUtils.object();
            ObjectNode detail = error.putObject("error");
            detail.put("message", failure.getMessage());
            detail.put("type", "upstream_error");
            detail.put("code", "upstream_stream_interrupted");
            exchange.writer.writeSse("data: " + JsonUtils.write(error) + "\n\n");
            exchange.writer.writeSse("data: [DONE]\n\n");
        } else {
            for (String frame : new OpenAiToAnthropicStream(exchange.model, false).error(failure.getMessage())) {
                exchange.writer.writeSse(frame);
            }
        }
        return new StreamInterruptedException();
    }

    private UpstreamFailure failAttempt(Exchange exchange, ModelTarget target, UpstreamFailure failure,
                                        long attemptStart) {
        String outcome = failure.isRetryable()
                ? ProxyMetrics.OUTCOME_RETRYABLE_FAILURE : ProxyMetrics.OUTCOME_FAILURE;
        metrics.recordAttempt(target.getProvider().getName(), exchange.model, target.getUpstreamModel(), outcome,
                failure.getStatus(), failure.getReason(), System.nanoTime() - attemptStart);
        log.warn("上游请求失败 provider={} model={} upstreamModel={} status={} reason={}: {}",
                target.getProvider().getName(), exchange.model, target.getUpstreamModel(), failure.getStatus(),
                failure.getReason(), JsonUtils.truncate(failure.getMessage(), 300));
        return failure;
    }

    /**
     * chunk 里是否带有用户可见的内容（文本、推理、工具调用）。只有角色名或空内容的 chunk 不算
     */
    static boolean hasContentDelta(JsonNode chunk) {
        JsonNode delta = chunk.path("choices").path(0).path("delta");
        if (!delta.isObject()) {
            return false;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = delta.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode value = field.getValue();
            if ("role".equals(field.getKey()) || value.isNull()) {
                continue;
            }
            boolean empty = value.isTextual() && value.asText().isEmpty() || value.isArray() && value.size() == 0;
            if (!empty) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRewriteModel(ProxyConfig config) {
        return config.getProperties().getResponseModel() == LlmProxyProperties.ResponseModel.REQUESTED;
    }

    private static boolean isEventStream(HttpEntity entity) {
        Header contentType = entity.getContentType();
        return contentType != null && contentType.getValue().contains("text/event-stream");
    }

    private static boolean looksLikeSse(byte[] raw) {
        String head = new String(raw, 0, Math.min(raw.length, 64), StandardCharsets.UTF_8).trim();
        return head.startsWith("data:") || head.startsWith(":") || head.startsWith("event:");
    }

    private static void forwardUpstreamHeaders(Exchange exchange, CloseableHttpResponse upstream) {
        for (Header header : upstream.getAllHeaders()) {
            ApiErrors.forwardHeaders(exchange.response, header.getName(), header.getValue());
        }
    }

    private static String retryAfter(CloseableHttpResponse upstream) {
        Header header = upstream.getLastHeader("Retry-After");
        return header == null ? null : header.getValue();
    }

    private static String readLimited(CloseableHttpResponse upstream) throws IOException {
        HttpEntity entity = upstream.getEntity();
        if (entity == null) {
            return "";
        }
        byte[] raw = readUpTo(entity.getContent(), ERROR_BODY_LIMIT);
        return new String(raw, StandardCharsets.UTF_8);
    }

    private static byte[] readFully(InputStream in) throws IOException {
        return readUpTo(in, Integer.MAX_VALUE);
    }

    private static byte[] readUpTo(InputStream in, int limit) throws IOException {
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while (buffer.size() < limit && (read = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, Math.min(read, limit - buffer.size()));
            }
            return buffer.toByteArray();
        } finally {
            in.close();
        }
    }

    private static void closeQuietly(CloseableHttpResponse response) {
        if (response == null) {
            return;
        }
        try {
            // 关闭响应会把连接归还连接池；流被提前终止时也会让上游停止生成
            response.close();
        } catch (IOException e) {
            log.debug("关闭上游响应失败", e);
        }
    }

    private static ObjectNode readJsonObject(HttpServletRequest request) {
        String text;
        try {
            text = StreamUtils.copyToString(request.getInputStream(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ClientAbortException(e);
        }
        if (JsonUtils.isBlank(text)) {
            return null;
        }
        JsonNode node = JsonUtils.parse(text);
        return node != null && node.isObject() ? (ObjectNode) node : null;
    }

    private void writeSafely(Exchange exchange, ApiError error) {
        if (exchange.writer.isCommitted()) {
            return;
        }
        try {
            ApiErrors.write(exchange.response, exchange.format, error);
        } catch (IOException e) {
            throw new ClientAbortException(e);
        }
    }

    private void finish(Exchange exchange) {
        long durationNanos = System.nanoTime() - exchange.startNanos;
        long millis = durationNanos / 1_000_000;
        String metricModel = exchange.unresolved ? ProxyMetrics.UNKNOWN_MODEL : exchange.model;
        String metricProvider = exchange.provider == null ? ProxyMetrics.NONE : exchange.provider;
        boolean success = ProxyMetrics.OUTCOME_SUCCESS.equals(exchange.outcome);
        metrics.recordRequest(exchange.format.name().toLowerCase(Locale.ROOT), metricModel, metricProvider,
                exchange.stream, exchange.outcome, exchange.status, durationNanos, exchange.ttfbNanos);
        if (exchange.provider != null && exchange.usage.isPresent()) {
            TokenUsage usage = exchange.usage;
            metrics.recordTokens(exchange.model, exchange.provider, usage.getInputTokens(), usage.getOutputTokens(),
                    usage.getCacheReadInputTokens(), usage.getCacheCreationInputTokens(), usage.getReasoningTokens());
        }
        if (success) {
            log.info("{} {} model={} provider={} stream={} status={} {}ms attempts={} tokens(in/out/cacheRead)={}/{}/{}",
                    method(exchange), exchange.request.getRequestURI(), exchange.model, metricProvider, exchange.stream,
                    exchange.status, millis, exchange.attempts, exchange.usage.getInputTokens(),
                    exchange.usage.getOutputTokens(), exchange.usage.getCacheReadInputTokens());
        } else {
            // 客户端提前断开时没有出错信息，此时不带 error 字段
            String error = JsonUtils.isBlank(exchange.error) ? "" : " error=" + JsonUtils.truncate(exchange.error, 300);
            log.warn("{} {} model={} provider={} stream={} status={} outcome={} {}ms attempts={}",
                    method(exchange), exchange.request.getRequestURI(), exchange.model, metricProvider, exchange.stream,
                    exchange.status, exchange.outcome, millis, exchange.attempts, error);
        }
    }

    private static String method(Exchange exchange) {
        return exchange.request.getMethod();
    }

    /**
     * 单次请求的上下文
     */
    private static final class Exchange {
        private final ClientFormat format;
        private final HttpServletRequest request;
        private final HttpServletResponse response;
        private final ClientWriter writer;
        private final PluginExchangeImpl pluginView;
        private final long startNanos = System.nanoTime();
        private String model = "";
        private boolean stream;
        private String sessionKey;
        private String provider;
        private int attempts;
        private boolean unresolved;
        private TokenUsage usage = TokenUsage.NONE;
        private Long ttfbNanos;
        private String outcome = ProxyMetrics.OUTCOME_SUCCESS;
        private int status = 200;
        private String error;

        private Exchange(ClientFormat format, HttpServletRequest request, HttpServletResponse response) {
            this.format = format;
            this.request = request;
            this.response = response;
            this.writer = new ClientWriter(response);
            this.pluginView = new PluginExchangeImpl(format, request);
        }

        private void fail(int status, String message) {
            this.outcome = ProxyMetrics.OUTCOME_ERROR;
            this.status = status;
            this.error = message;
        }
    }
}
