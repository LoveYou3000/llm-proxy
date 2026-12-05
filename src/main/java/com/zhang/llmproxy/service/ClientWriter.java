package com.zhang.llmproxy.service;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 客户端响应写出器。一旦写出过任何内容响应即视为已提交：此后无法再改状态码，也就不能再换上游重试。
 * 写出失败说明客户端已经断开，统一转成 {@link ClientAbortException}
 */
public class ClientWriter {

    private final HttpServletResponse response;
    private boolean committed;

    public ClientWriter(HttpServletResponse response) {
        this.response = response;
    }

    /**
     * 响应是否已经提交给客户端
     */
    public boolean isCommitted() {
        return committed;
    }

    public void setHeader(String name, String value) {
        response.setHeader(name, value);
    }

    /**
     * 写出一个完整的 JSON 响应
     */
    public void writeJson(int status, byte[] body) {
        if (committed) {
            throw new IllegalStateException("响应已提交，不能再写出 JSON");
        }
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.setContentLength(body.length);
        committed = true;
        write(body);
    }

    /**
     * 开始写 SSE 流：提交 200 状态码和流式响应头
     */
    public void startSse() {
        if (committed) {
            return;
        }
        response.setStatus(200);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("Connection", "keep-alive");
        // 提示 nginx 等反向代理不要缓冲，否则流式输出会被攒成一整块
        response.setHeader("X-Accel-Buffering", "no");
        committed = true;
    }

    /**
     * 写出一帧 SSE 并立即推送给客户端
     */
    public void writeSse(String frame) {
        write(frame.getBytes(StandardCharsets.UTF_8));
        try {
            response.flushBuffer();
        } catch (IOException e) {
            throw new ClientAbortException(e);
        }
    }

    private void write(byte[] bytes) {
        try {
            response.getOutputStream().write(bytes);
        } catch (IOException e) {
            throw new ClientAbortException(e);
        }
    }
}
