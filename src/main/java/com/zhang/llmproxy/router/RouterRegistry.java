package com.zhang.llmproxy.router;

import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.metrics.ProxyMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 路由注册中心：持有当前生效的配置快照，负责为请求挑选上游并维护熔断与会话粘性状态。
 * 熔断状态、进行中的请求数按上游名称保存，配置热更新后继续沿用
 */
@Slf4j
@Component
public class RouterRegistry {

    @Autowired
    private LlmProxyProperties properties;

    @Autowired
    private ProxyMetrics metrics;

    private volatile ProxyConfig current;

    private final Map<String, CircuitState> circuits = new ConcurrentHashMap<>();

    private final Map<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();

    private final SessionStore sessionStore = new SessionStore();

    @PostConstruct
    public void init() {
        replace(properties);
        if (current.getApiKeys().isEmpty()) {
            log.warn("未配置 llm-proxy.api-keys，任何客户端都可以不带 API Key 直接访问本代理");
        }
    }

    /**
     * 当前生效的配置快照
     */
    public ProxyConfig current() {
        return current;
    }

    public SessionStore sessions() {
        return sessionStore;
    }

    /**
     * 用一份重新绑定好的配置替换当前配置。校验失败时抛出 IllegalArgumentException，当前配置保持不变
     */
    public synchronized void replace(LlmProxyProperties next) {
        ProxyConfig built = ProxyConfig.build(next, circuits, inFlight);
        ProxyConfig previous = current;
        current = built;
        sessionStore.setTtl(built.getProperties().getRouting().getSessionAffinity().getTtl());
        metrics.syncProviders(built.getRoutingTable().getProviders(), sessionStore);
        if (previous == null) {
            log.info("路由表已加载: {} 个上游, {} 个模型 {}", built.getRoutingTable().getProviders().keySet(),
                    built.getRoutingTable().getModels().size(), built.getRoutingTable().getModels());
        } else {
            logDiff(previous, built);
        }
    }

    /**
     * 为一次请求挑选上游，返回按尝试顺序排列的候选列表（每个候选至多出现一次）：
     * 会话粘性命中的上游排第一；处于冷却中的上游被排到最后，只有其它上游都失败了才会轮到
     */
    public List<ModelTarget> plan(String model, String sessionKey) {
        ProxyConfig config = current;
        RoutingTable table = config.getRoutingTable();
        List<ModelTarget> candidates = table.candidates(model);
        if (candidates.size() <= 1) {
            return candidates;
        }
        long now = System.currentTimeMillis();
        List<ModelTarget> healthy = new ArrayList<>(candidates.size());
        for (ModelTarget target : candidates) {
            if (target.getProvider().isAvailable(now)) {
                healthy.add(target);
            }
        }
        if (healthy.isEmpty()) {
            return candidates;
        }
        String preferred = isAffinityEnabled(config) ? sessionStore.get(sessionKey) : null;
        ModelTarget sticky = null;
        if (preferred != null) {
            for (ModelTarget target : healthy) {
                if (target.getProvider().getName().equals(preferred)) {
                    sticky = target;
                    break;
                }
            }
            if (sticky == null) {
                // 绑定的上游已被移除或正在冷却：解除绑定，按轮询重新分配
                sessionStore.remove(sessionKey);
            }
        }
        List<ModelTarget> ordered = new ArrayList<>(candidates.size());
        if (sticky != null) {
            ordered.add(sticky);
            List<ModelTarget> rest = new ArrayList<>(healthy);
            rest.remove(sticky);
            ordered.addAll(resolve(table, model, rest, false));
        } else {
            ordered.addAll(resolve(table, model, healthy, true));
        }
        for (ModelTarget target : candidates) {
            if (!ordered.contains(target)) {
                ordered.add(target);
            }
        }
        return ordered;
    }

    /**
     * 请求在某个上游上成功：清除熔断计数，并把会话绑定到该上游
     */
    public void onSuccess(ModelTarget target, String sessionKey) {
        target.getProvider().getCircuit().recordSuccess();
        if (sessionKey != null) {
            sessionStore.put(sessionKey, target.getProvider().getName());
        }
    }

    /**
     * 请求在某个上游上失败：可重试的失败计入熔断，并解除会话与该上游的绑定
     */
    public void onFailure(ModelTarget target, String sessionKey, UpstreamFailure failure) {
        ProviderTarget provider = target.getProvider();
        LlmProxyProperties.Routing routing = current.getProperties().getRouting();
        if (failure.isRetryable()) {
            provider.getCircuit().recordFailure(System.currentTimeMillis(),
                    routing.getCircuitBreaker().getCooldown().toMillis(), routing.getCircuitBreaker().getMinFailures());
            if (sessionKey != null && provider.getName().equals(sessionStore.get(sessionKey))) {
                sessionStore.remove(sessionKey);
            }
        }
        if (!provider.isAvailable(System.currentTimeMillis())) {
            log.warn("上游 {} 连续失败，进入冷却 {}", provider.getName(), routing.getCircuitBreaker().getCooldown());
        }
    }

    public boolean isAffinityEnabled(ProxyConfig config) {
        return config.getProperties().getRouting().getSessionAffinity().isEnabled();
    }

    private List<ModelTarget> resolve(RoutingTable table, String model, List<ModelTarget> pool, boolean commit) {
        if (pool.isEmpty()) {
            return new ArrayList<>();
        }
        List<WeightedRoundRobin.Entry> entries = new ArrayList<>(pool.size());
        Map<String, ModelTarget> byName = new HashMap<>();
        for (ModelTarget target : pool) {
            String name = target.getProvider().getName();
            entries.add(new WeightedRoundRobin.Entry(name, target.getProvider().getWeight()));
            byName.put(name, target);
        }
        List<ModelTarget> ordered = new ArrayList<>(pool.size());
        for (String name : table.selector(model).rank(entries, commit)) {
            ModelTarget target = byName.get(name);
            if (target != null) {
                ordered.add(target);
            }
        }
        return ordered;
    }

    private void logDiff(ProxyConfig previous, ProxyConfig next) {
        RoutingTable before = previous.getRoutingTable();
        RoutingTable after = next.getRoutingTable();
        List<String> addedProviders = new ArrayList<>(after.getProviders().keySet());
        addedProviders.removeAll(before.getProviders().keySet());
        List<String> removedProviders = new ArrayList<>(before.getProviders().keySet());
        removedProviders.removeAll(after.getProviders().keySet());
        List<String> addedModels = new ArrayList<>(after.getModels());
        addedModels.removeAll(before.getModels());
        List<String> removedModels = new ArrayList<>(before.getModels());
        removedModels.removeAll(after.getModels());
        log.info("配置已热更新: 上游 {} 个, 模型 {} 个; 新增上游 {}, 移除上游 {}, 新增模型 {}, 移除模型 {}",
                after.getProviders().size(), after.getModels().size(), addedProviders, removedProviders, addedModels, removedModels);
    }
}
