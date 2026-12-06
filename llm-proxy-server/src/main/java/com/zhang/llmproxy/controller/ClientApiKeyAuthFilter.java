package com.zhang.llmproxy.controller;

import com.zhang.llmproxy.common.ApiErrors;
import com.zhang.llmproxy.common.ClientFormat;
import com.zhang.llmproxy.router.ProxyConfig;
import com.zhang.llmproxy.router.RouterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

/**
 * 客户端鉴权：/v1/** 的请求必须携带 llm-proxy.api-keys 里的某个 Key，支持 Authorization: Bearer 与 x-api-key 两种传法。
 * 没有配置任何 Key 时不做鉴权
 */
@Component
@Order(1)
public class ClientApiKeyAuthFilter extends OncePerRequestFilter {

    private static final String API_PATH_PREFIX = "/v1/";

    @Autowired
    private RouterRegistry routerRegistry;

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        // 浏览器的 CORS 预检请求不带凭证，不能拦截
        return !pathWithinApplication(request).startsWith(API_PATH_PREFIX) || "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain chain)
            throws ServletException, IOException {
        ProxyConfig config = routerRegistry.current();
        Set<String> apiKeys = config.getApiKeys();
        if (apiKeys.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }
        String presented = extractApiKey(request);
        if (presented != null && matches(presented, apiKeys)) {
            chain.doFilter(request, response);
            return;
        }
        ClientFormat format = ClientFormat.detect(request);
        response.setHeader("WWW-Authenticate", "Bearer");
        ApiErrors.write(response, format, ApiErrors.unauthorized(format));
    }

    private static String pathWithinApplication(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        return contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)
                ? path.substring(contextPath.length()) : path;
    }

    /**
     * 取出客户端出示的 Key：Authorization: Bearer &lt;key&gt;（不写 Bearer 也接受）或 x-api-key
     */
    private static String extractApiKey(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization != null && !authorization.trim().isEmpty()) {
            String trimmed = authorization.trim();
            int space = trimmed.indexOf(' ');
            if (space < 0) {
                return trimmed;
            }
            if ("bearer".equalsIgnoreCase(trimmed.substring(0, space))) {
                String token = trimmed.substring(space + 1).trim();
                return token.isEmpty() ? null : token;
            }
            return null;
        }
        String apiKey = request.getHeader("x-api-key");
        return apiKey == null || apiKey.trim().isEmpty() ? null : apiKey.trim();
    }

    /**
     * 逐个做恒定时间的比较
     */
    private static boolean matches(String presented, Set<String> apiKeys) {
        byte[] presentedBytes = presented.getBytes(StandardCharsets.UTF_8);
        for (String apiKey : apiKeys) {
            if (MessageDigest.isEqual(presentedBytes, apiKey.getBytes(StandardCharsets.UTF_8))) {
                return true;
            }
        }
        return false;
    }
}
