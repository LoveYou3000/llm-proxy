package com.zhang.llmproxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.router.CircuitState;
import com.zhang.llmproxy.router.ModelTarget;
import com.zhang.llmproxy.router.ProviderTarget;
import com.zhang.llmproxy.router.RouterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.metrics.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端：真实的 HTTP 请求 → llm-proxy → 模拟的 OpenAI 兼容上游。
 * 每个用例使用自己的模型名与首条消息，互不共享加权轮询和会话粘性的状态。
 * 上游布局：a 与 b 都提供 p1..p16，只有 a 提供 s1..s20 与 alias；d1 同时配在一个连不上的上游和 b 上
 */
// Spring Boot 的测试默认关闭指标导出（只留 SimpleMeterRegistry），这里要验证 /actuator/prometheus，所以打开
@AutoConfigureMetrics
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "llm-proxy.api-keys[0]=sk-test",
        "llm-proxy.routing.circuit-breaker.min-failures=1",
        "llm-proxy.routing.circuit-breaker.cooldown=1ms"
})
class ProxyIntegrationTest {

    private static final String CLIENT_KEY = "sk-test";

    private static final MockUpstream UPSTREAM_A = MockUpstream.start();
    private static final MockUpstream UPSTREAM_B = MockUpstream.start();

    private static final List<String> SHARED_MODELS = new ArrayList<>();
    private static final List<String> ONLY_A_MODELS = new ArrayList<>();

    static {
        for (int i = 1; i <= 16; i++) {
            SHARED_MODELS.add("p" + i);
        }
        for (int i = 1; i <= 20; i++) {
            ONLY_A_MODELS.add("s" + i);
        }
    }

    @DynamicPropertySource
    static void upstreams(DynamicPropertyRegistry registry) {
        registry.add("llm-proxy.providers[0].name", () -> "a");
        registry.add("llm-proxy.providers[0].base-url", UPSTREAM_A::baseUrl);
        registry.add("llm-proxy.providers[0].api-key", () -> "up-a");
        registry.add("llm-proxy.providers[0].headers[X-Extra]", () -> "yes");
        int index = 0;
        for (String model : SHARED_MODELS) {
            registry.add("llm-proxy.providers[0].models[" + index + "].name", () -> model);
            index++;
        }
        for (String model : ONLY_A_MODELS) {
            registry.add("llm-proxy.providers[0].models[" + index + "].name", () -> model);
            index++;
        }
        registry.add("llm-proxy.providers[0].models[" + index + "].name", () -> "real-a");
        registry.add("llm-proxy.providers[0].models[" + index + "].alias", () -> "alias");

        // 任何端口都监听不到的地址，用来验证连接失败时的转移
        registry.add("llm-proxy.providers[1].name", () -> "dead");
        registry.add("llm-proxy.providers[1].base-url", () -> "http://127.0.0.1:1/v1");
        registry.add("llm-proxy.providers[1].models[0].name", () -> "d1");

        registry.add("llm-proxy.providers[2].name", () -> "b");
        registry.add("llm-proxy.providers[2].base-url", UPSTREAM_B::baseUrl);
        registry.add("llm-proxy.providers[2].api-key", () -> "up-b");
        int bIndex = 0;
        for (String model : SHARED_MODELS) {
            registry.add("llm-proxy.providers[2].models[" + bIndex + "].name", () -> model);
            bIndex++;
        }
        registry.add("llm-proxy.providers[2].models[" + bIndex + "].name", () -> "d1");
    }

