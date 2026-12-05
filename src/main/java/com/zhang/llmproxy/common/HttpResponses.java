package com.zhang.llmproxy.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.util.JsonUtils;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 响应输出的小工具
 */
public final class HttpResponses {

    private HttpResponses() {
    }

    /**
     * 输出一个 JSON 响应
     */
    public static void writeJson(HttpServletResponse response, int status, JsonNode body) throws IOException {
        byte[] payload = JsonUtils.writeBytes(body);
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.setContentLength(payload.length);
        response.getOutputStream().write(payload);
    }
}
