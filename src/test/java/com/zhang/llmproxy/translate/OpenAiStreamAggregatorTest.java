package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiStreamAggregatorTest {

    private static final String HEAD = "{\"id\":\"chatcmpl-1\",\"model\":\"upstream-model\",\"created\":1700000000,\"choices\":[{\"index\":0,\"delta\":";

    @Test
    void textStreamIsMergedIntoOneCompletion() throws IOException {
        String sse = "data: " + HEAD + "{\"role\":\"assistant\",\"content\":\"\"},\"finish_reason\":null}]}\n\n"
                + "data: " + HEAD + "{\"content\":\"Hel\"},\"finish_reason\":null}]}\n\n"
                + ": OPENROUTER PROCESSING\n\n"
                + "data: " + HEAD + "{\"content\":\"lo\"},\"finish_reason\":null}]}\n\n"
                + "data: " + HEAD + "{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: " + "{\"id\":\"chatcmpl-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":9,\"completion_tokens\":2}}\n\n"
                + "data: [DONE]\n\n";
        ObjectNode completion = OpenAiStreamAggregator.aggregate(sse);
        assertEquals("chatcmpl-1", completion.get("id").asText());
        assertEquals("chat.completion", completion.get("object").asText());
        assertEquals(1700000000, completion.get("created").asLong());
        assertEquals("upstream-model", completion.get("model").asText());
        JsonNode message = completion.get("choices").get(0).get("message");
        assertEquals("assistant", message.get("role").asText());
        assertEquals("Hello", message.get("content").asText());
        assertEquals("stop", completion.get("choices").get(0).get("finish_reason").asText());
        assertEquals(9, completion.get("usage").get("prompt_tokens").asInt());
    }

    @Test
    void toolCallsAndReasoningAreAccumulated() throws IOException {
        String sse = "data: " + HEAD + "{\"reasoning_content\":\"think\"},\"finish_reason\":null}]}\n\n"
                + "data: " + HEAD + "{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"\"}}]},\"finish_reason\":null}]}\n\n"
                + "data: " + HEAD + "{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"city\\\":\"}}]},\"finish_reason\":null}]}\n\n"
                + "data: " + HEAD + "{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"Beijing\\\"}\"}}]},\"finish_reason\":null}]}\n\n"
                + "data: " + HEAD + "{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        ObjectNode completion = OpenAiStreamAggregator.aggregate(sse);
        JsonNode message = completion.get("choices").get(0).get("message");
        assertEquals("think", message.get("reasoning_content").asText());
        assertTrue(message.get("content").isNull());
        JsonNode toolCall = message.get("tool_calls").get(0);
        assertEquals("call_1", toolCall.get("id").asText());
        assertEquals("get_weather", toolCall.get("function").get("name").asText());
        assertEquals("{\"city\":\"Beijing\"}", toolCall.get("function").get("arguments").asText());
        assertEquals("tool_calls", completion.get("choices").get(0).get("finish_reason").asText());
        assertNull(completion.get("usage"));
    }

    @Test
    void emptyOrInvalidInputYieldsAnEmptyCompletion() throws IOException {
        ObjectNode completion = OpenAiStreamAggregator.aggregate("not sse at all");
        assertTrue(completion.get("choices").get(0).get("message").get("content").isNull());
        assertEquals("stop", completion.get("choices").get(0).get("finish_reason").asText());
        assertEquals("stop", OpenAiStreamAggregator.aggregate(null).get("choices").get(0).get("finish_reason").asText());
    }
}
