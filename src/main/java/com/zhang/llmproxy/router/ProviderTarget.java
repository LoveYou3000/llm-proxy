package com.zhang.llmproxy.router;

import lombok.Value;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一个上游的可路由目标：由配置派生出的固定信息 + 跨配置热更新保留的运行期状态
 */
@Value
public class ProviderTarget {

    /**
     * 上游名称，全局唯一
     */
    String name;

    /**
     * 完整的 chat/completions 请求地址
     */
    String url;

    /**
     * 上游 API Key，可为 null
     */
    String apiKey;

    /**
     * 额外请求头
     */
    Map<String, String> headers;

    /**
     * 负载均衡权重
     */
    int weight;

    /**
     * 建立连接超时（毫秒）
     */
    int connectTimeoutMillis;

    /**
     * 读取数据超时（毫秒）
     */
    int readTimeoutMillis;

    /**
     * 流式请求时是否向上游追加 stream_options.include_usage
     */
    boolean streamOptionsIncludeUsage;

    /**
     * Anthropic 请求中 assistant 消息的 thinking 块是否回传为 reasoning_content
     */
    boolean replayThinking;

    /**
     * 该上游支持的 reasoning_effort 取值（小写）；null 表示默认的 low / medium / high
     */
    Set<String> supportedReasoningEfforts;

    /**
     * Anthropic 的 max_tokens 写到哪个字段
     */
    String maxTokensField;

    /**
     * 熔断状态，按上游名称在配置热更新之间复用
     */
    CircuitState circuit;

    /**
     * 当前进行中的请求数，按上游名称在配置热更新之间复用
     */
    AtomicInteger inFlight;

    public boolean isAvailable(long nowMillis) {
        return circuit.isAvailable(nowMillis);
    }
}
