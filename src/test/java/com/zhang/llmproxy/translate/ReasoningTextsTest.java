package com.zhang.llmproxy.translate;

import com.zhang.llmproxy.TestSupport;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReasoningTextsTest {

    @Test
    void firstNonEmptyFieldWins() {
        assertEquals(Arrays.asList("a"), ReasoningTexts.of(TestSupport.json("{\"reasoning_content\":\"a\",\"reasoning\":\"b\"}")));
        assertEquals(Arrays.asList("b"), ReasoningTexts.of(TestSupport.json("{\"reasoning\":\"b\",\"reasoning_details\":[{\"text\":\"c\"}]}")));
    }

    @Test
    void reasoningDetailsEntriesUseWhateverTextFieldTheyHave() {
        assertEquals(Arrays.asList("c", "d"), ReasoningTexts.of(TestSupport.json(
                "{\"reasoning_details\":[{\"type\":\"reasoning.text\",\"text\":\"c\"},{\"type\":\"reasoning.summary\",\"summary\":\"d\"},"
                        + "{\"type\":\"reasoning.encrypted\",\"data\":\"x\"}]}")));
    }

    @Test
    void emptyOrMissingValuesYieldNothing() {
        assertTrue(ReasoningTexts.of(TestSupport.json("{\"reasoning_content\":\"\"}")).isEmpty(), "空串不算");
        assertTrue(ReasoningTexts.of(TestSupport.json("{\"reasoning_content\":\"   \"}")).isEmpty(), "空白不算");
        assertTrue(ReasoningTexts.of(null).isEmpty());
        assertTrue(ReasoningTexts.of(TestSupport.json("\"text\"")).isEmpty());
        assertEquals("", ReasoningTexts.first(null));
        assertEquals("a", ReasoningTexts.first(TestSupport.json("{\"reasoning_content\":\"a\"}")));
    }
}
