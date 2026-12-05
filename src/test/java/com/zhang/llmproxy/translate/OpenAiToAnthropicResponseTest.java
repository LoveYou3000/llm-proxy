package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.TestSupport;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiToAnthropicResponseTest {

    private static final String HEAD = "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"model\":\"upstream-model\",\"choices\":[{"
            + "\"index\":0,\"message\":";

    private static ObjectNode complete(String message, String finishReason, String usage) {
        return (ObjectNode) TestSupport.json(HEAD + message + ",\"finish_reason\":\"" + finishReason + "\"}]"
                + (usage == null ? "" : ",\"usage\":" + usage) + "}");
    }

    private static ObjectNode convert(ObjectNode complete, boolean rewriteModel) {
        return OpenAiToAnthropicResponse.toMessage(complete, "claude-alias", rewriteModel);
    }

    @Test
    void textMessageWithUsage() {
        ObjectNode message = convert(complete("{\"role\":\"assistant\",\"content\":\"Hello\"}", "stop",
                "{\"prompt_tokens\":100,\"completion_tokens\":20,\"total_tokens\":120,\"prompt_tokens_details\":{\"cached_tokens\":30}}"), false);
        assertEquals("chatcmpl-1", message.get("id").asText());
        assertEquals("message", message.get("type").asText());
        assertEquals("assistant", message.get("role").asText());
        assertEquals("upstream-model", message.get("model").asText());
        assertEquals(1, message.get("content").size());
        assertEquals("text", message.get("content").get(0).get("type").asText());
        assertEquals("Hello", message.get("content").get(0).get("text").asText());
        assertEquals("end_turn", message.get("stop_reason").asText());
        assertTrue(message.get("stop_sequence").isNull());
        assertEquals(70, message.get("usage").get("input_tokens").asInt(), "input_tokens 不含命中缓存的部分");
        assertEquals(20, message.get("usage").get("output_tokens").asInt());
        assertEquals(30, message.get("usage").get("cache_read_input_tokens").asInt());
        assertEquals(0, message.get("usage").get("cache_creation_input_tokens").asInt());
    }

    @Test
    void modelIsRewrittenOnlyWhenAsked() {
        ObjectNode complete = complete("{\"role\":\"assistant\",\"content\":\"x\"}", "stop", null);
        assertEquals("upstream-model", convert(complete, false).get("model").asText());
        assertEquals("claude-alias", convert(complete, true).get("model").asText());
        complete.remove("model");
        assertEquals("claude-alias", convert(complete, false).get("model").asText(), "上游没有返回 model 时退回请求的模型名");
    }

    @Test
    void reasoningContentBecomesAThinkingBlock() {
        ObjectNode message = convert(complete(
                "{\"role\":\"assistant\",\"content\":\"answer\",\"reasoning_content\":\"let me think\"}", "stop", null), false);
        assertEquals(2, message.get("content").size());
        assertEquals("thinking", message.get("content").get(0).get("type").asText());
        assertEquals("let me think", message.get("content").get(0).get("thinking").asText());
        assertEquals("answer", message.get("content").get(1).get("text").asText());
    }

    @Test
    void openRouterReasoningDetailsBecomeThinkingBlocks() {
        ObjectNode message = convert(complete("{\"role\":\"assistant\",\"content\":\"answer\",\"reasoning_details\":"
                + "[{\"type\":\"reasoning.text\",\"text\":\"part 1\",\"format\":\"unknown\"},{\"type\":\"reasoning.text\",\"text\":\"part 2\"}]}", "stop", null), false);
        assertEquals(3, message.get("content").size());
        assertEquals("part 2", message.get("content").get(1).get("thinking").asText());
        assertEquals("answer", message.get("content").get(2).get("text").asText());
    }

    @Test
    void toolCallsBecomeToolUseBlocks() {
        ObjectNode message = convert(complete("{\"role\":\"assistant\",\"content\":null,\"tool_calls\":["
                + "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\\\"Beijing\\\"}\"}},"
                + "{\"id\":\"call_2\",\"type\":\"function\",\"function\":{\"name\":\"get_time\",\"arguments\":\"\"}}]}", "stop", null), false);
        assertEquals(2, message.get("content").size());
        assertEquals("tool_use", message.get("content").get(0).get("type").asText());
        assertEquals("call_1", message.get("content").get(0).get("id").asText());
        assertEquals("get_weather", message.get("content").get(0).get("name").asText());
        assertEquals("Beijing", message.get("content").get(0).get("input").get("city").asText());
        assertEquals(0, message.get("content").get(1).get("input").size(), "没有参数时 input 是空对象");
        assertEquals("tool_use", message.get("stop_reason").asText());
    }

    @Test
    void stopReasonMapping() {
        assertEquals("max_tokens", convert(complete("{\"role\":\"assistant\",\"content\":\"cut\"}", "length", null), false).get("stop_reason").asText());
        assertEquals("refusal", convert(complete("{\"role\":\"assistant\",\"content\":\"\"}", "content_filter", null), false).get("stop_reason").asText());
        assertEquals("end_turn", convert(complete("{\"role\":\"assistant\",\"content\":\"x\"}", "stop", null), false).get("stop_reason").asText());
        assertEquals("end_turn", convert(complete("{\"role\":\"assistant\",\"content\":\"x\"}", "something_new", null), false).get("stop_reason").asText());
        assertEquals("tool_use", convert(complete("{\"role\":\"assistant\",\"content\":\"x\"}", "function_call", null), false).get("stop_reason").asText());
    }

    @Test
    void truncatedToolArgumentsAreEmptiedAndReportedAsMaxTokens() {
        ObjectNode message = convert(complete("{\"role\":\"assistant\",\"content\":null,\"tool_calls\":["
                + "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"write_file\",\"arguments\":\"{\\\"path\\\":\\\"a.txt\\\",\\\"content\\\":\\\"abc\"}}]}",
                "stop", null), false);
        assertEquals("max_tokens", message.get("stop_reason").asText(), "参数不完整，不能让客户端拿半截参数去执行工具");
        assertEquals(0, message.get("content").get(0).get("input").size());
    }

    @Test
    void emptyAnswerStillContainsATextBlock() {
        ObjectNode message = convert(complete("{\"role\":\"assistant\",\"content\":\"\"}", "stop", null), false);
        assertEquals(1, message.get("content").size());
        assertEquals("text", message.get("content").get(0).get("type").asText());
        assertEquals(0, message.get("usage").get("input_tokens").asInt(), "没有 usage 时按 0 上报");
    }

    @Test
    void missingIdsAreGeneratedAndChoiceAbsenceIsTolerated() {
        ObjectNode complete = complete("{\"role\":\"assistant\",\"content\":\"x\",\"tool_calls\":["
                + "{\"type\":\"function\",\"function\":{\"name\":\"no_id\",\"arguments\":\"{}\"}}]}", "stop", null);
        complete.remove("id");
        ObjectNode message = convert(complete, false);
        assertTrue(message.get("id").asText().startsWith("msg_"));
        assertTrue(message.get("content").get(1).get("id").asText().startsWith("toolu_"));
        assertFalse(convert((ObjectNode) TestSupport.json("{\"choices\":[]}"), false).get("content").isMissingNode());
    }

    @Test
    void contentPartArraysAreMerged() {
        ObjectNode message = convert(complete("{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"a\"},{\"type\":\"text\",\"text\":\"b\"},"
                + "{\"type\":\"thinking\",\"thinking\":\"t\"},{\"type\":\"text\",\"text\":\"c\"}]}", "stop", null), false);
        assertEquals(3, message.get("content").size());
        assertEquals("ab", message.get("content").get(0).get("text").asText(), "相邻的文本块合并");
        assertEquals("t", message.get("content").get(1).get("thinking").asText());
        assertEquals("c", message.get("content").get(2).get("text").asText());
    }

    @Test
    void toolArgumentsWrappedInCodeFencesAreUnwrapped() {
        ObjectNode message = convert(complete("{\"role\":\"assistant\",\"content\":null,\"tool_calls\":["
                + "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"f\",\"arguments\":\"```json\\n{\\\"a\\\":1}\\n```\"}}]}",
                "stop", null), false);
        assertEquals(1, message.get("content").get(0).get("input").get("a").asInt());
        assertEquals("tool_use", message.get("stop_reason").asText());
    }
}
