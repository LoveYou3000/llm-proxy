package com.zhang.llmproxy.common;

import javax.servlet.http.HttpServletRequest;

/**
 * 客户端使用的 API 规范。上游一律是 OpenAI 规范，Anthropic 规范的请求会被转换
 */
public enum ClientFormat {

    /**
     * OpenAI Chat Completions
     */
    OPENAI,

    /**
     * Anthropic Messages
     */
    ANTHROPIC;

    /**
     * 根据请求路径和请求头判断客户端使用的规范。
     * 路径无法判断时（例如 /v1/models），带 Anthropic-Version 请求头、x-api-key 请求头或 claude-cli User-Agent 的视为 Anthropic 规范
     */
    public static ClientFormat detect(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        if (path.startsWith("/v1/messages")) {
            return ANTHROPIC;
        }
        if (path.startsWith("/v1/chat/completions")) {
            return OPENAI;
        }
        if (request.getHeader("Anthropic-Version") != null) {
            return ANTHROPIC;
        }
        String userAgent = request.getHeader("User-Agent");
        if (userAgent != null && userAgent.startsWith("claude-cli")) {
            return ANTHROPIC;
        }
        if (request.getHeader("x-api-key") != null && request.getHeader("Authorization") == null) {
            return ANTHROPIC;
        }
        return OPENAI;
    }
}
