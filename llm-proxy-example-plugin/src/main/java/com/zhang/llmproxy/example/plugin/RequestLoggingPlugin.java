package com.zhang.llmproxy.example.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.plugin.api.LlmProxyPlugin;
import com.zhang.llmproxy.plugin.api.PluginContext;
import com.zhang.llmproxy.plugin.api.ProxyExchange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 示例插件：请求 / 响应日志。演示 llm-proxy 插件 API 的完整用法，也可直接投入使用。
 * <h2>插件接入步骤</h2>
 * <ol>
 *   <li>插件工程只需编译依赖 {@code com.zhang:llm-proxy-plugin-api}（scope=provided，宿主运行时提供），
 *       不要把宿主已有的类（jackson、servlet-api、slf4j 等）打进插件 jar</li>
 *   <li>实现 {@link LlmProxyPlugin}，按需覆写钩子</li>
 *   <li>在 {@code src/main/resources/META-INF/services/com.zhang.llmproxy.plugin.api.LlmProxyPlugin}
 *       注册文件里写上实现类全名（ServiceLoader 标准 SPI）</li>
 *   <li>{@code mvn package} 得到插件 jar，放入代理的插件目录（默认 ./plugins，可用
 *       llm-proxy.plugins.directory 配置），重启代理即可；启动日志会列出已加载的插件</li>
 * </ol>
 * <h2>本插件的配置</h2>
 * <pre>
 * llm-proxy:
 *   plugins:
 *     config:
 *       request-logging:
 *         log-body: true   # 是否输出请求体摘要，默认 false
 * </pre>
 */
public class RequestLoggingPlugin implements LlmProxyPlugin {

    private static final Logger log = LoggerFactory.getLogger(RequestLoggingPlugin.class);

    /**
     * 请求级暂存区里统计 chunk 数量的 key，约定用插件名做前缀
     */
    private static final String CHUNK_COUNT = "request-logging.chunk-count";

    private boolean logBody;

    @Override
    public String name() {
        return "request-logging";
    }

    @Override
    public void init(PluginContext context) {
        logBody = context.booleanConfig("log-body", false);
        log.info("[request-logging] 插件已初始化 log-body={}", logBody);
    }

    @Override
    public void onRequest(ProxyExchange exchange, ObjectNode body) {
        log.info("[request-logging] {} {} model={} stream={} messages={}", exchange.getMethod(),
                exchange.getRequestUri(), exchange.getModel(), exchange.isStream(), body.path("messages").size());
        if (logBody) {
            String text = body.toString();
            log.info("[request-logging] 请求体({} B): {}", text.length(),
                    text.length() > 2000 ? text.substring(0, 2000) + "...(截断)" : text);
        }
    }

    @Override
    public void onResponse(ProxyExchange exchange, ObjectNode response) {
        JsonNode usage = response.path("usage");
        log.info("[request-logging] 响应完成 provider={} upstreamModel={} tokens(in/out/cacheRead)={}/{}/{}",
                exchange.getProvider(), exchange.getUpstreamModel(), usage.path("prompt_tokens").asInt(0),
                usage.path("completion_tokens").asInt(0), usage.path("prompt_cache_hit_tokens").asInt(0));
    }

    @Override
    public boolean onResponseChunk(ProxyExchange exchange, ObjectNode chunk) {
        Object count = exchange.attributes().merge(CHUNK_COUNT, 1, (a, b) -> (Integer) a + (Integer) b);
        JsonNode finishReason = chunk.path("choices").path(0).path("finish_reason");
        if (finishReason.isTextual()) {
            log.info("[request-logging] 流式完成 provider={} finish_reason={} chunks={}",
                    exchange.getProvider(), finishReason.asText(), count);
        }
        return true;
    }
}
