package com.zhang.llmproxy.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.MockUpstream;
import com.zhang.llmproxy.TestSupport;
import com.zhang.llmproxy.plugin.api.LlmProxyPlugin;
import com.zhang.llmproxy.plugin.api.PluginRejectionException;
import com.zhang.llmproxy.plugin.api.ProxyExchange;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端：插件钩子在真实转发链路中的生效情况。
 * 上游只有一个（模型 real / plain），插件作为 Spring bean 注册，覆盖四个关键行为：
 * 拒绝请求、改写模型（改变路由）、改写非流式响应、改写流式 chunk
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "llm-proxy.api-keys[0]=sk-test"
})
class ProxyServicePluginIntegrationTest {

    private static final MockUpstream UPSTREAM = MockUpstream.start();

    private static final String ROLE_CHUNK = "data: {\"id\":\"c1\",\"model\":\"up\",\"choices\":[{\"index\":0,"
            + "\"delta\":{\"role\":\"assistant\",\"content\":\"\"},\"finish_reason\":null}]}\n\n";
    private static final String TEXT_CHUNK = "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hel\"},\"finish_reason\":null}]}\n\n";
    private static final String TEXT_CHUNK_2 = "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lo\"},\"finish_reason\":null}]}\n\n";
    private static final String DONE = "data: [DONE]\n\n";

    @DynamicPropertySource
    static void upstream(DynamicPropertyRegistry registry) {
        registry.add("llm-proxy.providers[0].name", () -> "mock");
        registry.add("llm-proxy.providers[0].base-url", UPSTREAM::baseUrl);
        registry.add("llm-proxy.providers[0].api-key", () -> "up-key");
        registry.add("llm-proxy.providers[0].models[0].name", () -> "real");
        registry.add("llm-proxy.providers[0].models[1].name", () -> "plain");
    }

    @TestConfiguration
    static class HookPlugins {

        /**
         * 拒绝以 blocked 开头的模型
         */
        @Bean
        LlmProxyPlugin requestRejector() {
            return new LlmProxyPlugin() {
                @Override
                public String name() {
                    return "test-reject";
                }

                @Override
                public int order() {
                    return -10;
                }

                @Override
                public void onRequest(ProxyExchange exchange, ObjectNode body) {
                    if (exchange.getModel().startsWith("blocked")) {
                        throw new PluginRejectionException(403, "模型被插件拦截: " + exchange.getModel());
                    }
                }
            };
        }

        /**
         * 把 virtual 改写为 real。virtual 没有配置在路由表里，只有插件改写后才能被路由
         */
        @Bean
        LlmProxyPlugin modelRewriter() {
            return new LlmProxyPlugin() {
                @Override
                public String name() {
                    return "test-model-rewrite";
                }

                @Override
                public void onRequest(ProxyExchange exchange, ObjectNode body) {
                    if ("virtual".equals(exchange.getModel())) {
                        body.put("model", "real");
                    }
                }
            };
        }

        /**
         * 改写发往上游的请求头：注入自定义头，覆盖 Authorization
         */
        @Bean
        LlmProxyPlugin upstreamHeaderInjector() {
            return new LlmProxyPlugin() {
                @Override
                public String name() {
                    return "test-upstream-header";
                }

                @Override
                public void onUpstreamRequest(ProxyExchange exchange, java.util.Map<String, String> headers) {
                    headers.put("X-Plugin-Header", "from-" + exchange.getProvider());
                    headers.put("Authorization", "Bearer plugin-key");
                }
            };
        }

        /**
         * 改写响应内容：非流式替换 message.content，流式把 delta.content 变大写
         */
        @Bean
        LlmProxyPlugin responseRewriter() {
            return new LlmProxyPlugin() {
                @Override
                public String name() {
                    return "test-response-rewrite";
                }

                @Override
                public int order() {
                    return 10;
                }

                @Override
                public void onResponse(ProxyExchange exchange, ObjectNode response) {
                    ((ObjectNode) response.path("choices").path(0).path("message"))
                            .put("content", "plugin-was-here");
                }

                @Override
                public boolean onResponseChunk(ProxyExchange exchange, ObjectNode chunk) {
                    JsonNode delta = chunk.path("choices").path(0).path("delta");
                    if (delta.isObject() && delta.path("content").isTextual()) {
                        ((ObjectNode) delta).put("content", delta.path("content").asText().toUpperCase(Locale.ROOT));
                    }
                    return true;
                }
            };
        }
    }

    @Autowired
    private TestRestTemplate rest;

    @AfterAll
    static void stopUpstream() {
        UPSTREAM.close();
    }

    @BeforeEach
    void resetUpstream() {
        UPSTREAM.reset();
    }

    @Test
    void pluginCanRejectRequestsBeforeRouting() {
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"blocked-1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        assertEquals(403, response.getStatusCodeValue());
        JsonNode error = TestSupport.json(response.getBody()).get("error");
        assertEquals("plugin_rejected", error.get("code").asText());
        assertTrue(error.get("message").asText().contains("被插件拦截"));
        assertEquals(0, UPSTREAM.requests().size(), "被拒绝的请求不应到达上游");
    }

    @Test
    void pluginCanRewriteTheModelBeforeRouting() {
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"virtual\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        assertEquals(200, response.getStatusCodeValue());
        assertEquals("real", UPSTREAM.request(0).json().get("model").asText(), "上游收到插件改写后的模型名");
    }

    @Test
    void pluginRewritesUpstreamRequestHeaders() {
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"plain\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        assertEquals(200, response.getStatusCodeValue());
        assertEquals("from-mock", UPSTREAM.request(0).header("x-plugin-header"), "插件注入的自定义头");
        assertEquals("Bearer plugin-key", UPSTREAM.request(0).header("authorization"), "插件覆盖上游凭证");
    }

    @Test
    void pluginRewritesNonStreamResponses() {
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"plain\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        assertEquals(200, response.getStatusCodeValue());
        assertEquals("plugin-was-here", TestSupport.json(response.getBody())
                .path("choices").path(0).path("message").path("content").asText());
    }

    @Test
    void pluginRewritesStreamChunks() {
        UPSTREAM.replyWith(request -> MockUpstream.Reply.sse(ROLE_CHUNK, TEXT_CHUNK, TEXT_CHUNK_2, DONE));
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"plain\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        assertEquals(200, response.getStatusCodeValue());
        assertTrue(response.getHeaders().getFirst("Content-Type").startsWith("text/event-stream"));
        String body = response.getBody();
        assertTrue(body.contains("\"content\":\"HEL\""), "chunk 被插件改写为 HEL: " + body);
        assertTrue(body.contains("\"content\":\"LO\""), "chunk 被插件改写为 LO: " + body);
        assertTrue(body.endsWith(DONE));
    }

    @Test
    void anthropicClientsGetRewrittenContentAfterConversion() {
        ResponseEntity<String> response = post("/v1/messages",
                "{\"model\":\"plain\",\"max_tokens\":20,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        assertEquals(200, response.getStatusCodeValue());
        // 插件改写的是内部 OpenAI 标准形，转换到 Anthropic 规范后内容仍是改写后的
        assertEquals("plugin-was-here", TestSupport.json(response.getBody())
                .path("content").path(0).path("text").asText());
    }

    private ResponseEntity<String> post(String path, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Authorization", "Bearer sk-test");
        return rest.postForEntity(path, new HttpEntity<>(jsonBody, headers), String.class);
    }
}
