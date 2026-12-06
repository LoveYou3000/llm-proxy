package com.zhang.llmproxy.upstream;

import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.router.ProviderTarget;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpHeaders;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * 访问上游使用的 HTTP 客户端。所有上游共用一个连接池，超时和请求头按上游逐次设置
 */
@Slf4j
@Component
public class UpstreamClient {

    private static final int VALIDATE_AFTER_INACTIVITY_MILLIS = 2000;
    private static final int IDLE_EVICTION_SECONDS = 60;

    @Autowired
    private LlmProxyProperties properties;

    private CloseableHttpClient httpClient;
    private int connectionRequestTimeoutMillis;

    @PostConstruct
    public void init() {
        LlmProxyProperties.Http http = properties.getHttp();
        PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();
        connectionManager.setMaxTotal(http.getMaxConnections());
        connectionManager.setDefaultMaxPerRoute(http.getMaxConnectionsPerRoute());
        connectionManager.setValidateAfterInactivity(VALIDATE_AFTER_INACTIVITY_MILLIS);
        connectionRequestTimeoutMillis = (int) Math.min(Integer.MAX_VALUE, http.getConnectionRequestTimeout().toMillis());
        // 自动重试关闭：是否重试、换哪个上游由 ProxyService 统一决定；
        // 内容压缩关闭：避免上游把流式响应放进压缩缓冲区，增加首字延迟
        httpClient = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .disableAutomaticRetries()
                .disableContentCompression()
                .evictExpiredConnections()
                .evictIdleConnections(IDLE_EVICTION_SECONDS, TimeUnit.SECONDS)
                .setUserAgent("llm-proxy")
                .build();
        log.info("上游 HTTP 客户端已初始化, 连接池 {}/{}, 连接超时 {}ms, 读取超时 {}ms", http.getMaxConnections(),
                http.getMaxConnectionsPerRoute(), http.getConnectTimeout().toMillis(), http.getReadTimeout().toMillis());
    }

    @PreDestroy
    public void close() {
        if (httpClient != null) {
            try {
                httpClient.close();
            } catch (IOException e) {
                log.warn("关闭上游 HTTP 客户端失败", e);
            }
        }
    }

    /**
     * 向上游的 chat/completions 发起 POST 请求并返回响应。响应的实体是流式的，调用方用完后必须关闭响应
     *
     * @param stream 是否按流式请求（决定 Accept 头）
     */
    public CloseableHttpResponse execute(ProviderTarget provider, byte[] payload, boolean stream) throws IOException {
        return execute(provider, payload, stream, upstreamHeaders(provider, stream));
    }

    /**
     * 按 upstreamHeaders 给出的请求头发起请求。headers 通常来自 {@link #upstreamHeaders(ProviderTarget, boolean)}
     * 并经过插件改写
     */
    public CloseableHttpResponse execute(ProviderTarget provider, byte[] payload, boolean stream,
                                         Map<String, String> headers) throws IOException {
        HttpPost post = new HttpPost(provider.getUrl());
        post.setConfig(RequestConfig.custom()
                .setConnectTimeout(provider.getConnectTimeoutMillis())
                .setConnectionRequestTimeout(connectionRequestTimeoutMillis)
                .setSocketTimeout(provider.getReadTimeoutMillis())
                .build());
        for (Map.Entry<String, String> header : headers.entrySet()) {
            post.setHeader(header.getKey(), header.getValue());
        }
        post.setEntity(new ByteArrayEntity(payload, ContentType.APPLICATION_JSON));
        return httpClient.execute(post);
    }

    /**
     * 构造发往上游的请求头。全部重新构造，客户端的请求头（尤其是它的 API Key）不会带到上游。
     * <p>
     * 返回大小写不敏感的可变 Map：上游的 headers 配置项覆盖同名默认值（包括 Authorization），
     * 插件也可在此基础上继续改写
     */
    public Map<String, String> upstreamHeaders(ProviderTarget provider, boolean stream) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put(HttpHeaders.CONTENT_TYPE, ContentType.APPLICATION_JSON.toString());
        headers.put(HttpHeaders.ACCEPT, stream ? "text/event-stream" : "application/json");
        if (provider.getApiKey() != null) {
            headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + provider.getApiKey());
        }
        headers.putAll(provider.getHeaders());
        return headers;
    }
}
