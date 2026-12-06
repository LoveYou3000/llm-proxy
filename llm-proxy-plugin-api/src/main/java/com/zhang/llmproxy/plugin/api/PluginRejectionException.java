package com.zhang.llmproxy.plugin.api;

/**
 * 插件拒绝请求时在 {@link LlmProxyPlugin#onRequest(ProxyExchange, com.fasterxml.jackson.databind.node.ObjectNode)}
 * 里抛出的异常。代理会把状态码与消息按客户端使用的规范回写给客户端，转发流程到此结束。
 * <p>
 * 仅在 onRequest 中有效；响应阶段抛出的异常一律按插件错误处理（记录日志、忽略，不影响转发）
 */
public class PluginRejectionException extends RuntimeException {

    private final int status;

    public PluginRejectionException(String message) {
        this(400, message);
    }

    public PluginRejectionException(int status, String message) {
        super(message);
        this.status = status;
    }

    /**
     * 回写给客户端的 HTTP 状态码
     */
    public int getStatus() {
        return status;
    }
}
