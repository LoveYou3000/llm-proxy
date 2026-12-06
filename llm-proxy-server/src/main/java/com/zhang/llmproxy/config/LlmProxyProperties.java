package com.zhang.llmproxy.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * llm-proxy 配置，对应 application.yaml 中 llm-proxy 前缀下的内容
 */
@Data
@ConfigurationProperties(prefix = "llm-proxy")
public class LlmProxyProperties {

    /**
     * 客户端调用本代理时使用的 API Key；为空表示不鉴权
     */
    private List<String> apiKeys = new ArrayList<>();

    /**
     * 路由策略
     */
    private Routing routing = new Routing();

    /**
     * 访问上游的 HTTP 设置
     */
    private Http http = new Http();

    /**
     * 响应里的 model 字段：upstream 保留上游返回的模型名；requested 改写为客户端请求的模型名
     */
    private ResponseModel responseModel = ResponseModel.UPSTREAM;

    /**
     * 上游列表，每个上游是一个 OpenAI Chat Completions 兼容接口
     */
    private List<Provider> providers = new ArrayList<>();

    /**
     * 插件机制。代理启动时从插件目录加载 jar，改动后需重启生效
     */
    private Plugins plugins = new Plugins();

    /**
     * 响应中 model 字段的取值方式
     */
    public enum ResponseModel {
        /**
         * 保留上游返回的模型名
         */
        UPSTREAM,
        /**
         * 改写为客户端请求的模型名
         */
        REQUESTED
    }

    @Data
    public static class Routing {

        /**
         * 单次请求最多尝试的上游个数（含第一个），0 表示不限制：每个候选上游至多尝试一次
         */
        private int maxAttempts = 0;

        /**
         * 触发故障转移的 4xx 状态码；5xx、连接失败、超时一律转移
         */
        private List<Integer> retryOnStatus = new ArrayList<>();

        /**
         * 熔断冷却
         */
        private CircuitBreaker circuitBreaker = new CircuitBreaker();

        /**
         * 会话粘性
         */
        private SessionAffinity sessionAffinity = new SessionAffinity();

        public Routing() {
            retryOnStatus.add(408);
            retryOnStatus.add(429);
        }

        public boolean isRetryOnStatus(int status) {
            return status >= 500 || retryOnStatus != null && retryOnStatus.contains(status);
        }
    }

    @Data
    public static class CircuitBreaker {

        /**
         * 上游连续失败达到该次数后进入冷却
         */
        private int minFailures = 2;

        /**
         * 冷却时长，冷却期内新请求优先选择其它上游，到期后自动恢复尝试
         */
        private Duration cooldown = Duration.ofSeconds(30);
    }

    @Data
    public static class SessionAffinity {

        /**
         * 同一会话是否尽量路由到同一上游
         */
        private boolean enabled = true;

        /**
         * 会话与上游绑定关系的保留时长，每次命中后续期
         */
        private Duration ttl = Duration.ofHours(1);
    }

    @Data
    public static class Http {

        /**
         * 建立连接超时
         */
        private Duration connectTimeout = Duration.ofSeconds(10);

        /**
         * 从连接池获取连接的等待超时
         */
        private Duration connectionRequestTimeout = Duration.ofSeconds(10);

        /**
         * 读取上游数据的超时（流式响应指两个数据块之间的最大间隔）
         */
        private Duration readTimeout = Duration.ofSeconds(300);

        /**
         * 连接池上限
         */
        private int maxConnections = 200;

        /**
         * 单个上游（按 host 计）的最大连接数
         */
        private int maxConnectionsPerRoute = 100;
    }

    @Data
    public static class Plugins {

        /**
         * 是否启用插件机制
         */
        private boolean enabled = true;

        /**
         * 插件目录，启动时扫描其中的 jar 并加载；目录不存在会自动创建
         */
        private String directory = "plugins";

        /**
         * 禁用插件的名单（按插件 name() 匹配）；jar 已加载但钩子不参与执行
         */
        private List<String> disabled = new ArrayList<>();

        /**
         * 插件各自的配置项，按插件 name() 分命名空间，通过 PluginContext.config 读取
         */
        private Map<String, Map<String, String>> config = new LinkedHashMap<>();
    }

    @Data
    public static class Provider {

        /**
         * 上游名称，全局唯一
         */
        private String name;

        /**
         * 上游地址，代理会在其后拼接 /chat/completions
         */
        private String baseUrl;

        /**
         * 上游 API Key，以 Authorization: Bearer 方式携带；为空则不带该请求头
         */
        private String apiKey;

        /**
         * 额外请求头，原样附加到发往上游的请求上
         */
        private Map<String, String> headers = new LinkedHashMap<>();

        /**
         * 负载均衡权重，默认 1；小于等于 0 表示停用该上游
         */
        private int weight = 1;

        /**
         * 建立连接超时，为空则使用全局设置
         */
        private Duration connectTimeout;

        /**
         * 读取上游数据超时，为空则使用全局设置
         */
        private Duration readTimeout;

        /**
         * 流式请求时是否向上游追加 stream_options.include_usage
         */
        private boolean streamOptionsIncludeUsage = false;

        /**
         * Anthropic 请求中 assistant 消息的 thinking 块是否回传为 reasoning_content
         */
        private boolean replayThinking = false;

        /**
         * 该上游支持的 reasoning_effort 取值；为空表示 low / medium / high
         */
        private List<String> supportedReasoningEfforts;

        /**
         * Anthropic 的 max_tokens 写到哪个字段
         */
        private String maxTokensField = "max_tokens";

        /**
         * 该上游提供的模型
         */
        private List<Model> models = new ArrayList<>();
    }

    @Data
    public static class Model {

        /**
         * 上游真实的模型名
         */
        private String name;

        /**
         * 客户端使用的名字；为空时客户端直接用 name 访问
         */
        private String alias;
    }
}
