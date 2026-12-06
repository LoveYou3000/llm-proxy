package com.zhang.llmproxy.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.router.UpstreamFailure;
import com.zhang.llmproxy.util.JsonUtils;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 按客户端使用的规范输出错误响应
 */
public final class ApiErrors {

    private ApiErrors() {
    }

    public static ApiError badRequest(String message) {
        return new ApiError(400, message, "invalid_request_error", null, "invalid_request_error");
    }

    public static ApiError modelNotFound(String model) {
        return new ApiError(404, "The model '" + model + "' does not exist", "invalid_request_error", "model_not_found",
                "not_found_error");
    }

    /**
     * 插件拒绝请求。状态码由插件给出，OpenAI 规范的 code 标记为 plugin_rejected
     */
    public static ApiError rejected(int status, String message) {
        return new ApiError(status, message, openAiType(status), "plugin_rejected", anthropicType(status));
    }

    public static ApiError unauthorized(ClientFormat format) {
        if (format == ClientFormat.ANTHROPIC) {
            return new ApiError(401, "invalid x-api-key", "invalid_request_error", "invalid_api_key", "authentication_error");
        }
        return new ApiError(401, "Incorrect API key provided.", "invalid_request_error", "invalid_api_key",
                "authentication_error");
    }

    public static ApiError methodNotAllowed(String method) {
        return new ApiError(405, "Not allowed to " + method + " on this endpoint", "invalid_request_error", null,
                "invalid_request_error");
    }

    public static ApiError internal(String message) {
        return new ApiError(500, message, "server_error", "internal_error", "api_error");
    }

    /**
     * 把上游失败转换为错误。上游的状态码原样透出，Anthropic 规范的 error.type 按状态码推导
     */
    public static ApiError fromUpstream(UpstreamFailure failure) {
        int status = failure.getClientStatus();
        return new ApiError(status, failure.getMessage(), openAiType(status), null, anthropicType(status));
    }

    /**
     * 把错误写到响应。尚未提交过流式响应时才可调用
     */
    public static void write(HttpServletResponse response, ClientFormat format, ApiError error) throws IOException {
        response.setStatus(error.getStatus());
        response.setContentType("application/json;charset=UTF-8");
        byte[] body;
        if (format == ClientFormat.ANTHROPIC) {
            ObjectNode payload = JsonUtils.object();
            payload.put("type", "error");
            ObjectNode detail = payload.putObject("error");
            detail.put("type", error.getAnthropicType());
            detail.put("message", error.getMessage());
            body = JsonUtils.writeBytes(payload);
        } else {
            ObjectNode payload = JsonUtils.object();
            ObjectNode detail = payload.putObject("error");
            detail.put("message", error.getMessage());
            detail.put("type", error.getOpenAiType());
            detail.putNull("param");
            if (error.getOpenAiCode() == null) {
                detail.putNull("code");
            } else {
                detail.put("code", error.getOpenAiCode());
            }
            body = JsonUtils.writeBytes(payload);
        }
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    /**
     * 把上游失败写到响应。OpenAI 客户端且上游返回的是标准 error 对象时，原样透传上游的错误响应体
     */
    public static void writeUpstream(HttpServletResponse response, ClientFormat format, UpstreamFailure failure)
            throws IOException {
        int status = failure.getClientStatus();
        response.setStatus(status);
        if (failure.getRetryAfter() != null) {
            response.setHeader("Retry-After", failure.getRetryAfter());
        }
        if (format == ClientFormat.OPENAI) {
            JsonNode parsed = JsonUtils.parse(failure.getRawBody());
            if (parsed != null && parsed.isObject() && parsed.hasNonNull("error")) {
                response.setContentType("application/json;charset=UTF-8");
                byte[] body = failure.getRawBody().trim().getBytes(StandardCharsets.UTF_8);
                response.setContentLength(body.length);
                response.getOutputStream().write(body);
                return;
            }
        }
        write(response, format, fromUpstream(failure));
    }

    /**
     * 透传上游响应里对调试有价值、且不含敏感信息的响应头
     */
    public static void forwardHeaders(HttpServletResponse response, String name, String value) {
        if (value == null) {
            return;
        }
        String lower = name.toLowerCase();
        if ("x-request-id".equals(lower) || "request-id".equals(lower) || "retry-after".equals(lower)
                || lower.startsWith("x-ratelimit-") || lower.startsWith("anthropic-ratelimit-")) {
            response.addHeader(name, value);
        }
    }

    static String openAiType(int status) {
        if (status == 401) {
            return "invalid_request_error";
        }
        if (status == 429) {
            return "rate_limit_error";
        }
        if (status >= 500) {
            return "server_error";
        }
        return "invalid_request_error";
    }

    static String anthropicType(int status) {
        switch (status) {
            case 400:
                return "invalid_request_error";
            case 401:
                return "authentication_error";
            case 403:
                return "permission_error";
            case 404:
                return "not_found_error";
            case 413:
                return "request_too_large";
            case 429:
                return "rate_limit_error";
            case 504:
                return "timeout_error";
            case 529:
                return "overloaded_error";
            default:
                return status >= 500 ? "api_error" : "invalid_request_error";
        }
    }
}
