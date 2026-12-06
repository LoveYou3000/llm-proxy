package com.zhang.llmproxy.plugin;

import lombok.Value;

/**
 * 已加载插件的信息，用于启动日志
 */
@Value
public class PluginDescriptor {

    /**
     * 插件 name()
     */
    String name;

    /**
     * 插件 order()
     */
    int order;

    /**
     * 插件实现类全名
     */
    String className;

    /**
     * 来源：jar 文件路径，或 spring-bean（容器内注册的插件）
     */
    String source;
}
