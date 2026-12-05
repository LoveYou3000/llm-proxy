package com.zhang.llmproxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.router.CircuitState;
import com.zhang.llmproxy.router.ProviderTarget;
import com.zhang.llmproxy.util.JsonUtils;

import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试用的配置、上游与 JSON 构造工具
 */
public final class TestSupport {

    private TestSupport() {
    }

    public static LlmProxyProperties properties() {
        LlmProxyProperties properties = new LlmProxyProperties();
        properties.getRouting().getCircuitBreaker().setCooldown(Duration.ofSeconds(30));
        return properties;
    }

    public static LlmProxyProperties.Provider provider(String name, String baseUrl, String... models) {
        LlmProxyProperties.Provider provider = new LlmProxyProperties.Provider();
        provider.setName(name);
        provider.setBaseUrl(baseUrl);
        provider.setApiKey("key-" + name);
        for (String model : models) {
            LlmProxyProperties.Model entry = new LlmProxyProperties.Model();
            entry.setName(model);
            provider.getModels().add(entry);
        }
        return provider;
    }

    /**
     * 带默认设置的上游
     */
    public static ProviderTarget target(String name) {
        return customTarget().build(name);
    }

    /**
     * 需要改个别设置时使用的上游构造器
     */
    public static ProviderTargetBuilder customTarget() {
        return new ProviderTargetBuilder();
    }

    public static final class ProviderTargetBuilder {
        private int weight = 1;
        private boolean streamOptionsIncludeUsage;
        private boolean replayThinking;
        private java.util.Set<String> supportedReasoningEfforts;
        private String maxTokensField = "max_tokens";

        public ProviderTargetBuilder weight(int weight) {
            this.weight = weight;
            return this;
        }

        public ProviderTargetBuilder streamOptionsIncludeUsage() {
            this.streamOptionsIncludeUsage = true;
            return this;
        }

        public ProviderTargetBuilder replayThinking() {
            this.replayThinking = true;
            return this;
        }

        public ProviderTargetBuilder supportedReasoningEfforts(String... efforts) {
            this.supportedReasoningEfforts = new java.util.LinkedHashSet<>(java.util.Arrays.asList(efforts));
            return this;
        }

        public ProviderTargetBuilder maxTokensField(String field) {
            this.maxTokensField = field;
            return this;
        }

        public ProviderTarget build(String name) {
            return new ProviderTarget(name, "http://" + name + ".test/v1/chat/completions", "key",
                    Collections.<String, String>emptyMap(), weight, 10_000, 300_000, streamOptionsIncludeUsage, replayThinking,
                    supportedReasoningEfforts == null ? null : Collections.unmodifiableSet(supportedReasoningEfforts),
                    maxTokensField, new CircuitState(), new AtomicInteger());
        }
    }

    /**
     * 解析测试里的 JSON 字符串，非法时直接失败
     */
    public static JsonNode json(String text) {
        JsonNode node = JsonUtils.parse(text);
        if (node == null) {
            throw new AssertionError("测试数据不是合法的 JSON: " + text);
        }
        return node;
    }
}
