package com.zhang.llmproxy.plugin;

import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.plugin.api.PluginContext;

import java.util.Map;

/**
 * PluginContext 实现：为每个插件隔离出 llm-proxy.plugins.config.<插件名> 命名空间
 */
public class PluginContextImpl implements PluginContext {

    private final String pluginName;
    private final Map<String, Map<String, String>> config;

    public PluginContextImpl(String pluginName, Map<String, Map<String, String>> config) {
        this.pluginName = pluginName;
        this.config = config;
    }

    public static PluginContext of(String pluginName, LlmProxyProperties properties) {
        return new PluginContextImpl(pluginName, properties.getPlugins().getConfig());
    }

    @Override
    public String config(String key, String defaultValue) {
        Map<String, String> own = config.get(pluginName);
        if (own == null) {
            return defaultValue;
        }
        String value = own.get(key);
        return value == null ? defaultValue : value;
    }

    @Override
    public boolean booleanConfig(String key, boolean defaultValue) {
        String value = config(key, null);
        return value == null ? defaultValue : Boolean.parseBoolean(value);
    }
}
