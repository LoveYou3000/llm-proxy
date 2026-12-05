package com.zhang.llmproxy.router;

import com.zhang.llmproxy.TestSupport;
import com.zhang.llmproxy.config.LlmProxyProperties;
import com.zhang.llmproxy.metrics.ProxyMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RouterRegistry 的选路逻辑：加权轮询、会话粘性、熔断冷却
 */
class RouterRegistryTest {

    private RouterRegistry registry;

    @BeforeEach
    void setUp() {
        LlmProxyProperties properties = TestSupport.properties();
        properties.getProviders().add(TestSupport.provider("a", "http://a.test", "m"));
        properties.getProviders().add(TestSupport.provider("b", "http://b.test", "m"));
        properties.getProviders().add(TestSupport.provider("c", "http://c.test", "m"));
        registry = new RouterRegistry();
        ReflectionTestUtils.setField(registry, "properties", properties);
        ProxyMetrics metrics = new ProxyMetrics();
        ReflectionTestUtils.setField(metrics, "registry", new SimpleMeterRegistry());
        ReflectionTestUtils.setField(registry, "metrics", metrics);
        registry.init();
    }

    private List<String> names(List<ModelTarget> targets) {
        String[] names = new String[targets.size()];
        for (int i = 0; i < targets.size(); i++) {
            names[i] = targets.get(i).getProvider().getName();
        }
        return Arrays.asList(names);
    }

    @Test
    void unknownModelHasNoCandidates() {
        assertTrue(registry.plan("nope", null).isEmpty());
    }

    @Test
    void withoutSessionRequestsAreSpreadByRoundRobin() {
        assertEquals(Arrays.asList("a", "b", "c"), names(registry.plan("m", null)));
        assertEquals(Arrays.asList("b", "c", "a"), names(registry.plan("m", null)));
        assertEquals(Arrays.asList("c", "a", "b"), names(registry.plan("m", null)));
        assertEquals(Arrays.asList("a", "b", "c"), names(registry.plan("m", null)));
    }

    @Test
    void successBindsTheSessionAndLaterRequestsStickToThatProvider() {
        List<ModelTarget> first = registry.plan("m", "s1");
        ModelTarget chosen = first.get(0);
        registry.onSuccess(chosen, "s1");

        List<ModelTarget> second = registry.plan("m", "s1");
        assertEquals(chosen.getProvider().getName(), second.get(0).getProvider().getName());
        assertEquals(3, second.size(), "粘性命中时其余上游仍作为故障转移的备选排在后面");

        // 粘性请求不推进轮询：没有会话的下一个请求仍然轮到 b
        assertEquals("b", names(registry.plan("m", null)).get(0));
    }

    @Test
    void retryableFailureReleasesTheSessionBinding() {
        ModelTarget chosen = registry.plan("m", "s1").get(0);
        registry.onSuccess(chosen, "s1");
        registry.onFailure(chosen, "s1", UpstreamFailure.http(500, "{\"error\":{\"message\":\"boom\"}}", null, true));
        assertEquals(0, registry.sessions().size());

        List<ModelTarget> next = registry.plan("m", "s1");
        assertEquals(3, next.size());
        assertEquals("b", next.get(0).getProvider().getName());
    }

    @Test
    void nonRetryableFailureKeepsTheSessionBindingAndDoesNotOpenTheCircuit() {
        ModelTarget chosen = registry.plan("m", "s1").get(0);
        registry.onSuccess(chosen, "s1");
        registry.onFailure(chosen, "s1", UpstreamFailure.http(400, "{\"error\":{\"message\":\"bad request\"}}", null, false));
        assertEquals("a", registry.plan("m", "s1").get(0).getProvider().getName());
        assertTrue(chosen.getProvider().isAvailable(System.currentTimeMillis()));
    }

    @Test
    void providerInCooldownIsSkippedWhileAlternativesExist() {
        LlmProxyProperties.Routing routing = registry.current().getProperties().getRouting();
        ModelTarget a = registry.current().getRoutingTable().candidates("m").get(0);
        a.getProvider().getCircuit().recordFailure(System.currentTimeMillis(),
                routing.getCircuitBreaker().getCooldown().toMillis(), routing.getCircuitBreaker().getMinFailures() - 1);

        List<ModelTarget> plan = registry.plan("m", null);
        assertEquals(Arrays.asList("b", "c", "a"), names(plan), "冷却中的上游排到最后，实在没有别的选择时才会尝试");
    }

