package com.zhang.llmproxy.router;

import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.translate.ReasoningEffort;
import com.zhang.llmproxy.util.JsonUtils;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一份完整的运行期配置快照：绑定后的属性 + 派生出的路由表。
 * 整体不可变，热更新时整体替换，进行中的请求继续使用它开始时的那份快照
 */
@Slf4j
@Value
public class ProxyConfig {

    LlmProxyProperties properties;

    RoutingTable routingTable;

    /**
     * 客户端 API Key 集合（已去除空白项）
     */
    Set<String> apiKeys;

    /**
     * 快照生成时间（epoch 毫秒）
     */
    long createdAtMillis;

    private static final Set<String> KNOWN_REASONING_EFFORTS = new LinkedHashSet<>(ReasoningEffort.ORDER);

    /**
     * 校验配置并构建快照
     *
     * @param circuits 上游名称 → 熔断状态，跨热更新复用
     * @param inFlight 上游名称 → 进行中的请求数，跨热更新复用
     */
    public static ProxyConfig build(LlmProxyProperties properties, Map<String, CircuitState> circuits,
                                    Map<String, AtomicInteger> inFlight) {
        if (properties == null) {
            throw new IllegalArgumentException("缺少 llm-proxy 配置");
        }
        LlmProxyProperties.Http http = properties.getHttp() != null ? properties.getHttp() : new LlmProxyProperties.Http();
        LlmProxyProperties.Routing routing = properties.getRouting() != null ? properties.getRouting() : new LlmProxyProperties.Routing();
        List<String> errors = new ArrayList<>();
        if (routing.getMaxAttempts() < 0) {
            errors.add("llm-proxy.routing.max-attempts 不能为负数");
        }
        checkPositive(http.getConnectTimeout(), "llm-proxy.http.connect-timeout", errors);
        checkPositive(http.getConnectionRequestTimeout(), "llm-proxy.http.connection-request-timeout", errors);
        checkPositive(http.getReadTimeout(), "llm-proxy.http.read-timeout", errors);
        if (http.getMaxConnections() < 1 || http.getMaxConnectionsPerRoute() < 1) {
            errors.add("llm-proxy.http.max-connections / max-connections-per-route 必须大于 0");
        }
        LlmProxyProperties.CircuitBreaker breaker = routing.getCircuitBreaker();
        if (breaker == null) {
            breaker = new LlmProxyProperties.CircuitBreaker();
        }
        if (breaker.getMinFailures() < 1) {
            errors.add("llm-proxy.routing.circuit-breaker.min-failures 必须大于 0");
        }
        checkPositive(breaker.getCooldown(), "llm-proxy.routing.circuit-breaker.cooldown", errors);
        LlmProxyProperties.SessionAffinity affinity = routing.getSessionAffinity();
        if (affinity == null) {
            affinity = new LlmProxyProperties.SessionAffinity();
        }
        checkPositive(affinity.getTtl(), "llm-proxy.routing.session-affinity.ttl", errors);

        Map<String, ProviderTarget> providers = new LinkedHashMap<>();
        Map<String, List<ModelTarget>> targets = new LinkedHashMap<>();
        Map<String, String> modelOwners = new LinkedHashMap<>();
        int defaultConnectTimeout = (int) Math.min(Integer.MAX_VALUE, http.getConnectTimeout().toMillis());
        int defaultReadTimeout = (int) Math.min(Integer.MAX_VALUE, http.getReadTimeout().toMillis());

        List<LlmProxyProperties.Provider> providerConfigs = properties.getProviders() != null
                ? properties.getProviders() : Collections.<LlmProxyProperties.Provider>emptyList();
        for (int i = 0; i < providerConfigs.size(); i++) {
            LlmProxyProperties.Provider config = providerConfigs.get(i);
            String label = "llm-proxy.providers[" + i + "]";
            if (config == null) {
                errors.add(label + " 为空");
                continue;
            }
            String name = trim(config.getName());
            if (name.isEmpty()) {
                errors.add(label + " 缺少 name");
                continue;
            }
            if (providers.containsKey(name)) {
                errors.add("上游名称重复: " + name);
                continue;
            }
            if (JsonUtils.isBlank(config.getBaseUrl())) {
                errors.add(label + "(" + name + ") 缺少 base-url");
                continue;
            }
            if (config.getWeight() <= 0) {
                continue;
            }
            Integer connectTimeout = resolveTimeout(config.getConnectTimeout(), defaultConnectTimeout, label + ".connect-timeout", errors);
            Integer readTimeout = resolveTimeout(config.getReadTimeout(), defaultReadTimeout, label + ".read-timeout", errors);
            if (connectTimeout == null || readTimeout == null) {
                continue;
            }
            Set<String> efforts = null;
            if (config.getSupportedReasoningEfforts() != null && !config.getSupportedReasoningEfforts().isEmpty()) {
                efforts = new LinkedHashSet<>();
                for (String effort : config.getSupportedReasoningEfforts()) {
                    String normalized = effort == null ? "" : effort.trim().toLowerCase(Locale.ROOT);
                    if (!KNOWN_REASONING_EFFORTS.contains(normalized)) {
                        errors.add(label + ".supported-reasoning-efforts 含未知取值: " + effort);
                    } else {
                        efforts.add(normalized);
                    }
                }
            }
            String maxTokensField = trim(config.getMaxTokensField());
            if (maxTokensField.isEmpty()) {
                maxTokensField = "max_tokens";
            }
            Map<String, String> headers = new LinkedHashMap<>();
            if (config.getHeaders() != null) {
                for (Map.Entry<String, String> header : config.getHeaders().entrySet()) {
                    if (!JsonUtils.isBlank(header.getKey()) && header.getValue() != null) {
                        headers.put(header.getKey().trim(), header.getValue());
                    }
                }
            }
            ProviderTarget provider = new ProviderTarget(
                    name,
                    chatCompletionsUrl(config.getBaseUrl()),
                    JsonUtils.isBlank(config.getApiKey()) ? null : config.getApiKey().trim(),
                    Collections.unmodifiableMap(headers),
                    config.getWeight(),
                    connectTimeout,
                    readTimeout,
                    config.isStreamOptionsIncludeUsage(),
                    config.isReplayThinking(),
                    efforts == null ? null : Collections.unmodifiableSet(efforts),
                    maxTokensField,
                    circuits.computeIfAbsent(name, key -> new CircuitState()),
                    inFlight.computeIfAbsent(name, key -> new AtomicInteger()));
            providers.put(name, provider);

            List<LlmProxyProperties.Model> models = config.getModels() != null
                    ? config.getModels() : Collections.<LlmProxyProperties.Model>emptyList();
            for (int m = 0; m < models.size(); m++) {
                LlmProxyProperties.Model model = models.get(m);
                String modelLabel = label + ".models[" + m + "]";
                if (model == null || JsonUtils.isBlank(model.getName())) {
                    errors.add(modelLabel + " 缺少 name");
                    continue;
                }
                String modelName = model.getName().trim();
                addTarget(targets, modelOwners, modelName, modelName, name, provider);
                String alias = trim(model.getAlias());
                if (!alias.isEmpty() && !alias.equals(modelName)) {
                    addTarget(targets, modelOwners, alias, modelName, name, provider);
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("配置非法: " + String.join("; ", errors));
        }

        Map<String, WeightedRoundRobin> selectors = new LinkedHashMap<>();
        for (String model : targets.keySet()) {
            selectors.put(model, new WeightedRoundRobin());
        }
        RoutingTable routingTable = new RoutingTable(
                Collections.unmodifiableMap(targets),
                Collections.unmodifiableMap(selectors),
                Collections.unmodifiableList(new ArrayList<>(new TreeSet<>(targets.keySet()))),
                Collections.unmodifiableMap(providers));

        Set<String> apiKeys = new LinkedHashSet<>();
        if (properties.getApiKeys() != null) {
            for (String apiKey : properties.getApiKeys()) {
                if (!JsonUtils.isBlank(apiKey)) {
                    apiKeys.add(apiKey.trim());
                }
            }
        }
        return new ProxyConfig(properties, routingTable, Collections.unmodifiableSet(apiKeys), System.currentTimeMillis());
    }

    /**
     * name 与 alias 都算客户端可见的模型名；同一个名字可以出现在多个上游上，这些上游之间做负载均衡
     */
    private static void addTarget(Map<String, List<ModelTarget>> targets, Map<String, String> modelOwners,
                                  String clientModel, String upstreamModel, String providerName, ProviderTarget provider) {
        String owner = modelOwners.get(clientModel);
        if (owner != null && owner.equals(providerName)) {
            // 同一上游把两个不同的模型映射到了同一个客户端可见的名字，以前者为准
            log.warn("上游 {} 上的模型名 '{}' 重复出现，仅第一个生效", providerName, clientModel);
            return;
        }
        modelOwners.put(clientModel, providerName);
        List<ModelTarget> list = targets.get(clientModel);
        if (list == null) {
            list = new ArrayList<>();
            targets.put(clientModel, list);
        }
        list.add(new ModelTarget(provider, upstreamModel));
    }

    /**
     * base-url 后面拼接 /chat/completions；如果用户已经写全了地址则直接使用
     */
    static String chatCompletionsUrl(String baseUrl) {
        String base = baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base.endsWith("/chat/completions") ? base : base + "/chat/completions";
    }

    private static Integer resolveTimeout(Duration value, int defaultValue, String field, List<String> errors) {
        if (value == null) {
            return defaultValue;
        }
        if (value.isZero() || value.isNegative()) {
            errors.add(field + " 必须大于 0");
            return null;
        }
        return (int) Math.min(Integer.MAX_VALUE, value.toMillis());
    }

    private static void checkPositive(Duration value, String field, List<String> errors) {
        if (value == null || value.isZero() || value.isNegative()) {
            errors.add(field + " 必须大于 0");
        }
    }

    private static String trim(String text) {
        return text == null ? "" : text.trim();
    }
}