    private static final String ROLE_CHUNK = "data: {\"id\":\"chatcmpl-1\",\"model\":\"upstream-model\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"},\"finish_reason\":null}]}\n\n";
    private static final String TEXT_CHUNK = "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hel\"},\"finish_reason\":null}]}\n\n";
    private static final String DONE = "data: [DONE]\n\n";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private RouterRegistry routerRegistry;

    @BeforeEach
    void resetUpstreams() {
        UPSTREAM_A.reset();
        UPSTREAM_B.reset();
    }

    @AfterAll
    static void stopUpstreams() {
        UPSTREAM_A.close();
        UPSTREAM_B.close();
    }

    // ---------------------------------------------------------------- OpenAI 规范

    @Test
    void openAiRequestsAreForwardedAsIsWithTheClientKeyReplaced() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.json(MockUpstream.COMPLETION)
                .header("x-request-id", "req-123").header("x-ratelimit-remaining", "7").header("x-secret-header", "nope"));
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"s1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi s1\"}],\"temperature\":0.3,\"top_p\":0.9,"
                        + "\"response_format\":{\"type\":\"json_object\"},\"custom_field\":{\"x\":1}}", bearer());

        assertEquals(200, response.getStatusCodeValue());
        assertTrue(response.getHeaders().getFirst("Content-Type").startsWith("application/json"));
        assertEquals(MockUpstream.COMPLETION, response.getBody(), "上游同为 OpenAI 规范，响应体原样透传");
        assertEquals("a", response.getHeaders().getFirst("X-LLM-Proxy-Provider"));
        assertEquals("req-123", response.getHeaders().getFirst("x-request-id"), "排查问题用的响应头透出");
        assertEquals("7", response.getHeaders().getFirst("x-ratelimit-remaining"));
        assertNull(response.getHeaders().getFirst("x-secret-header"), "其余上游响应头不透出");

        MockUpstream.Request upstream = UPSTREAM_A.request(0);
        assertEquals("/v1/chat/completions", upstream.getPath());
        assertEquals("Bearer up-a", upstream.header("authorization"), "客户端的 Key 不能带到上游");
        assertEquals("yes", upstream.header("x-extra"), "配置里的额外请求头");
        assertEquals("application/json", upstream.header("content-type").split(";")[0]);
        JsonNode sent = upstream.json();
        assertEquals("s1", sent.get("model").asText());
        assertEquals(0.3, sent.get("temperature").asDouble(), 1e-9);
        assertEquals(0.9, sent.get("top_p").asDouble(), 1e-9);
        assertTrue(sent.has("response_format"), "未知字段原样透传");
        assertTrue(sent.has("custom_field"));
        assertFalse(sent.has("stream"));
    }

    @Test
    void aliasIsTranslatedToTheUpstreamModelName() {
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"alias\",\"messages\":[{\"role\":\"user\",\"content\":\"hi alias\"}]}", bearer());
        assertEquals(200, response.getStatusCodeValue());
        assertEquals("real-a", UPSTREAM_A.request(0).json().get("model").asText());
        assertEquals("upstream-model", TestSupport.json(response.getBody()).get("model").asText(), "默认保留上游返回的模型名");
    }

    @Test
    void openAiStreamIsPassedThroughByteForByte() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.sse(ROLE_CHUNK, TEXT_CHUNK, DONE));
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"s2\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi s2\"}]}", bearer());

        assertEquals(200, response.getStatusCodeValue());
        assertTrue(response.getHeaders().getFirst("Content-Type").startsWith("text/event-stream"));
        assertEquals(ROLE_CHUNK + TEXT_CHUNK + DONE, response.getBody());
        assertTrue(UPSTREAM_A.request(0).json().get("stream").asBoolean());
    }

    @Test
    void upstreamDroppingTheDoneMarkerGetsOneAppended() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.sse(TEXT_CHUNK));
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"s3\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi s3\"}]}", bearer());
        assertEquals(TEXT_CHUNK + DONE, response.getBody(), "缺少结束标记时补上，客户端才能正常结束迭代");
    }

    @Test
    void jsonReplyToAStreamRequestIsWrappedIntoAStream() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.json(MockUpstream.COMPLETION));
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"s4\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi s4\"}]}", bearer());
        assertEquals(200, response.getStatusCodeValue());
        assertTrue(response.getHeaders().getFirst("Content-Type").startsWith("text/event-stream"));
        assertEquals("data: " + MockUpstream.COMPLETION + "\n\n" + DONE, response.getBody());
    }

    @Test
    void streamReplyToANonStreamRequestIsAggregated() {
        String second = "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lo\"},\"finish_reason\":null}]}\n\n";
        String finish = "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":2,\"total_tokens\":6}}\n\n";
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.sse(ROLE_CHUNK, TEXT_CHUNK, second, finish, DONE));
        ResponseEntity<String> response = post("/v1/chat/completions",
                "{\"model\":\"s5\",\"messages\":[{\"role\":\"user\",\"content\":\"hi s5\"}]}", bearer());
        assertEquals(200, response.getStatusCodeValue());
        JsonNode completion = TestSupport.json(response.getBody());
        assertEquals("chat.completion", completion.get("object").asText());
        assertEquals("Hello", completion.get("choices").get(0).get("message").get("content").asText());
        assertEquals("stop", completion.get("choices").get(0).get("finish_reason").asText());
        assertEquals(6, completion.get("usage").get("total_tokens").asInt());
    }

    // ---------------------------------------------------------------- Anthropic 规范

    @Test
    void anthropicRequestsAreTranslatedAndSoIsTheResponse() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.json(
                "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"model\":\"upstream-model\",\"choices\":[{\"index\":0,\"message\":"
                        + "{\"role\":\"assistant\",\"reasoning_content\":\"thinking...\",\"content\":\"It is sunny.\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":7,\"prompt_tokens_details\":{\"cached_tokens\":20}}}"));
        String body = "{\"model\":\"s6\",\"max_tokens\":1024,\"temperature\":0.1,\"system\":[{\"type\":\"text\",\"text\":\"Be brief.\"}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"Weather in Beijing?\"}]},"
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"get_weather\",\"input\":{\"city\":\"Beijing\"}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"toolu_1\",\"content\":\"sunny\"}]}],"
                + "\"tools\":[{\"name\":\"get_weather\",\"description\":\"Get weather\",\"input_schema\":{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}}],"
                + "\"tool_choice\":{\"type\":\"auto\"},\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":8000}}";
        ResponseEntity<String> response = anthropic("/v1/messages", body);

        assertEquals(200, response.getStatusCodeValue());
        assertEquals("a", response.getHeaders().getFirst("X-LLM-Proxy-Provider"));
        MockUpstream.Request upstreamRequest = UPSTREAM_A.request(0);
        assertEquals("/v1/chat/completions", upstreamRequest.getPath());
        assertEquals("Bearer up-a", upstreamRequest.header("authorization"), "x-api-key 里客户端的 Key 不会带到上游");
        JsonNode sent = upstreamRequest.json();
        assertEquals("s6", sent.get("model").asText());
        assertFalse(sent.get("stream").asBoolean());
        assertEquals(1024, sent.get("max_tokens").asInt());
        assertEquals(0.1, sent.get("temperature").asDouble(), 1e-9);
        assertEquals("medium", sent.get("reasoning_effort").asText(), "budget_tokens=8000 对应 medium");
        JsonNode messages = sent.get("messages");
        assertEquals(4, messages.size());
        assertEquals("system", messages.get(0).get("role").asText());
        assertEquals("Be brief.", messages.get(0).get("content").asText());
        assertEquals("Weather in Beijing?", messages.get(1).get("content").asText());
        assertEquals("get_weather", messages.get(2).get("tool_calls").get(0).get("function").get("name").asText());
        assertEquals("tool", messages.get(3).get("role").asText());
        assertEquals("sunny", messages.get(3).get("content").asText());
        assertEquals("get_weather", sent.get("tools").get(0).get("function").get("name").asText());
        assertEquals("auto", sent.get("tool_choice").asText());
        assertFalse(sent.has("thinking"), "Anthropic 特有的字段不带到上游");

        JsonNode anthropic = TestSupport.json(response.getBody());
        assertEquals("message", anthropic.get("type").asText());
        assertEquals("assistant", anthropic.get("role").asText());
        assertEquals("chatcmpl-1", anthropic.get("id").asText());
        assertEquals(2, anthropic.get("content").size());
        assertEquals("thinking", anthropic.get("content").get(0).get("type").asText());
        assertEquals("thinking...", anthropic.get("content").get(0).get("thinking").asText());
        assertEquals("It is sunny.", anthropic.get("content").get(1).get("text").asText());
        assertEquals("end_turn", anthropic.get("stop_reason").asText());
        assertEquals(80, anthropic.get("usage").get("input_tokens").asInt());
        assertEquals(7, anthropic.get("usage").get("output_tokens").asInt());
        assertEquals(20, anthropic.get("usage").get("cache_read_input_tokens").asInt());
    }

    @Test
    void anthropicStreamIsConvertedEventByEvent() {
        String reasoning = "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"hmm\"},\"finish_reason\":null}]}\n\n";
        String finish = "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n";
        String usage = "data: {\"id\":\"chatcmpl-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":2}}\n\n";
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.sse(
                ": OPENROUTER PROCESSING\n\n", ROLE_CHUNK, reasoning, TEXT_CHUNK, ": keep-alive\n\n", finish, usage, DONE));
        ResponseEntity<String> response = anthropic("/v1/messages",
                "{\"model\":\"s7\",\"max_tokens\":50,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi s7\"}]}");

        assertEquals(200, response.getStatusCodeValue());
        assertTrue(response.getHeaders().getFirst("Content-Type").startsWith("text/event-stream"));
        assertTrue(UPSTREAM_A.request(0).json().get("stream").asBoolean());
        // 提交之前的心跳直接丢弃；提交之后上游的心跳转成 ping
        assertEquals(Arrays.asList("message_start", "ping", "content_block_start", "content_block_delta", "content_block_stop",
                "content_block_start", "content_block_delta", "ping", "content_block_stop", "message_delta", "message_stop"),
                sseEvents(response.getBody()));
        JsonNode messageDelta = sseData(frame(response.getBody(), "message_delta"));
        assertEquals("end_turn", messageDelta.get("delta").get("stop_reason").asText());
        assertEquals(12, messageDelta.get("usage").get("input_tokens").asInt());
        assertEquals(2, messageDelta.get("usage").get("output_tokens").asInt());
    }

    @Test
    void jsonReplyToAnAnthropicStreamRequestIsExpandedIntoEvents() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.json(MockUpstream.COMPLETION));
        ResponseEntity<String> response = anthropic("/v1/messages",
                "{\"model\":\"s8\",\"max_tokens\":50,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi s8\"}]}");
        assertEquals(Arrays.asList("message_start", "ping", "content_block_start", "content_block_delta", "content_block_stop",
                "message_delta", "message_stop"), sseEvents(response.getBody()));
    }

    // ---------------------------------------------------------------- 故障转移

    @Test
    void serverErrorsFailOverToTheNextProvider() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.error(500, "a is broken"));
        ResponseEntity<String> response = openAi("p1", "{\"model\":\"p1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi p1\"}]}");
        assertEquals(200, response.getStatusCodeValue());
        assertEquals("b", response.getHeaders().getFirst("X-LLM-Proxy-Provider"));
        assertEquals(MockUpstream.COMPLETION, response.getBody());
        assertEquals(1, UPSTREAM_A.requests().size());
        assertEquals(1, UPSTREAM_B.requests().size());
    }

    @Test
    void errorEventBeforeAnyContentFailsOver() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.sse("data: {\"error\":{\"message\":\"provider overloaded\",\"code\":529}}\n\n"));
        ResponseEntity<String> response = anthropic("/v1/messages",
                "{\"model\":\"p2\",\"max_tokens\":50,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi p2\"}]}");
        assertEquals(200, response.getStatusCodeValue(), "客户端只会看到成功那条流");
        assertEquals("b", response.getHeaders().getFirst("X-LLM-Proxy-Provider"));
        assertEquals(1, UPSTREAM_A.requests().size());
        assertEquals(Arrays.asList("message_start", "ping", "content_block_start", "content_block_delta", "content_block_stop",
                "message_delta", "message_stop"), sseEvents(response.getBody()));
    }

    @Test
    void emptyStreamFailsOverButIsDeliveredWhenThereIsNoAlternative() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.sse(ROLE_CHUNK, DONE));
        ResponseEntity<String> shared = openAi("p3", "{\"model\":\"p3\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi p3\"}]}");
        assertEquals("b", shared.getHeaders().getFirst("X-LLM-Proxy-Provider"), "没有任何内容的流视为失败，换上游");
        assertEquals(1, UPSTREAM_B.requests().size());

        ResponseEntity<String> alone = openAi("s9", "{\"model\":\"s9\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi s9\"}]}");
        assertEquals(200, alone.getStatusCodeValue());
        assertEquals("a", alone.getHeaders().getFirst("X-LLM-Proxy-Provider"));
        assertEquals(ROLE_CHUNK + DONE, alone.getBody(), "没有别的上游可选时，把上游的空结果原样交给客户端");
    }

    @Test
    void connectionFailureFailsOver() {
        ResponseEntity<String> response = openAi("d1", "{\"model\":\"d1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi d1\"}]}");
        assertEquals(200, response.getStatusCodeValue());
        assertEquals("b", response.getHeaders().getFirst("X-LLM-Proxy-Provider"));
        assertEquals("d1", UPSTREAM_B.request(0).json().get("model").asText());
    }

    @Test
    void nonRetryableErrorsAreReturnedWithoutFailingOver() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.error(400, "context length exceeded"));
        ResponseEntity<String> response = openAi("p4", "{\"model\":\"p4\",\"messages\":[{\"role\":\"user\",\"content\":\"hi p4\"}]}");
        assertEquals(400, response.getStatusCodeValue());
        assertTrue(response.getBody().contains("context length exceeded"));
        assertEquals(1, UPSTREAM_A.requests().size());
        assertEquals(0, UPSTREAM_B.requests().size(), "请求本身的问题换上游也没用");
    }

    @Test
    void whenEveryProviderFailsTheLastErrorIsReturned() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.error(503, "a unavailable"));
        UPSTREAM_B.replyWith(request -> MockUpstream.Reply.error(429, "b rate limited"));
        ResponseEntity<String> response = openAi("p5", "{\"model\":\"p5\",\"messages\":[{\"role\":\"user\",\"content\":\"hi p5\"}]}");
        assertEquals(429, response.getStatusCodeValue(), "返回最后一个上游的状态码");
        assertTrue(response.getBody().contains("b rate limited"));
        assertEquals(1, UPSTREAM_A.requests().size());
        assertEquals(1, UPSTREAM_B.requests().size());
    }

    @Test
    void upstreamErrorsAreReportedInTheClientsOwnFormat() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.error(429, "slow down").header("Retry-After", "9"));
        ResponseEntity<String> anthropic = anthropic("/v1/messages",
                "{\"model\":\"s10\",\"max_tokens\":50,\"messages\":[{\"role\":\"user\",\"content\":\"hi s10\"}]}");
        assertEquals(429, anthropic.getStatusCodeValue());
        assertEquals("9", anthropic.getHeaders().getFirst("Retry-After"));
        JsonNode error = TestSupport.json(anthropic.getBody());
        assertEquals("error", error.get("type").asText());
        assertEquals("rate_limit_error", error.get("error").get("type").asText());
        assertEquals("slow down", error.get("error").get("message").asText());

        ResponseEntity<String> openAi = openAi("s11", "{\"model\":\"s11\",\"messages\":[{\"role\":\"user\",\"content\":\"hi s11\"}]}");
        assertEquals(429, openAi.getStatusCodeValue());
        assertTrue(openAi.getBody().contains("\"error\":{\"message\":\"slow down\",\"type\":\"upstream_error\"}"),
                "OpenAI 客户端拿到的是上游原始的错误体");
    }

    @Test
    void errorAfterContentStartedIsReportedInsideTheStream() {
        String partial = "data: {\"id\":\"c\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"partial\"},\"finish_reason\":null}]}\n\n";
        String inStreamError = "data: {\"error\":{\"message\":\"provider dropped\",\"code\":500}}\n\n";
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.sse(partial, inStreamError));

        ResponseEntity<String> openAi = openAi("s12", "{\"model\":\"s12\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi s12\"}]}");
        assertEquals(200, openAi.getStatusCodeValue(), "响应已经提交，状态码改不了，只能在流里报告");
        assertTrue(openAi.getBody().startsWith(partial));
        assertTrue(openAi.getBody().contains("\"code\":\"upstream_stream_interrupted\""));
        assertTrue(openAi.getBody().endsWith(DONE));

        ResponseEntity<String> anthropic = anthropic("/v1/messages",
                "{\"model\":\"s13\",\"max_tokens\":20,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi s13\"}]}");
        List<String> events = sseEvents(anthropic.getBody());
        assertEquals("error", events.get(events.size() - 1), "error 之后不再有 message_stop");
        assertFalse(events.contains("message_stop"));
        assertTrue(anthropic.getBody().contains("provider dropped"));

        // 流中断的那次尝试只记一次失败：不能记成成功，也不能把请求当成成功而清掉熔断计数
        String metrics = get("/actuator/prometheus").getBody();
        assertNotNull(metricLine(metrics, "llm_proxy_upstream_attempts_total", "model=\"s12\"", "provider=\"a\"",
                "outcome=\"retryable_failure\"", "reason=\"stream_error\"", "status=\"500\""), metrics);
        assertNull(metricLine(metrics, "llm_proxy_upstream_attempts_total", "model=\"s12\"", "outcome=\"success\""),
                "流中断的尝试不能记成成功");
        assertNotNull(metricLine(metrics, "llm_proxy_requests_total", "model=\"s12\"", "outcome=\"error\"",
                "status=\"200\"", "stream=\"true\""), metrics);
        assertTrue(provider("s12", "a").getCircuit().getOpenUntilMillis() > 0, "流中断应计入熔断，不能被当成成功清掉");
    }

    @Test
    void providerInCooldownIsSkippedUntilItRecovers() {
        CircuitState circuit = provider("p6", "a").getCircuit();
        circuit.recordFailure(System.currentTimeMillis(), 60_000L, 1);
        try {
            ResponseEntity<String> response = openAi("p6", "{\"model\":\"p6\",\"messages\":[{\"role\":\"user\",\"content\":\"hi p6\"}]}");
            assertEquals("b", response.getHeaders().getFirst("X-LLM-Proxy-Provider"));
            assertEquals(0, UPSTREAM_A.requests().size(), "冷却中的上游不应收到请求");
        } finally {
            circuit.recordSuccess();
        }
        assertEquals(200, openAi("p6", "{\"model\":\"p6\",\"messages\":[{\"role\":\"user\",\"content\":\"hi again p6\"}]}").getStatusCodeValue());
    }

    // ---------------------------------------------------------------- 路由策略

    @Test
    void requestsWithoutASessionAreSpreadByRoundRobin() {
        for (int i = 1; i <= 4; i++) {
            openAi("p7", "{\"model\":\"p7\",\"messages\":[{\"role\":\"user\",\"content\":\"message " + i + "\"}]}");
        }
        assertEquals(2, UPSTREAM_A.requests().size());
        assertEquals(2, UPSTREAM_B.requests().size());
        assertEquals("message 1", UPSTREAM_A.request(0).json().get("messages").get(0).get("content").asText());
        assertEquals("message 2", UPSTREAM_B.request(0).json().get("messages").get(0).get("content").asText());
        assertEquals("message 3", UPSTREAM_A.request(1).json().get("messages").get(0).get("content").asText());
        assertEquals("message 4", UPSTREAM_B.request(1).json().get("messages").get(0).get("content").asText());
    }

    @Test
    void sameConversationSticksToOneProvider() {
        String conversation = "{\"model\":\"p8\",\"messages\":[{\"role\":\"user\",\"content\":\"the same first message\"},"
                + "{\"role\":\"assistant\",\"content\":\"reply\"},{\"role\":\"user\",\"content\":\"%s\"}]}";
        List<String> providers = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            providers.add(providerOf(openAi("p8", String.format(conversation, "turn " + i))));
        }
        assertEquals(Arrays.asList("a", "a", "a"), providers, "首条消息相同，视为同一会话");
    }

    @Test
    void explicitSessionHeaderIsHonouredAndDoesNotAdvanceTheRotation() {
        String body = "{\"model\":\"p9\",\"messages\":[{\"role\":\"user\",\"content\":\"different message %s\"}]}";
        List<String> byHeader = new ArrayList<>();
        for (int i = 1; i <= 2; i++) {
            ResponseEntity<String> response = post("/v1/chat/completions", String.format(body, i),
                    "X-Session-Id", "session-xyz", "Authorization", "Bearer " + CLIENT_KEY);
            byHeader.add(providerOf(response));
        }
        assertEquals(Arrays.asList("a", "a"), byHeader, "显式的会话头优先于消息内容");

        assertEquals("b", providerOf(openAi("p9", String.format(body, 3))), "粘性请求不占用轮询");
    }

    @Test
    void stickySessionFollowsTheProviderWhenItStopsWorking() {
        String body = "{\"model\":\"p10\",\"messages\":[{\"role\":\"user\",\"content\":\"sticky chat\"}]}";
        assertEquals("a", providerOf(openAi("p10", body)));

        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.error(503, "a is down"));
        assertEquals("b", providerOf(openAi("p10", body)), "绑定的上游不可用时自动切换");

        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.json(MockUpstream.COMPLETION));
        assertEquals("b", providerOf(openAi("p10", body)), "会话改为绑定到新的上游");
    }

    // ---------------------------------------------------------------- 鉴权、模型列表、指标

    @Test
    void clientApiKeyIsRequiredOnTheApiEndpointsOnly() {
        assertEquals(401, post("/v1/chat/completions", "{\"model\":\"s14\",\"messages\":[]}").getStatusCodeValue());
        assertEquals(401, post("/v1/chat/completions", "{\"model\":\"s14\",\"messages\":[]}", "Authorization", "Bearer wrong").getStatusCodeValue());
        ResponseEntity<String> unauthorized = post("/v1/chat/completions", "{\"model\":\"s14\",\"messages\":[]}", "Authorization", "Bearer wrong");
        assertEquals("invalid_api_key", TestSupport.json(unauthorized.getBody()).get("error").get("code").asText());
        assertEquals("Bearer", unauthorized.getHeaders().getFirst("WWW-Authenticate"));

        ResponseEntity<String> anthropicStyle = post("/v1/messages", "{\"model\":\"s14\",\"max_tokens\":1,\"messages\":[]}",
                "x-api-key", "wrong", "anthropic-version", "2023-06-01");
        assertEquals(401, anthropicStyle.getStatusCodeValue());
        assertEquals("authentication_error", TestSupport.json(anthropicStyle.getBody()).get("error").get("type").asText());

        ResponseEntity<String> bareToken = post("/v1/chat/completions", "{\"model\":\"s14\",\"messages\":[{\"role\":\"user\",\"content\":\"hi s14\"}]}",
                "Authorization", CLIENT_KEY);
        assertEquals(200, bareToken.getStatusCodeValue(), "不写 Bearer 前缀也接受");
        assertEquals(0, UPSTREAM_B.requests().size());

        HttpHeaders preflight = new HttpHeaders();
        preflight.setOrigin("https://example.com");
        preflight.setAccessControlRequestMethod(HttpMethod.POST);
        ResponseEntity<String> options = rest.exchange("/v1/chat/completions", HttpMethod.OPTIONS, new HttpEntity<>(preflight), String.class);
        assertEquals(200, options.getStatusCodeValue(), "浏览器的 CORS 预检不带凭证，不能拦截");
        assertEquals("*", options.getHeaders().getFirst("Access-Control-Allow-Origin"));
        assertEquals(200, get("/actuator/health").getStatusCodeValue(), "管理端点不走客户端鉴权");
    }

    @Test
    void modelsEndpointAnswersInTheFormatTheClientExpects() {
        JsonNode openAi = TestSupport.json(get("/v1/models", "Authorization", "Bearer " + CLIENT_KEY).getBody());
        assertEquals("list", openAi.get("object").asText());
        List<String> ids = new ArrayList<>();
        for (JsonNode model : openAi.get("data")) {
            ids.add(model.get("id").asText());
            assertEquals("model", model.get("object").asText());
        }
        assertTrue(ids.containsAll(Arrays.asList("p1", "s1", "alias", "real-a", "d1")), ids.toString());

        JsonNode anthropic = TestSupport.json(get("/v1/models", "anthropic-version", "2023-06-01", "x-api-key", CLIENT_KEY).getBody());
        assertEquals("model", anthropic.get("data").get(0).get("type").asText());
        assertEquals(ids.get(0), anthropic.get("first_id").asText());
        assertFalse(anthropic.get("has_more").asBoolean());

        assertEquals(200, get("/v1/models/alias", "Authorization", "Bearer " + CLIENT_KEY).getStatusCodeValue());
        ResponseEntity<String> missing = get("/v1/models/nope", "Authorization", "Bearer " + CLIENT_KEY);
        assertEquals(404, missing.getStatusCodeValue());
        assertEquals("model_not_found", TestSupport.json(missing.getBody()).get("error").get("code").asText());
    }

    @Test
    void countTokensIsEstimatedWithoutTouchingTheUpstream() {
        ResponseEntity<String> response = post("/v1/messages/count_tokens",
                "{\"model\":\"s15\",\"messages\":[{\"role\":\"user\",\"content\":\"hello world\"}]}", "x-api-key", CLIENT_KEY);
        assertEquals(200, response.getStatusCodeValue());
        assertEquals(3, TestSupport.json(response.getBody()).get("input_tokens").asInt());
        assertEquals(400, post("/v1/messages/count_tokens", "{\"messages\":[]}", "x-api-key", CLIENT_KEY).getStatusCodeValue());
        assertEquals(0, UPSTREAM_A.requests().size());
    }

    @Test
    void malformedRequestsAreRejectedBeforeRouting() {
        ResponseEntity<String> missingModel = anthropic("/v1/messages", "{\"max_tokens\":10,\"messages\":[]}");
        assertEquals(400, missingModel.getStatusCodeValue());
        assertEquals("invalid_request_error", TestSupport.json(missingModel.getBody()).get("error").get("type").asText());

        assertEquals(400, post("/v1/chat/completions", "not json", "Authorization", "Bearer " + CLIENT_KEY).getStatusCodeValue());

        ResponseEntity<String> unknownOpenAi = openAi("nope", "{\"model\":\"nope\",\"messages\":[]}");
        assertEquals(404, unknownOpenAi.getStatusCodeValue());
        assertEquals("model_not_found", TestSupport.json(unknownOpenAi.getBody()).get("error").get("code").asText());
        ResponseEntity<String> unknownAnthropic = anthropic("/v1/messages", "{\"model\":\"nope\",\"max_tokens\":5,\"messages\":[]}");
        assertEquals(404, unknownAnthropic.getStatusCodeValue());
        assertEquals("not_found_error", TestSupport.json(unknownAnthropic.getBody()).get("error").get("type").asText());

        assertEquals(405, get("/v1/chat/completions", "Authorization", "Bearer " + CLIENT_KEY).getStatusCodeValue());
        assertEquals(0, UPSTREAM_A.requests().size() + UPSTREAM_B.requests().size());
    }

    @Test
    void prometheusMetricsAreExposed() {
        UPSTREAM_A.replyWith(request -> MockUpstream.Reply.error(500, "boom"));
        assertEquals(200, openAi("p11", "{\"model\":\"p11\",\"messages\":[{\"role\":\"user\",\"content\":\"hi p11\"}]}").getStatusCodeValue());
        openAi("unknown", "{\"model\":\"unknown\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        ResponseEntity<String> metrics = get("/actuator/prometheus");
        assertEquals(200, metrics.getStatusCodeValue(), metrics.getHeaders() + " " + metrics.getBody());
        String body = metrics.getBody();
        assertNotNull(metricLine(body, "llm_proxy_requests_total", "api=\"openai\"", "model=\"p11\"", "outcome=\"success\"",
                "provider=\"b\"", "status=\"200\""), body);
        assertNotNull(metricLine(body, "llm_proxy_requests_total", "model=\"unknown\"", "outcome=\"error\"", "status=\"404\""), body);
        assertNotNull(metricLine(body, "llm_proxy_upstream_attempts_total", "provider=\"a\"", "outcome=\"retryable_failure\"",
                "reason=\"http_error\"", "status=\"500\""), body);
        assertNotNull(metricLine(body, "llm_proxy_upstream_attempts_total", "provider=\"b\"", "outcome=\"success\""), body);
        assertNotNull(metricLine(body, "llm_proxy_tokens_total", "model=\"p11\"", "provider=\"b\"", "type=\"input\""), body);
        assertNotNull(metricLine(body, "llm_proxy_upstream_available", "provider=\"a\""), body);
        assertNotNull(metricLine(body, "llm_proxy_upstream_in_flight", "provider=\"b\""), body);
        assertFalse(body.contains("sk-test"), "指标里不能出现客户端 Key");
        assertFalse(body.contains("up-a"));
    }

    // ---------------------------------------------------------------- 辅助方法

    private ResponseEntity<String> post(String path, String body, String... headerPairs) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        for (int i = 0; i < headerPairs.length; i += 2) {
            headers.set(headerPairs[i], headerPairs[i + 1]);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> get(String path, String... headerPairs) {
        HttpHeaders headers = new HttpHeaders();
        for (int i = 0; i < headerPairs.length; i += 2) {
            headers.set(headerPairs[i], headerPairs[i + 1]);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private String[] bearer() {
        return new String[]{"Authorization", "Bearer " + CLIENT_KEY};
    }

    private ResponseEntity<String> openAi(String model, String body) {
        return post("/v1/chat/completions", body, bearer());
    }

    /**
     * Anthropic SDK 的调用方式：x-api-key + anthropic-version
     */
    private ResponseEntity<String> anthropic(String path, String body) {
        return post(path, body, "x-api-key", CLIENT_KEY, "anthropic-version", "2023-06-01");
    }

    private static String providerOf(ResponseEntity<String> response) {
        return response.getHeaders().getFirst("X-LLM-Proxy-Provider");
    }

    /**
     * 取提供某个模型的指定上游（可直接操作它的熔断状态）
     */
    private ProviderTarget provider(String model, String name) {
        for (ModelTarget target : routerRegistry.current().getRoutingTable().candidates(model)) {
            if (target.getProvider().getName().equals(name)) {
                return target.getProvider();
            }
        }
        throw new AssertionError("模型 " + model + " 没有配置在上游 " + name + " 上");
    }

    /**
     * 把 SSE 响应体拆成帧，取每帧的 event 名；没有 event 行的（OpenAI 规范）记为 data
     */
    private static List<String> sseEvents(String body) {
        List<String> events = new ArrayList<>();
        for (String frame : body.split("\n\n")) {
            if (frame.trim().isEmpty()) {
                continue;
            }
            events.add(frame.startsWith("event: ") ? frame.substring("event: ".length(), frame.indexOf('\n')) : "data");
        }
        return events;
    }

    private static String frame(String body, String event) {
        for (String frame : body.split("\n\n")) {
            if (frame.startsWith("event: " + event + "\n")) {
                return frame;
            }
        }
        throw new AssertionError("响应里没有事件 " + event + ": " + body);
    }

    private static JsonNode sseData(String frame) {
        for (String line : frame.split("\n")) {
            if (line.startsWith("data: ")) {
                return TestSupport.json(line.substring("data: ".length()));
            }
        }
        throw new AssertionError("帧里没有 data: " + frame);
    }

    /**
     * 在 Prometheus 文本里找一行以指定指标名开头的样本，且包含全部给定片段
     */
    private static String metricLine(String metrics, String name, String... fragments) {
        String[] lines = metrics.split("\n");
        String[] found = new String[1];
        for (String line : lines) {
            boolean matches = line.startsWith(name + "{") || line.startsWith(name + " ");
            for (String fragment : fragments) {
                matches &= line.contains(fragment);
            }
            if (matches) {
                found[0] = line;
                break;
            }
        }
        return found[0];
    }

    private static void assertNotNull(String line, String context) {
        assertTrue(line != null, "没有找到期望的指标样本\n" + context);
    }
}