    @Test
    void cooldownIsSkippedOnlyOnceTheFailureThresholdIsReached() {
        ModelTarget a = registry.current().getRoutingTable().candidates("m").get(0);
        registry.onFailure(a, null, UpstreamFailure.http(503, null, null, true));
        assertEquals("a", names(registry.plan("m", null)).get(0));

        registry.onFailure(a, null, UpstreamFailure.http(503, null, null, true));
        assertEquals("b", names(registry.plan("m", null)).get(0));
    }

    @Test
    void sessionBoundToAProviderInCooldownIsMovedAndRebound() {
        ModelTarget a = registry.current().getRoutingTable().candidates("m").get(0);
        registry.onSuccess(a, "s1");
        a.getProvider().getCircuit().recordFailure(System.currentTimeMillis(), 60_000L, 1);

        List<ModelTarget> plan = registry.plan("m", "s1");
        assertEquals("b", names(plan).get(0));
        registry.onSuccess(plan.get(0), "s1");
        assertEquals("b", names(registry.plan("m", "s1")).get(0));
    }

    @Test
    void successClosesTheCircuit() {
        ModelTarget a = registry.current().getRoutingTable().candidates("m").get(0);
        registry.onFailure(a, null, UpstreamFailure.http(503, null, null, true));
        registry.onFailure(a, null, UpstreamFailure.http(503, null, null, true));
        registry.onSuccess(a, null);
        assertEquals("a", names(registry.plan("m", null)).get(0));
    }

    @Test
    void replacingConfigurationKeepsSessionBindingsByProviderName() {
        ModelTarget a = registry.current().getRoutingTable().candidates("m").get(0);
        registry.onSuccess(a, "s1");

        LlmProxyProperties next = TestSupport.properties();
        next.getProviders().add(TestSupport.provider("c", "http://c.test", "m"));
        next.getProviders().add(TestSupport.provider("a", "http://a.test", "m"));
        registry.replace(next);

        List<ModelTarget> plan = registry.plan("m", "s1");
        assertEquals("a", names(plan).get(0));
        assertEquals(Arrays.asList("c", "a"), names(registry.plan("m", null)));
    }

    @Test
    void reloadKeepsExistingCircuitState() {
        ModelTarget a = registry.current().getRoutingTable().candidates("m").get(0);
        registry.onFailure(a, null, UpstreamFailure.http(503, null, null, true));
        registry.onFailure(a, null, UpstreamFailure.http(503, null, null, true));

        LlmProxyProperties next = TestSupport.properties();
        next.getProviders().add(TestSupport.provider("a", "http://a.test", "m"));
        next.getProviders().add(TestSupport.provider("b", "http://b.test", "m"));
        registry.replace(next);
        assertEquals("b", names(registry.plan("m", null)).get(0));
    }

    @Test
    void invalidReplacementIsRejectedAndCurrentConfigStays() {
        LlmProxyProperties broken = TestSupport.properties();
        broken.getProviders().add(TestSupport.provider("x", "", "m"));
        try {
            registry.replace(broken);
            throw new AssertionError("非法配置应被拒绝");
        } catch (IllegalArgumentException expected) {
            assertEquals(Arrays.asList("a", "b", "c"), names(registry.plan("m", null)));
        }
    }

    @Test
    void sessionAffinityCanBeTurnedOff() {
        // 先让轮询前进一位，之后没有会话的请求会轮到 b
        registry.plan("m", null);
        registry.onSuccess(registry.current().getRoutingTable().candidates("m").get(0), "s1");
        assertEquals("a", names(registry.plan("m", "s1")).get(0), "开启粘性时命中绑定的上游");

        registry.current().getProperties().getRouting().getSessionAffinity().setEnabled(false);
        assertEquals("b", names(registry.plan("m", "s1")).get(0), "关闭粘性后退回普通轮询");
    }
}
