package com.zhang.llmproxy.plugin.fixture;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.plugin.api.LlmProxyPlugin;
import com.zhang.llmproxy.plugin.api.PluginContext;
import com.zhang.llmproxy.plugin.api.PluginRejectionException;
import com.zhang.llmproxy.plugin.api.ProxyExchange;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 测试夹具：行为可编程的插件。全局调用记录（{@link #GLOBAL}）用来断言多个插件之间的执行顺序
 */
public class RecordingPlugin implements LlmProxyPlugin {

    /**
     * 所有实例的调用都按发生顺序记录到这里，测试开始前要清空
     */
    public static final List<String> GLOBAL = new CopyOnWriteArrayList<>();

    private final String name;
    private final int order;
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private PluginContext context;
    private boolean failOnInit;
    private boolean failOnUpstreamRequest;
    private boolean failOnResponse;
    private boolean dropChunks;
    private boolean rejectRequests;

    public RecordingPlugin() {
        this("recording", 0);
    }

    public RecordingPlugin(String name, int order) {
        this.name = name;
        this.order = order;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public int order() {
        return order;
    }

    @Override
    public void init(PluginContext context) {
        record("init");
        this.context = context;
        if (failOnInit) {
            throw new IllegalStateException("init failure: " + name);
        }
    }

    @Override
    public void onRequest(ProxyExchange exchange, ObjectNode body) {
        record("onRequest:" + exchange.getModel());
        if (rejectRequests) {
            throw new PluginRejectionException(403, "插件拒绝了 " + exchange.getModel());
        }
    }

    @Override
    public void onUpstreamRequest(ProxyExchange exchange, Map<String, String> headers) {
        record("onUpstreamRequest");
        headers.put("x-plugin", name);
        if (failOnUpstreamRequest) {
            throw new IllegalStateException("upstream failure: " + name);
        }
    }

    @Override
    public void onResponse(ProxyExchange exchange, ObjectNode response) {
        record("onResponse");
        if (failOnResponse) {
            throw new IllegalStateException("response failure: " + name);
        }
    }

    @Override
    public boolean onResponseChunk(ProxyExchange exchange, ObjectNode chunk) {
        record("onResponseChunk");
        return !dropChunks;
    }

    @Override
    public void destroy() {
        record("destroy");
    }

    private void record(String event) {
        calls.add(event);
        GLOBAL.add(name + "#" + event);
    }

    public List<String> getCalls() {
        return calls;
    }

    public PluginContext getContext() {
        return context;
    }

    public RecordingPlugin failOnInit() {
        this.failOnInit = true;
        return this;
    }

    public RecordingPlugin failOnUpstreamRequest() {
        this.failOnUpstreamRequest = true;
        return this;
    }

    public RecordingPlugin failOnResponse() {
        this.failOnResponse = true;
        return this;
    }

    public RecordingPlugin dropChunks() {
        this.dropChunks = true;
        return this;
    }

    public RecordingPlugin rejectRequests() {
        this.rejectRequests = true;
        return this;
    }

    public static void resetGlobal() {
        GLOBAL.clear();
    }
}
