package com.zhang.llmproxy.translate;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ToolArgumentsTest {

    @Test
    void objectsAndEmptyInputAreAccepted() {
        assertEquals(1, ToolArguments.parseObject("{\"a\":1}").get("a").asInt());
        assertEquals(0, ToolArguments.parseObject("   ").size());
        assertEquals(0, ToolArguments.parseObject(null).size());
    }

    @Test
    void codeFencedJsonIsUnwrapped() {
        assertEquals(1, ToolArguments.parseObject("```json\n{\"a\":1}\n```").get("a").asInt());
        assertEquals("{\"a\":1}", ToolArguments.stripCodeFences("```\n{\"a\":1}"));
        assertEquals("{\"a\":1}", ToolArguments.stripCodeFences("```json\n{\"a\":1}"));
    }

    @Test
    void anythingThatIsNotAnObjectIsRejected() {
        assertNull(ToolArguments.parseObject("{\"a\":"));
        assertNull(ToolArguments.parseObject("[1]"));
        assertNull(ToolArguments.parseObject("not json"));
        assertNull(ToolArguments.parseObject("\"text\""));
    }
}
