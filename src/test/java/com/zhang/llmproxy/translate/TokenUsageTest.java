package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.TestSupport;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TokenUsageTest {

    @Test
    void openAiUsageExcludesCachedTokensFromInput() {
        TokenUsage usage = TokenUsage.fromOpenAi(TestSupport.json(
                "{\"prompt_tokens\":100,\"completion_tokens\":20,\"total_tokens\":120,"
                        + "\"prompt_tokens_details\":{\"cached_tokens\":30},\"completion_tokens_details\":{\"reasoning_tokens\":7}}"));
        assertTrue(usage.isPresent());
        assertEquals(70, usage.getInputTokens());
        assertEquals(20, usage.getOutputTokens());
        assertEquals(30, usage.getCacheReadInputTokens());
        assertEquals(0, usage.getCacheCreationInputTokens());
        assertEquals(7, usage.getReasoningTokens());
        JsonNode node = usage.toAnthropic();
        assertEquals(70, node.get("input_tokens").asInt());
        assertEquals(20, node.get("output_tokens").asInt());
        assertEquals(30, node.get("cache_read_input_tokens").asInt());
        assertEquals(0, node.get("cache_creation_input_tokens").asInt());
    }

    @Test
    void cacheWriteTokensAreAcceptedUnderBothNames() {
        assertEquals(10, TokenUsage.fromOpenAi(TestSupport.json("{\"prompt_tokens\":50,\"prompt_tokens_details\":{\"cache_write_tokens\":10}}"))
                .getCacheCreationInputTokens());
        TokenUsage creation = TokenUsage.fromOpenAi(TestSupport.json("{\"prompt_tokens\":50,\"prompt_tokens_details\":{\"cache_creation_tokens\":10}}"));
        assertEquals(10, creation.getCacheCreationInputTokens());
        assertEquals(40, creation.getInputTokens());
    }

    @Test
    void inputNeverGoesNegativeWhenCachedTokensExceedPromptTokens() {
        TokenUsage usage = TokenUsage.fromOpenAi(TestSupport.json("{\"prompt_tokens\":5,\"prompt_tokens_details\":{\"cached_tokens\":9}}"));
        assertEquals(0, usage.getInputTokens());
        assertEquals(9, usage.getCacheReadInputTokens());
    }

    @Test
    void anthropicStyleUsageIsAlsoAccepted() {
        TokenUsage usage = TokenUsage.fromOpenAi(TestSupport.json(
                "{\"input_tokens\":12,\"output_tokens\":3,\"cache_read_input_tokens\":4,\"cache_creation_input_tokens\":5}"));
        assertEquals(12, usage.getInputTokens());
        assertEquals(3, usage.getOutputTokens());
        assertEquals(4, usage.getCacheReadInputTokens());
        assertEquals(5, usage.getCacheCreationInputTokens());
    }

    @Test
    void missingUsageIsEmpty() {
        assertFalse(TokenUsage.fromOpenAi(null).isPresent());
        assertFalse(TokenUsage.fromOpenAi(TestSupport.json("\"not an object\"")).isPresent());
        assertFalse(TokenUsage.NONE.isPresent());
        assertEquals(-1, TokenUsage.NONE.getReasoningTokens());
    }
}
