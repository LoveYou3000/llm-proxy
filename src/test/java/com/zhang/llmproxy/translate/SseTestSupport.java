package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.TestSupport;

import java.util.ArrayList;
import java.util.List;

/**
 * 测试里构造 OpenAI chunk、解析 Anthropic SSE 帧的辅助工具
 */
final class SseTestSupport {

    private static final String FRAME_HEAD = "{\"id\":\"chatcmpl-1\",\"model\":\"upstream-model\",\"choices\":[{\"index\":0,\"delta\":";

    private SseTestSupport() {
    }

    /**
     * 带增量的 chunk
     */
    static JsonNode chunk(String delta) {
        return TestSupport.json(FRAME_HEAD + delta + ",\"finish_reason\":null}]}");
    }

    /**
     * 只有 finish_reason 的 chunk
     */
    static JsonNode finish(String finishReason) {
        return TestSupport.json("{\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"" + finishReason + "\"}]}");
    }

    /**
     * 只带 usage 的收尾 chunk
     */
    static JsonNode usage(String usage) {
        return TestSupport.json("{\"id\":\"chatcmpl-1\",\"choices\":[],\"usage\":" + usage + "}");
    }

    static String event(String frame) {
        assertTrue(frame.startsWith("event: "), "不是 SSE 帧: " + frame);
        return frame.substring("event: ".length(), frame.indexOf('\n'));
    }

    static JsonNode data(String frame) {
        for (String line : frame.split("\n")) {
            if (line.startsWith("data: ")) {
                return TestSupport.json(line.substring("data: ".length()));
            }
        }
        throw new AssertionError("帧里没有 data: " + frame);
    }

    static List<String> events(List<String> frames) {
        List<String> events = new ArrayList<>();
        for (String frame : frames) {
            events.add(event(frame));
        }
        return events;
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
