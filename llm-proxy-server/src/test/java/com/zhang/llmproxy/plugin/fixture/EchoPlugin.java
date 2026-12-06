package com.zhang.llmproxy.plugin.fixture;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.plugin.api.LlmProxyPlugin;
import com.zhang.llmproxy.plugin.api.PluginContext;
import com.zhang.llmproxy.plugin.api.ProxyExchange;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 测试夹具：打包进测试期动态生成的插件 jar，验证 ServiceLoader 发现路径
 */
public class EchoPlugin implements LlmProxyPlugin {

    /**
     * 该类经由 parent-first 委派只会加载一次，静态列表对测试与插件加载器共享可见
     */
    public static final List<String> EVENTS = new CopyOnWriteArrayList<>();

    @Override
    public String name() {
        return "jar-plugin";
    }

    @Override
    public int order() {
        return 5;
    }

    @Override
    public void init(PluginContext context) {
        EVENTS.add("init");
    }

    @Override
    public void onRequest(ProxyExchange exchange, ObjectNode body) {
        EVENTS.add("onRequest");
    }

    @Override
    public void destroy() {
        EVENTS.add("destroy");
    }

    public static void reset() {
        EVENTS.clear();
    }
}
