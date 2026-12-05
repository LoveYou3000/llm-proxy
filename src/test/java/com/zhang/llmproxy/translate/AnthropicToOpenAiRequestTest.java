package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.TestSupport;
import com.zhang.llmproxy.router.ProviderTarget;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnthropicToOpenAiRequestTest {

    /**
     * 一个标准的 Anthropic function 工具定义（JSON 对象）
     */
    private static final String WEATHER_TOOL = "{\"name\":\"get_weather\",\"description\":\"Get weather\","
            + "\"input_schema\":{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\",\"pattern\":\"^[a-z]+$\"}}}}";

    private static ObjectNode request(String json) {
        return (ObjectNode) TestSupport.json(json);
    }

    private static ObjectNode translate(JsonNode node) {
        return AnthropicToOpenAiRequest.translate(node, TestSupport.target("p"), "upstream-model", false);
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        for (JsonNode item : array) {
            values.add(item.asText());
        }
        return values;
    }

    @Test
    void systemBlocksAreMergedIntoOneSystemMessage() {
        ObjectNode out = translate(request("{\"model\":\"claude\",\"max_tokens\":100,"
                + "\"system\":[{\"type\":\"text\",\"text\":\"You are terse.\"},{\"type\":\"text\",\"text\":\"Use Chinese.\",\"cache_control\":{\"type\":\"ephemeral\"}}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertEquals("upstream-model", out.get("model").asText(), "model 换成上游模型名");
        assertEquals(100, out.get("max_tokens").asInt());
        assertFalse(out.get("stream").asBoolean());
        JsonNode messages = out.get("messages");
        assertEquals(2, messages.size());
        assertEquals("system", messages.get(0).get("role").asText());
        assertEquals("You are terse.\n\nUse Chinese.", messages.get(0).get("content").asText());
        assertEquals("hi", messages.get(1).get("content").asText());
        assertFalse(out.has("stream_options"));
        assertFalse(out.has("tools"));
    }

    @Test
    void samplingParametersAreCopiedAndStopSequencesCapped() {
        ObjectNode out = translate(request("{\"max_tokens\":50,\"temperature\":0.2,\"top_p\":0.9,\"top_k\":40,"
                + "\"stop_sequences\":[\"END\",\"\",\"###\",\"---\",\"***\",\"+++\"],"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertEquals(0.2, out.get("temperature").asDouble(), 1e-9);
        assertEquals(0.9, out.get("top_p").asDouble(), 1e-9);
        assertFalse(out.has("top_k"), "OpenAI 没有对应字段，丢弃");
        assertEquals(java.util.Arrays.asList("END", "###", "---", "***"), strings(out.get("stop")));
    }

    @Test
    void imagesAndDocumentsAreMapped() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"see\"},"
                + "{\"type\":\"image\",\"source\":{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":\"AAA=\"}},"
                + "{\"type\":\"image\",\"source\":{\"type\":\"url\",\"url\":\"https://x.test/a.png\"}},"
                + "{\"type\":\"document\",\"source\":{\"type\":\"base64\",\"media_type\":\"application/pdf\",\"data\":\"BBB=\"},\"title\":\"report\"}"
                + "]}]}"));
        JsonNode content = out.get("messages").get(0).get("content");
        assertEquals(4, content.size());
        assertEquals("text", content.get(0).get("type").asText());
        assertEquals("data:image/png;base64,AAA=", content.get(1).get("image_url").get("url").asText());
        assertEquals("https://x.test/a.png", content.get(2).get("image_url").get("url").asText());
        assertEquals("file", content.get(3).get("type").asText());
        assertEquals("report.pdf", content.get(3).get("file").get("filename").asText());
        assertEquals("data:application/pdf;base64,BBB=", content.get(3).get("file").get("file_data").asText());
    }

    @Test
    void textDocumentBecomesPlainText() {
        List<JsonNode> parts = AnthropicToOpenAiRequest.documentParts(request(
                "{\"type\":\"document\",\"source\":{\"type\":\"text\",\"media_type\":\"text/plain\"},\"title\":\"notes\",\"content\":\"hello\"}"));
        assertEquals(1, parts.size());
        assertEquals("hello", parts.get(0).get("text").asText());
    }

    @Test
    void textOnlyBlocksCollapseIntoAString() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"first\"},{\"type\":\"text\",\"text\":\"second\"}]}]}"));
        assertEquals("first\n\nsecond", out.get("messages").get(0).get("content").asText());
    }

    @Test
    void toolUseAndToolResultBecomeToolCallsAndToolMessages() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"system\":\"s\",\"messages\":["
                + "{\"role\":\"user\",\"content\":\"weather?\"},"
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"let me check\"},{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"get_weather\",\"input\":{\"city\":\"Beijing\"}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"toolu_1\",\"content\":\"sunny\"},{\"type\":\"text\",\"text\":\"thanks\"}]}"
                + "]}"));
        JsonNode messages = out.get("messages");
        assertEquals(5, messages.size());
        assertEquals("s", messages.get(0).get("content").asText());
        JsonNode assistant = messages.get(2);
        assertEquals("assistant", assistant.get("role").asText());
        assertEquals("let me check", assistant.get("content").asText());
        assertFalse(assistant.has("reasoning_content"));
        JsonNode toolCall = assistant.get("tool_calls").get(0);
        assertEquals("toolu_1", toolCall.get("id").asText());
        assertEquals("function", toolCall.get("type").asText());
        assertEquals("get_weather", toolCall.get("function").get("name").asText());
        assertEquals("{\"city\":\"Beijing\"}", toolCall.get("function").get("arguments").asText());
        JsonNode toolMessage = messages.get(3);
        assertEquals("tool", toolMessage.get("role").asText());
        assertEquals("toolu_1", toolMessage.get("tool_call_id").asText());
        assertEquals("sunny", toolMessage.get("content").asText());
        assertEquals("thanks", messages.get(4).get("content").asText());
    }

    @Test
    void parallelToolUsesKeepTheirOrder() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":["
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"a\",\"name\":\"one\",\"input\":{}},{\"type\":\"tool_use\",\"id\":\"b\",\"name\":\"two\",\"input\":{}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"a\",\"content\":\"A\"},{\"type\":\"tool_result\",\"tool_use_id\":\"b\",\"content\":\"B\"}]}"
                + "]}"));
        JsonNode messages = out.get("messages");
        assertEquals(3, messages.size());
        assertEquals("", messages.get(0).get("content").asText(), "只有工具调用时 content 为空串");
        assertEquals(2, messages.get(0).get("tool_calls").size());
        assertEquals("a", messages.get(1).get("tool_call_id").asText());
        assertEquals("b", messages.get(2).get("tool_call_id").asText());
    }

    @Test
    void toolResultContentBlocksAreJoined() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":["
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"a\",\"name\":\"read\",\"input\":{}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"a\",\"content\":[{\"type\":\"text\",\"text\":\"line 1\"},{\"type\":\"text\",\"text\":\"line 2\"}]}]}"
                + "]}"));
        assertEquals("line 1\n\nline 2", out.get("messages").get(1).get("content").asText());
    }

    @Test
    void missingToolResultGetsAPlaceholderSoTheHistoryStaysValid() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":["
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"a\",\"name\":\"one\",\"input\":{}}]},"
                + "{\"role\":\"user\",\"content\":\"never mind\"}"
                + "]}"));
        JsonNode messages = out.get("messages");
        assertEquals(3, messages.size());
        assertEquals("tool", messages.get(1).get("role").asText());
        assertEquals("[Tool result not provided]", messages.get(1).get("content").asText());
        assertEquals("never mind", messages.get(2).get("content").asText());
    }

    @Test
    void orphanToolResultIsDowngradedToUserText() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":["
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"ghost\",\"content\":\"orphan\"}]}"
                + "]}"));
        JsonNode message = out.get("messages").get(0);
        assertEquals("user", message.get("role").asText());
        assertEquals("[Tool result for ghost]: orphan", message.get("content").asText());
    }

    @Test
    void imagesInsideToolResultsAreRelayedInAUserMessage() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":["
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"shot\",\"name\":\"screenshot\",\"input\":{}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"shot\",\"content\":[{\"type\":\"image\",\"source\":{\"type\":\"base64\",\"media_type\":\"image/jpeg\",\"data\":\"XYZ=\"}}]}]}"
                + "]}"));
        JsonNode messages = out.get("messages");
        assertEquals(3, messages.size());
        assertEquals("[The tool returned media content; the images or documents follow in the next user message.]",
                messages.get(1).get("content").asText());
        JsonNode relay = messages.get(2);
        assertEquals("user", relay.get("role").asText());
        assertEquals("Media returned by the preceding tool call(s):", relay.get("content").get(0).get("text").asText());
        assertEquals("data:image/jpeg;base64,XYZ=", relay.get("content").get(1).get("image_url").get("url").asText());
    }

    @Test
    void toolResultMediaIsMergedIntoTheSameUserTurnWhenItAlsoHasText() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":["
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"shot\",\"name\":\"screenshot\",\"input\":{}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"shot\",\"content\":[{\"type\":\"image\",\"source\":{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":\"XYZ=\"}}]},{\"type\":\"text\",\"text\":\"what is this?\"}]}"
                + "]}"));
        JsonNode messages = out.get("messages");
        assertEquals(3, messages.size());
        JsonNode userContent = messages.get(2).get("content");
        assertEquals(3, userContent.size());
        assertEquals("what is this?", userContent.get(2).get("text").asText());
    }

    @Test
    void toolsBecomeFunctionsAndServerToolsAreSkipped() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"tools\":[" + WEATHER_TOOL + ",{\"type\":\"web_search_20250305\",\"name\":\"web_search\",\"max_uses\":3},"
                + "{\"name\":\"bare\",\"input_schema\":{}}]}"));
        JsonNode tools = out.get("tools");
        assertEquals(2, tools.size());
        assertEquals("function", tools.get(0).get("type").asText());
        assertEquals("get_weather", tools.get(0).get("function").get("name").asText());
        assertEquals("Get weather", tools.get(0).get("function").get("description").asText());
        JsonNode parameters = tools.get(0).get("function").get("parameters");
        assertEquals("object", parameters.get("type").asText());
        assertEquals("^[a-z]+$", parameters.get("properties").get("city").get("pattern").asText());
        assertEquals(0, tools.get(1).get("function").get("parameters").get("properties").size(), "缺 properties 的补上空对象");
        assertFalse(out.has("tool_choice"));
    }

    @Test
    void toolChoiceMapping() {
        assertEquals("auto", toolChoice("{\"type\":\"auto\"}").asText());
        assertEquals("required", toolChoice("{\"type\":\"any\"}").asText());
        assertEquals("none", toolChoice("{\"type\":\"none\"}").asText());
        assertEquals("none", toolChoice("{\"type\":\"something-new\"}").asText(), "无法识别的取值不能放开工具调用");
        assertEquals("none", toolChoice("{\"type\":\"tool\",\"name\":\"\"}").asText());
        JsonNode named = toolChoice("{\"type\":\"tool\",\"name\":\"get_weather\"}");
        assertEquals("function", named.get("type").asText());
        assertEquals("get_weather", named.get("function").get("name").asText());
    }

    @Test
    void allowedToolsKeepsOnlyTheAllowedOnes() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"tool_choice\":{\"type\":\"allowed_tools\",\"mode\":\"any\",\"tools\":[{\"type\":\"function\",\"name\":\"get_weather\"},{\"type\":\"tool_reference\",\"tool_name\":\"missing\"}]},"
                + "\"tools\":[" + WEATHER_TOOL + ",{\"name\":\"other\",\"input_schema\":{}}]}"));
        assertEquals(1, out.get("tools").size());
        assertEquals("get_weather", out.get("tools").get(0).get("function").get("name").asText());
        assertEquals("required", out.get("tool_choice").asText());
    }

    @Test
    void disablingParallelToolUseIsForwarded() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"tool_choice\":{\"type\":\"auto\",\"disable_parallel_tool_use\":true}}"));
        assertTrue(out.get("parallel_tool_calls").isBoolean());
        assertFalse(out.get("parallel_tool_calls").asBoolean());
    }

    @Test
    void thinkingBudgetMapsToReasoningEffort() {
        assertEquals("low", reasoningEffort("{\"type\":\"enabled\",\"budget_tokens\":1000}"));
        assertEquals("medium", reasoningEffort("{\"type\":\"enabled\",\"budget_tokens\":8000}"));
        assertEquals("high", reasoningEffort("{\"type\":\"enabled\",\"budget_tokens\":32000}"), "xhigh 夹取到 high");
        assertEquals("high", reasoningEffort("{\"type\":\"enabled\",\"budget_tokens\":100000}"), "max 夹取到 high");
        assertEquals("low", reasoningEffort("{\"type\":\"enabled\",\"budget_tokens\":600}"), "minimal 夹取到 low");
        assertEquals("high", reasoningEffort("{\"type\":\"adaptive\"}"), "自适应思考默认按高档处理");
        assertEquals("medium", reasoningEffort("{\"type\":\"adaptive\",\"display\":\"visible\"}", "{\"effort\":\"medium\"}"));
        assertNull(reasoningEffort("{\"type\":\"disabled\"}"), "关闭思考时不传 reasoning_effort");
        assertNull(reasoningEffort(null));
        assertEquals("high", reasoningEffort(null, "{\"effort\":\"high\"}"), "只有 output_config.effort 时原样使用");
    }

    @Test
    void reasoningEffortIsClampedToWhatTheProviderSupports() {
        ProviderTarget provider = TestSupport.customTarget().supportedReasoningEfforts("low", "high", "xhigh").build("p");
        assertEquals("xhigh", translateWith(provider, 32000).get("reasoning_effort").asText());
        assertEquals("low", translateWith(provider, 8000).get("reasoning_effort").asText(), "不支持 medium 时夹取到距离相同两档中较低的一档");
        assertEquals("xhigh", translateWith(provider, 100000).get("reasoning_effort").asText(), "max 夹取到最接近的 xhigh");
    }

    @Test
    void thinkingBlocksAreDroppedUnlessTheProviderWantsThemReplayed() {
        String history = "{\"max_tokens\":10,\"messages\":[{\"role\":\"assistant\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"let me think\",\"signature\":\"sig\"},{\"type\":\"redacted_thinking\",\"data\":\"opaque\"},{\"type\":\"text\",\"text\":\"answer\"}]}]}";
        assertFalse(translate(request(history)).get("messages").get(0).has("reasoning_content"), "默认不回传 thinking");

        ProviderTarget replay = TestSupport.customTarget().replayThinking().build("p");
        JsonNode message = AnthropicToOpenAiRequest.translate(request(history), replay, "m", false).get("messages").get(0);
        assertEquals("let me think", message.get("reasoning_content").asText());
        assertEquals("answer", message.get("content").asText());
    }

    @Test
    void assistantMessageWithOnlyThinkingIsSkippedWhenNotReplayed() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":["
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"...\"}]},"
                + "{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertEquals(1, out.get("messages").size());
        assertEquals("user", out.get("messages").get(0).get("role").asText());
    }

    @Test
    void streamFlagAndOptionalUsageRequest() {
        JsonNode request = request("{\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        ProviderTarget plain = TestSupport.target("p");
        assertTrue(AnthropicToOpenAiRequest.translate(request, plain, "m", true).get("stream").asBoolean());
        assertFalse(AnthropicToOpenAiRequest.translate(request, plain, "m", false).get("stream").asBoolean());
        assertNull(AnthropicToOpenAiRequest.translate(request, plain, "m", true).get("stream_options"));

        ProviderTarget withUsage = TestSupport.customTarget().streamOptionsIncludeUsage().build("p");
        assertTrue(AnthropicToOpenAiRequest.translate(request, withUsage, "m", true).get("stream_options").get("include_usage").asBoolean());
        assertNull(AnthropicToOpenAiRequest.translate(request, withUsage, "m", false).get("stream_options"), "非流式不需要");
    }

    @Test
    void maxTokensFieldNameIsConfigurable() {
        ProviderTarget openAiReasoning = TestSupport.customTarget().maxTokensField("max_completion_tokens").build("p");
        JsonNode out = AnthropicToOpenAiRequest.translate(request("{\"max_tokens\":4096,\"messages\":[]}"), openAiReasoning, "m", false);
        assertEquals(4096, out.get("max_completion_tokens").asInt());
        assertFalse(out.has("max_tokens"));
    }

    @Test
    void toolUseInputAsStringIsAcceptedAndOtherShapesBecomeEmpty() {
        assertEquals("{\"a\":1}", AnthropicToOpenAiRequest.argumentsOf(TestSupport.json("\"{\\\"a\\\":1}\"")));
        assertEquals("{}", AnthropicToOpenAiRequest.argumentsOf(TestSupport.json("[1,2]")));
        assertEquals("{}", AnthropicToOpenAiRequest.argumentsOf(TestSupport.json("\"not json\"")));
        assertEquals("{}", AnthropicToOpenAiRequest.argumentsOf(null));
    }

    @Test
    void unsupportedDocumentIsAnnouncedInsteadOfDropped() {
        List<JsonNode> parts = AnthropicToOpenAiRequest.documentParts(request(
                "{\"type\":\"document\",\"source\":{\"type\":\"url\",\"url\":\"https://x.test/a.pdf\"}}"));
        assertEquals(1, parts.size());
        assertEquals("[Unsupported document content]", parts.get(0).get("text").asText());
    }

    @Test
    void missingToolUseIdsGetAStablePlaceholder() {
        ObjectNode out = translate(request("{\"max_tokens\":10,\"messages\":["
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"name\":\"one\",\"input\":{}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"content\":\"ok\"}]}]}"));
        assertEquals("toolu_missing", out.get("messages").get(0).get("tool_calls").get(0).get("id").asText());
        assertEquals("toolu_missing", out.get("messages").get(1).get("tool_call_id").asText());
    }

    private JsonNode toolChoice(String toolChoice) {
        ObjectNode request = request("{\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"tools\":[" + WEATHER_TOOL + "]}");
        request.set("tool_choice", TestSupport.json(toolChoice));
        return translate(request).get("tool_choice");
    }

    private String reasoningEffort(String thinking) {
        return reasoningEffort(thinking, null);
    }

    private String reasoningEffort(String thinking, String outputConfig) {
        ObjectNode request = request("{\"max_tokens\":10,\"messages\":[]}");
        if (thinking != null) {
            request.set("thinking", TestSupport.json(thinking));
        }
        if (outputConfig != null) {
            request.set("output_config", TestSupport.json(outputConfig));
        }
        JsonNode effort = translate(request).get("reasoning_effort");
        return effort == null ? null : effort.asText();
    }

    private JsonNode translateWith(ProviderTarget provider, int budgetTokens) {
        ObjectNode request = request("{\"max_tokens\":10,\"messages\":[]}");
        request.putObject("thinking").put("type", "enabled").put("budget_tokens", budgetTokens);
        return AnthropicToOpenAiRequest.translate(request, provider, "m", false);
    }
}
