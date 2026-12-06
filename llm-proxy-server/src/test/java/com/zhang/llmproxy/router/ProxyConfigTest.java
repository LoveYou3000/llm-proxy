package com.zhang.llmproxy.router;

import com.zhang.llmproxy.TestSupport;
import com.zhang.llmproxy.config.LlmProxyProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProxyConfigTest {

    private final ConcurrentHashMap<String, CircuitState> circuits = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();

    private ProxyConfig build(LlmProxyProperties properties) {
        return ProxyConfig.build(properties, circuits, inFlight);
    }

    @Test
    void modelIsRoutableByUpstreamNameAndByAlias() {
        LlmProxyProperties properties = TestSupport.properties();
        LlmProxyProperties.Provider provider = TestSupport.provider("p1", "https://a.test/v1", "openai/gpt-4o");
        provider.getModels().get(0).setAlias("gpt-4o");
        properties.getProviders().add(provider);

        ProxyConfig config = build(properties);
        assertEquals(2, config.getRoutingTable().getModels().size());
        List<ModelTarget> byName = config.getRoutingTable().candidates("openai/gpt-4o");
        List<ModelTarget> byAlias = config.getRoutingTable().candidates("gpt-4o");
        assertEquals("openai/gpt-4o", byName.get(0).getUpstreamModel());
        assertEquals("openai/gpt-4o", byAlias.get(0).getUpstreamModel(), "用别名访问时转发给上游的是真实的模型名");
        assertTrue(config.getRoutingTable().candidates("nope").isEmpty());
    }

    @Test
    void sameModelOnSeveralProvidersBecomesOnePoolInConfigOrder() {
        LlmProxyProperties properties = TestSupport.properties();
        properties.getProviders().add(TestSupport.provider("a", "https://a.test/v1", "m"));
        properties.getProviders().add(TestSupport.provider("b", "https://b.test/v1", "other"));
        properties.getProviders().get(1).getModels().get(0).setAlias("m");

        ProxyConfig config = build(properties);
        List<ModelTarget> candidates = config.getRoutingTable().candidates("m");
        assertEquals(2, candidates.size());
        assertEquals("a", candidates.get(0).getProvider().getName());
        assertEquals("other", candidates.get(1).getUpstreamModel());
        assertEquals("b", candidates.get(1).getProvider().getName());
    }

    @Test
    void baseUrlIsJoinedWithChatCompletions() {
        assertEquals("https://a.test/v1/chat/completions", ProxyConfig.chatCompletionsUrl("https://a.test/v1"));
        assertEquals("https://a.test/v1/chat/completions", ProxyConfig.chatCompletionsUrl("https://a.test/v1/"));
        assertEquals("https://a.test/v1/chat/completions", ProxyConfig.chatCompletionsUrl(" https://a.test/v1/chat/completions "));
        assertEquals("http://localhost:11434/chat/completions", ProxyConfig.chatCompletionsUrl("http://localhost:11434"));
    }

    @Test
    void nonPositiveWeightDisablesTheProvider() {
        LlmProxyProperties properties = TestSupport.properties();
        properties.getProviders().add(TestSupport.provider("off", "https://off.test/v1", "m"));
        properties.getProviders().get(0).setWeight(0);
        ProxyConfig config = build(properties);
        assertTrue(config.getRoutingTable().getProviders().isEmpty());
        assertTrue(config.getRoutingTable().getModels().isEmpty());
    }

    @Test
    void providerCanOverrideTimeouts() {
        LlmProxyProperties properties = TestSupport.properties();
        LlmProxyProperties.Provider provider = TestSupport.provider("p", "https://p.test", "m");
        provider.setConnectTimeout(Duration.ofSeconds(3));
        provider.setReadTimeout(Duration.ofSeconds(45));
        properties.getProviders().add(provider);
        properties.getHttp().setConnectTimeout(Duration.ofSeconds(10));

        ProviderTarget target = build(properties).getRoutingTable().candidates("m").get(0).getProvider();
        assertEquals(3_000, target.getConnectTimeoutMillis());
        assertEquals(45_000, target.getReadTimeoutMillis());

        LlmProxyProperties inherited = TestSupport.properties();
        inherited.getProviders().add(TestSupport.provider("p", "https://p.test", "m"));
        inherited.getHttp().setConnectTimeout(Duration.ofSeconds(7));
        assertEquals(7_000, build(inherited).getRoutingTable().candidates("m").get(0).getProvider().getConnectTimeoutMillis());
    }

    @Test
    void blankApiKeysAreDroppedAndOthersTrimmed() {
        LlmProxyProperties properties = TestSupport.properties();
        properties.setApiKeys(java.util.Arrays.asList(" sk-1 ", "", "  "));
        assertEquals(java.util.Collections.singleton("sk-1"), build(properties).getApiKeys());
    }

    @Test
    void invalidConfigurationIsRejectedWithAllProblems() {
        LlmProxyProperties properties = TestSupport.properties();
        properties.getProviders().add(null);
        properties.getProviders().add(TestSupport.provider("no-url", " ", "m"));
        LlmProxyProperties.Provider broken = TestSupport.provider("dup", "https://x.test", " ");
        broken.setSupportedReasoningEfforts(new java.util.ArrayList<>(java.util.Collections.singletonList("ultra")));
        properties.getProviders().add(broken);
        properties.getProviders().add(TestSupport.provider("dup", "https://x.test", "m"));
        properties.getRouting().setMaxAttempts(-1);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> build(properties));
        String message = error.getMessage();
        assertTrue(message.contains("providers[0] 为空"), message);
        assertTrue(message.contains("缺少 base-url"), message);
        assertTrue(message.contains("models[0] 缺少 name"), message);
        assertTrue(message.contains("未知取值: ultra"), message);
        assertTrue(message.contains("上游名称重复: dup"), message);
        assertTrue(message.contains("max-attempts"), message);
    }

    @Test
    void circuitStateAndInFlightCountersSurviveRebuilds() {
        LlmProxyProperties properties = TestSupport.properties();
        properties.getProviders().add(TestSupport.provider("p", "https://p.test", "m"));
        ProviderTarget first = build(properties).getRoutingTable().candidates("m").get(0).getProvider();
        first.getCircuit().recordFailure(1L, 1_000L, 1);
        first.getInFlight().incrementAndGet();

        ProviderTarget second = build(properties).getRoutingTable().candidates("m").get(0).getProvider();
        assertEquals(first.getCircuit(), second.getCircuit());
        assertEquals(first.getInFlight(), second.getInFlight());
        assertFalse(second.isAvailable(500L));
        assertEquals(1, second.getInFlight().get());
    }

    @Test
    void aliasEqualToNameIsNotRegisteredTwice() {
        LlmProxyProperties properties = TestSupport.properties();
        LlmProxyProperties.Provider provider = TestSupport.provider("p", "https://p.test", "m");
        provider.getModels().get(0).setAlias("m");
        properties.getProviders().add(provider);
        assertEquals(1, build(properties).getRoutingTable().candidates("m").size());
    }

    @Test
    void modelsListIsSorted() {
        LlmProxyProperties properties = TestSupport.properties();
        properties.getProviders().add(TestSupport.provider("p", "https://p.test", "zeta", "Alpha", "beta"));
        assertEquals(java.util.Arrays.asList("Alpha", "beta", "zeta"), build(properties).getRoutingTable().getModels());
        assertNull(build(properties).getRoutingTable().selector("unknown"));
    }
}
