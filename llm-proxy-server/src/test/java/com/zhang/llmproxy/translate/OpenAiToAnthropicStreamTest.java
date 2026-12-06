package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.TestSupport;
import com.zhang.llmproxy.util.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.zhang.llmproxy.translate.SseTestSupport.chunk;
import static com.zhang.llmproxy.translate.SseTestSupport.data;
import static com.zhang.llmproxy.translate.SseTestSupport.event;
import static com.zhang.llmproxy.translate.SseTestSupport.events;
import static com.zhang.llmproxy.translate.SseTestSupport.finish;
import static com.zhang.llmproxy.translate.SseTestSupport.usage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiToAnthropicStreamTest {

    private static final String WEATHER = "{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
            + "\"function\":{\"name\":\"get_weather\",\"arguments\":\"\"}}";

    private static List<String> run(OpenAiToAnthropicStream converter, JsonNode... chunks) {
        List<String> frames = new ArrayList<>();
        for (JsonNode chunk : chunks) {
            frames.addAll(converter.onChunk(chunk));
        }
        frames.addAll(converter.finish());
        return frames;
    }

    private static OpenAiToAnthropicStream converter() {
        return new OpenAiToAnthropicStream("claude-alias", false);
    }

    @Test
    void textStreamBecomesAnthropicEvents() {
        List<String> frames = run(converter(), chunk("{\"role\":\"assistant\",\"content\":\"\"}"), chunk("{\"content\":\"Hel\"}"),
                chunk("{\"content\":\"lo\"}"), finish("stop"), usage("{\"prompt_tokens\":12,\"completion_tokens\":3}"));

        assertEquals(java.util.Arrays.asList("message_start", "ping", "content_block_start", "content_block_delta",
                "content_block_delta", "content_block_stop", "message_delta", "message_stop"), SseTestSupport.events(frames));
        JsonNode message = data(frames.get(0)).get("message");
        assertEquals("chatcmpl-1", message.get("id").asText());
        assertEquals("upstream-model", message.get("model").asText(), "未开启改写时保留上游返回的模型名");
        assertTrue(message.get("stop_reason").isNull());
        JsonNode blockStart = data(frames.get(2));
        assertEquals(0, blockStart.get("index").asInt());
        assertEquals("text", blockStart.get("content_block").get("type").asText());
        assertEquals("text_delta", data(frames.get(3)).get("delta").get("type").asText());
        assertEquals("Hel", data(frames.get(3)).get("delta").get("text").asText());
        assertEquals("lo", data(frames.get(4)).get("delta").get("text").asText());
        JsonNode messageDelta = data(frames.get(6));
        assertEquals("end_turn", messageDelta.get("delta").get("stop_reason").asText());
        assertEquals(12, messageDelta.get("usage").get("input_tokens").asInt());
        assertEquals(3, messageDelta.get("usage").get("output_tokens").asInt());
    }

    @Test
    void frameFormatCarriesBothEventNameAndData() {
        List<String> frames = new OpenAiToAnthropicStream("m", true).finish();
        assertEquals("event: message_start\ndata: " + JsonUtils.write(data(frames.get(0))) + "\n\n", frames.get(0));
        assertEquals(java.util.Arrays.asList("message_start", "ping", "message_delta", "message_stop"), events(frames));
        assertEquals("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n", frames.get(3));
    }

    @Test
    void reasoningIsStreamedAsAThinkingBlockThatClosesBeforeText() {
        List<String> frames = run(converter(), chunk("{\"role\":\"assistant\",\"reasoning_content\":\"hmm\"}"),
                chunk("{\"reasoning_content\":\"...\"}"), chunk("{\"content\":\"hi\"}"), finish("stop"));

        assertEquals(java.util.Arrays.asList("message_start", "ping", "content_block_start", "content_block_delta",
                "content_block_delta", "content_block_stop", "content_block_start", "content_block_delta",
                "content_block_stop", "message_delta", "message_stop"), SseTestSupport.events(frames));
        assertEquals("thinking", data(frames.get(2)).get("content_block").get("type").asText());
        assertEquals(0, data(frames.get(2)).get("index").asInt());
        assertEquals("hmm", data(frames.get(3)).get("delta").get("thinking").asText());
        assertEquals("...", data(frames.get(4)).get("delta").get("thinking").asText());
        assertEquals("text", data(frames.get(6)).get("content_block").get("type").asText());
        assertEquals(1, data(frames.get(6)).get("index").asInt(), "Anthropic 要求内容块顺序出现，类型切换时开一个新块");
        assertEquals("hi", data(frames.get(7)).get("delta").get("text").asText());
    }

    @Test
    void everyTypeSwitchOpensANewBlockWithANewIndex() {
        List<String> frames = run(converter(), chunk("{\"content\":\"a\"}"), chunk("{\"reasoning_content\":\"b\"}"),
                chunk("{\"content\":\"c\"}"), finish("stop"));
        java.util.List<Integer> indexes = new java.util.ArrayList<>();
        for (String frame : frames) {
            if ("content_block_start".equals(SseTestSupport.event(frame))) {
                indexes.add(data(frame).get("index").asInt());
            }
        }
        assertEquals(java.util.Arrays.asList(0, 1, 2), indexes);
        // 任何时刻只有一个块是打开的：每个 start 之前，上一个块已经 stop
        int open = 0;
        for (String frame : frames) {
            String event = SseTestSupport.event(frame);
            if ("content_block_start".equals(event)) {
                assertEquals(0, open, "start 之前必须已经 stop");
                open++;
            } else if ("content_block_stop".equals(event)) {
                open--;
            }
        }
        assertEquals(0, open);
    }

    @Test
    void leadingWhitespaceOnlyReasoningDoesNotOpenABlock() {
        OpenAiToAnthropicStream converter = converter();
        assertTrue(converter.onChunk(chunk("{\"reasoning_content\":\"  \"}")).isEmpty());
        assertFalse(converter.onChunk(chunk("{\"reasoning_content\":\"real\"}")).isEmpty());
    }

    @Test
    void toolCallIsAnnouncedEarlyAndArgumentsAreSentOnceComplete() {
        List<String> frames = run(converter(), chunk("{\"tool_calls\":[" + WEATHER + "]}"),
                chunk("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"city\\\":\"}}]}"),
                chunk("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"Beijing\\\"}\"}}]}"), finish("tool_calls"));

        assertEquals(java.util.Arrays.asList("message_start", "ping", "content_block_start", "content_block_delta",
                "content_block_stop", "message_delta", "message_stop"), SseTestSupport.events(frames));
        JsonNode block = data(frames.get(2)).get("content_block");
        assertEquals("tool_use", block.get("type").asText());
        assertEquals("call_1", block.get("id").asText());
        assertEquals("get_weather", block.get("name").asText());
        assertEquals(0, block.get("input").size(), "参数在 start 时还是空的");
        JsonNode argumentsDelta = data(frames.get(3)).get("delta");
        assertEquals("input_json_delta", argumentsDelta.get("type").asText());
        assertEquals("{\"city\":\"Beijing\"}", argumentsDelta.get("partial_json").asText());
        assertEquals("tool_use", data(frames.get(5)).get("delta").get("stop_reason").asText());
    }

    @Test
    void secondToolCallFinalizesTheFirstOne() {
        String clock = "{\"index\":1,\"id\":\"call_2\",\"type\":\"function\",\"function\":{\"name\":\"get_time\",\"arguments\":\"{}\"}}";
        List<String> frames = run(converter(), chunk("{\"tool_calls\":[" + WEATHER + "]}"),
                chunk("{\"tool_calls\":[" + clock + "]}"), finish("tool_calls"));

        assertEquals(java.util.Arrays.asList("message_start", "ping", "content_block_start", "content_block_stop",
                "content_block_start", "content_block_delta", "content_block_stop", "message_delta", "message_stop"),
                SseTestSupport.events(frames));
        // 第一个工具没有参数：结束时不发 input_json_delta，input 保持 content_block_start 里的空对象
        assertEquals(0, data(frames.get(2)).get("index").asInt());
        JsonNode second = data(frames.get(4));
        assertEquals("get_time", second.get("content_block").get("name").asText());
        assertEquals(1, second.get("index").asInt());
        assertEquals("{}", data(frames.get(5)).get("delta").get("partial_json").asText());
    }

    @Test
    void textAfterAToolCallClosesTheToolBlockFirst() {
        List<String> frames = run(converter(), chunk("{\"tool_calls\":[" + WEATHER + "]}"), chunk("{\"content\":\"done\"}"), finish("stop"));
        assertEquals(java.util.Arrays.asList("message_start", "ping", "content_block_start", "content_block_stop",
                "content_block_start", "content_block_delta", "content_block_stop", "message_delta", "message_stop"),
                SseTestSupport.events(frames));
        assertEquals("tool_use", data(frames.get(7)).get("delta").get("stop_reason").asText());
    }

    @Test
    void truncatedToolArgumentsEndWithMaxTokens() {
        List<String> frames = run(converter(), chunk("{\"tool_calls\":[" + WEATHER + "]}"),
                chunk("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"city\\\":\\\"Bei\"}}]}"), finish("length"));
        JsonNode messageDelta = data(frames.get(frames.size() - 2));
        assertEquals("max_tokens", messageDelta.get("delta").get("stop_reason").asText(), "参数被截断，要让客户端知道输出不完整");
    }

    @Test
    void validToolArgumentsWithLengthFinishStayMaxTokens() {
        List<String> frames = run(converter(), chunk("{\"tool_calls\":[" + WEATHER + "]}"), finish("length"));
        assertEquals("max_tokens", data(frames.get(frames.size() - 2)).get("delta").get("stop_reason").asText());
    }

    @Test
    void toolArgumentsWrappedInCodeFencesAreUnwrapped() {
        List<String> frames = run(converter(), chunk("{\"tool_calls\":[" + WEATHER.replace("\"arguments\":\"\"", "\"arguments\":\"```json\\n\"") + "]}"),
                chunk("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"a\\\":1}\\n```\"}}]}"), finish("tool_calls"));
        JsonNode delta = data(frames.get(3)).get("delta");
        assertEquals("{\"a\":1}", delta.get("partial_json").asText());
    }

    @Test
    void toolCallWithoutANameStillProducesAUsableBlock() {
        List<String> frames = run(converter(), chunk("{\"tool_calls\":[{\"index\":0,\"id\":\"call_9\",\"type\":\"function\",\"function\":{\"arguments\":\"{\\\"x\\\":1}\"}}]}"),
                finish("tool_calls"));
        JsonNode block = data(frames.get(2)).get("content_block");
        assertEquals("tool_0", block.get("name").asText());
        assertEquals("call_9", block.get("id").asText());
        assertEquals("tool_use", data(frames.get(frames.size() - 2)).get("delta").get("stop_reason").asText());
    }

    @Test
    void usageWithCachedTokensIsSplitTheAnthropicWay() {
        List<String> frames = run(converter(), chunk("{\"content\":\"x\"}"), finish("stop"),
                usage("{\"prompt_tokens\":100,\"completion_tokens\":20,\"prompt_tokens_details\":{\"cached_tokens\":30},\"completion_tokens_details\":{\"reasoning_tokens\":5}}"));
        JsonNode usageNode = data(frames.get(frames.size() - 2)).get("usage");
        assertEquals(70, usageNode.get("input_tokens").asInt(), "Anthropic 的 input_tokens 不含命中缓存的部分");
        assertEquals(20, usageNode.get("output_tokens").asInt());
        assertEquals(30, usageNode.get("cache_read_input_tokens").asInt());
        assertEquals(0, usageNode.get("cache_creation_input_tokens").asInt());
    }

    @Test
    void missingUsageIsReportedAsZeros() {
        List<String> frames = run(converter(), chunk("{\"content\":\"x\"}"), finish("stop"));
        JsonNode usageNode = data(frames.get(frames.size() - 2)).get("usage");
        assertEquals(0, usageNode.get("input_tokens").asInt());
        assertEquals(0, usageNode.get("output_tokens").asInt());
    }

    @Test
    void errorEndsWithAnErrorEventAndNoMessageStop() {
        List<String> frames = new OpenAiToAnthropicStream("m", false).error("upstream timed out");
        assertEquals(1, frames.size());
        assertEquals("error", SseTestSupport.event(frames.get(0)));
        assertEquals("api_error", data(frames.get(0)).get("error").get("type").asText());
        assertEquals("upstream timed out", data(frames.get(0)).get("error").get("message").asText());
    }

    @Test
    void emptyStreamStillProducesAWellFormedMessage() {
        List<String> frames = run(converter(), chunk("{\"role\":\"assistant\",\"content\":\"\"}"), finish("stop"));
        assertEquals(java.util.Arrays.asList("message_start", "ping", "message_delta", "message_stop"), SseTestSupport.events(frames));
    }

    @Test
    void completeMessageCanBeExpandedIntoAStream() {
        ObjectNode complete = (ObjectNode) TestSupport.json("{\"id\":\"chatcmpl-9\",\"model\":\"upstream-model\",\"choices\":[{\"index\":0,\"message\":"
                + "{\"role\":\"assistant\",\"content\":\"Hello\",\"reasoning_content\":\"thinking\",\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\\\"Beijing\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}],"
                + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":6}}");
        OpenAiToAnthropicStream converter = new OpenAiToAnthropicStream("claude-alias", true);
        List<String> frames = converter.fromCompleteMessage(complete);
        assertEquals(java.util.Arrays.asList("message_start", "ping", "content_block_start", "content_block_delta", "content_block_stop",
                "content_block_start", "content_block_delta", "content_block_stop", "content_block_start", "content_block_delta",
                "content_block_stop", "message_delta", "message_stop"), SseTestSupport.events(frames));
        assertEquals("claude-alias", data(frames.get(0)).get("message").get("model").asText(), "开启改写时返回客户端请求的模型名");
        assertEquals("thinking", data(frames.get(2)).get("content_block").get("type").asText());
        assertEquals("text", data(frames.get(5)).get("content_block").get("type").asText());
        assertEquals("tool_use", data(frames.get(8)).get("content_block").get("type").asText());
        JsonNode messageDelta = data(frames.get(11));
        assertEquals("tool_use", messageDelta.get("delta").get("stop_reason").asText());
        assertEquals(6, messageDelta.get("usage").get("output_tokens").asInt());
    }

    @Test
    void contentPartsArrayWithThinkingIsHandled() {
        List<String> frames = run(converter(),
                chunk("{\"content\":[{\"type\":\"thinking\",\"thinking\":\"plan\"},{\"type\":\"text\",\"text\":\"answer\"}]}"), finish("stop"));
        assertEquals(java.util.Arrays.asList("message_start", "ping", "content_block_start", "content_block_delta",
                "content_block_stop", "content_block_start", "content_block_delta", "content_block_stop", "message_delta",
                "message_stop"), SseTestSupport.events(frames));
    }

    @Test
    void contentFilterMapsToRefusal() {
        List<String> frames = run(converter(), chunk("{\"content\":\"\"}"), finish("content_filter"));
        assertEquals("refusal", data(frames.get(frames.size() - 2)).get("delta").get("stop_reason").asText());
    }

    @Test
    void chunksAfterFinishAreIgnored() {
        OpenAiToAnthropicStream converter = converter();
        converter.onChunk(chunk("{\"content\":\"x\"}"));
        converter.finish();
        assertTrue(converter.onChunk(chunk("{\"content\":\"late\"}")).isEmpty());
    }
}
