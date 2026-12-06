package com.zhang.llmproxy.plugin;

import com.zhang.llmproxy.common.ClientFormat;
import com.zhang.llmproxy.plugin.api.ProxyExchange;
import com.zhang.llmproxy.plugin.api.ProxyFormat;

import javax.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.Map;

/**
 * ProxyExchange 实现，跟随转发流程逐步填充：
 * 创建时只有客户端请求信息，挑选上游之后补上 provider / upstreamModel。
 * <p>
 * 每个请求一个实例，只在转发线程上读写，无需同步
 */
public class PluginExchangeImpl implements ProxyExchange {

    private final ProxyFormat format;
    private final HttpServletRequest request;
    private final Map<String, Object> attributes = new HashMap<>();
    private String model;
    private boolean stream;
    private String provider;
    private String upstreamModel;

    public PluginExchangeImpl(ClientFormat format, HttpServletRequest request) {
        this.format = ProxyFormat.valueOf(format.name());
        this.request = request;
    }

    /**
     * 请求体解析（以及 onRequest 钩子）之后同步最新的取值
     */
    public void update(String model, boolean stream) {
        this.model = model;
        this.stream = stream;
    }

    public void setUpstream(String provider, String upstreamModel) {
        this.provider = provider;
        this.upstreamModel = upstreamModel;
    }

    @Override
    public ProxyFormat getFormat() {
        return format;
    }

    @Override
    public String getModel() {
        return model;
    }

    @Override
    public boolean isStream() {
        return stream;
    }

    @Override
    public String getProvider() {
        return provider;
    }

    @Override
    public String getUpstreamModel() {
        return upstreamModel;
    }

    @Override
    public String getMethod() {
        return request.getMethod();
    }

    @Override
    public String getRequestUri() {
        return request.getRequestURI();
    }

    @Override
    public String getHeader(String name) {
        return request.getHeader(name);
    }

    @Override
    public Map<String, Object> attributes() {
        return attributes;
    }

    @Override
    public HttpServletRequest rawRequest() {
        return request;
    }
}
