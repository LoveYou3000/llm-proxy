package com.zhang.llmproxy.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.util.JsonUtils;
import lombok.Value;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.conn.ConnectionPoolTimeoutException;
import org.apache.http.conn.HttpHostConnectException;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;

/**
 * 一次上游尝试的失败信息
 */
@Value
public class UpstreamFailure {

    /**
     * 上游 HTTP 状态码；连接失败、超时、流中断等为 0
     */
    int status;

    /**
     * 错误信息
     */
    String message;

    /**
     * 是否可以换一个上游重试
     */
    boolean retryable;

    /**
     * 失败类别
     */
    Reason reason;

    /**
     * 上游原始响应体（仅 HTTP 错误时有）
     */
    String rawBody;

    /**
     * 上游返回的 Retry-After
     */
    String retryAfter;

    public enum Reason {
        /**
         * 上游返回了非 2xx 状态码
         */
        HTTP_ERROR,
        /**
         * 上游返回 200，但流里第一个事件就是 error
         */
        STREAM_ERROR,
        /**
         * 上游返回 200，但流里没有任何内容
         */
        EMPTY_STREAM,
        /**
         * 上游返回 200，但响应体不是合法的 chat.completion
         */
        INVALID_RESPONSE,
        /**
         * 建立连接超时
         */
        CONNECT_TIMEOUT,
        /**
         * 等待连接池超时
         */
        POOL_TIMEOUT,
        /**
         * 读取上游数据超时
         */
        READ_TIMEOUT,
        /**
         * 其它网络错误：拒绝连接、DNS 失败、连接被重置等
         */
        CONNECTION_ERROR
    }

    public static UpstreamFailure http(int status, String rawBody, String retryAfter, boolean retryable) {
        return new UpstreamFailure(status, extractErrorMessage(rawBody, "上游返回 HTTP " + status),
                retryable, Reason.HTTP_ERROR, rawBody, retryAfter);
    }

    public static UpstreamFailure io(IOException e) {
        Reason reason;
        String message;
        if (e instanceof ConnectionPoolTimeoutException) {
            reason = Reason.POOL_TIMEOUT;
            message = "等待上游连接超时";
        } else if (e instanceof ConnectTimeoutException) {
            reason = Reason.CONNECT_TIMEOUT;
            message = "连接上游超时";
        } else if (e instanceof SocketTimeoutException || e instanceof InterruptedIOException) {
            reason = Reason.READ_TIMEOUT;
            message = "读取上游数据超时";
        } else {
            reason = Reason.CONNECTION_ERROR;
            message = describeConnectionError(e);
        }
        return new UpstreamFailure(0, message, true, reason, null, null);
    }

    /**
     * 流开始后（首个内容之前）上游通过 SSE 下发的 error 事件。
     * 事件里带有 4xx/5xx 错误码时按该状态码判断能否换上游重试，没有错误码时按可重试处理
     */
    public static UpstreamFailure streamError(JsonNode error, LlmProxyProperties.Routing routing) {
        String message = extractErrorObjectMessage(error, "上游在流式响应中返回错误");
        int code = 0;
        if (error != null && error.isObject()) {
            JsonNode codeNode = error.get("code");
            if (codeNode != null && codeNode.isNumber()) {
                int value = codeNode.asInt();
                if (value >= 400 && value <= 599) {
                    code = value;
                }
            }
        }
        boolean retryable = code == 0 || routing == null || routing.isRetryOnStatus(code);
        return new UpstreamFailure(code, message, retryable, Reason.STREAM_ERROR, null, null);
    }

    public static UpstreamFailure emptyStream() {
        return new UpstreamFailure(0, "上游返回了空的流式响应", true, Reason.EMPTY_STREAM, null, null);
    }

    public static UpstreamFailure invalidResponse(String detail) {
        return new UpstreamFailure(0, "上游返回了无法解析的响应: " + detail, true, Reason.INVALID_RESPONSE, null, null);
    }

    /**
     * 返回给客户端时应该使用的 HTTP 状态码：上游状态码原样透传（限 4xx/5xx），超时为 504，其余为 502
     */
    public int getClientStatus() {
        if (status >= 400 && status <= 599) {
            return status;
        }
        return reason == Reason.READ_TIMEOUT || reason == Reason.CONNECT_TIMEOUT ? 504 : 502;
    }

    /**
     * 从 OpenAI 风格的错误响应体中提取错误信息，尽量兼容 error 为字符串或缺少 message 的写法
     */
    public static String extractErrorMessage(String rawBody, String fallback) {
        if (JsonUtils.isBlank(rawBody)) {
            return fallback;
        }
        JsonNode node = JsonUtils.parse(rawBody);
        if (node == null) {
            return JsonUtils.truncate(rawBody, 500);
        }
        if (node.isObject()) {
            JsonNode error = node.get("error");
            if (error != null && !error.isNull()) {
                String message = extractErrorObjectMessage(error, null);
                if (message != null) {
                    return message;
                }
            }
            if (JsonUtils.hasText(node, "message")) {
                return JsonUtils.text(node, "message");
            }
            if (JsonUtils.hasText(node, "detail")) {
                String detail = node.get("detail").isTextual() ? JsonUtils.text(node, "detail") : node.get("detail").toString();
                return detail;
            }
            return JsonUtils.truncate(rawBody, 500);
        }
        return JsonUtils.truncate(rawBody, 500);
    }

    private static String extractErrorObjectMessage(JsonNode error, String fallback) {
        if (error == null || error.isNull()) {
            return fallback;
        }
        if (error.isTextual()) {
            return error.asText();
        }
        if (error.isObject()) {
            if (JsonUtils.hasText(error, "message")) {
                return JsonUtils.text(error, "message");
            }
            String raw = JsonUtils.write(error);
            return JsonUtils.isBlank(raw) ? fallback : JsonUtils.truncate(raw, 500);
        }
        return fallback;
    }

    private static String describeConnectionError(IOException e) {
        if (e instanceof HttpHostConnectException) {
            return "无法连接到上游: " + e.getMessage();
        }
        String name = e.getClass().getSimpleName();
        return JsonUtils.isBlank(e.getMessage()) ? "上游连接异常: " + name : "上游连接异常: " + e.getMessage();
    }
}
