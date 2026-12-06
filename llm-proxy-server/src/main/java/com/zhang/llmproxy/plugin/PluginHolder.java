package com.zhang.llmproxy.plugin;

import com.zhang.llmproxy.plugin.api.LlmProxyPlugin;

import lombok.Value;

/**
 * 已加载的单个插件实例及其来源。classLoader 为 null 表示来自 Spring 容器（不需要独立关闭）
 */
@Value
class PluginHolder {

    LlmProxyPlugin plugin;
    ClassLoader classLoader;
    String source;
}
