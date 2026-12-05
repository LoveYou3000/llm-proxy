package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.util.JsonUtils;
import lombok.Value;

/**
 * 一次请求的 token 用量，同时兼容 OpenAI 与 Anthropic 两种上报格式。
 * 注意两边的口径不同：OpenAI 的 prompt_tokens 包含命中缓存的部分，Anthropic 的 input_tokens 不包含
 */
@Value
public class TokenUsage {

    /**
     * 没有用量信息时的空值
     */
    public static final TokenUsage NONE = new TokenUsage(false, 0, 0, 0, 0, -1);

    /**
     * 响应里是否带了 usage
     */
    boolean present;

    /**
     * 输入 token（不含缓存部分）
     */
    long inputTokens;

    /**
     * 输出 token
     */
    long outputTokens;

    /**
     * 命中缓存的输入 token
     */
    long cacheReadInputTokens;

    /**
     * 写入缓存的输入 token
     */
    long cacheCreationInputTokens;

    /**
     * 输出中的推理 token；未知为 -1
     */
    long reasoningTokens;

    public static TokenUsage fromOpenAi(JsonNode usage) {
        if (usage == null || !usage.isObject()) {
            return NONE;
        }
        long cachedRead = 0;
        long cacheWrite = 0;
        long input;
        long output;
        if (usage.hasNonNull("prompt_tokens") || !usage.hasNonNull("input_tokens")) {
            long prompt = usage.path("prompt_tokens").asLong(0);
            JsonNode promptDetails = usage.path("prompt_tokens_details");
            cachedRead = promptDetails.path("cached_tokens").asLong(0);
            cacheWrite = promptDetails.path("cache_write_tokens").asLong(0);
            if (cacheWrite <= 0) {
                cacheWrite = promptDetails.path("cache_creation_tokens").asLong(0);
            }
            input = Math.max(0, prompt - cachedRead - cacheWrite);
            output = usage.path("completion_tokens").asLong(0);
        } else {
            // 个别上游在 OpenAI 规范的响应里使用了 Anthropic 的字段名
            input = usage.path("input_tokens").asLong(0);
            output = usage.path("output_tokens").asLong(0);
            cachedRead = usage.path("cache_read_input_tokens").asLong(0);
            cacheWrite = usage.path("cache_creation_input_tokens").asLong(0);
        }
        long reasoning = usage.path("completion_tokens_details").path("reasoning_tokens").asLong(-1);
        return new TokenUsage(true, input, output, Math.max(0, cachedRead), Math.max(0, cacheWrite), reasoning);
    }

    /**
     * 输出为 Anthropic 规范的 usage 对象
     */
    public ObjectNode toAnthropic() {
        ObjectNode node = JsonUtils.object();
        node.put("input_tokens", inputTokens);
        node.put("output_tokens", outputTokens);
        node.put("cache_creation_input_tokens", cacheCreationInputTokens);
        node.put("cache_read_input_tokens", cacheReadInputTokens);
        return node;
    }
}
