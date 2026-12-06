package com.zhang.llmproxy.plugin.api;

/**
 * 插件运行环境的上下文，{@link LlmProxyPlugin#init(PluginContext)} 时注入
 */
public interface PluginContext {

    /**
     * 读取插件自己的配置项，来源是代理配置 {@code llm-proxy.plugins.config.<插件名>.<key>}。
     * 例如插件 name() 返回 {@code request-logging}，配置
     * {@code llm-proxy.plugins.config.request-logging.log-body: true} 对应 config("log-body", ...)。
     * 不存在时返回 defaultValue
     */
    String config(String key, String defaultValue);

    /**
     * 读取插件自己的布尔配置项，不存在时返回 defaultValue
     */
    boolean booleanConfig(String key, boolean defaultValue);
}
