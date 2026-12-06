package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.util.JsonUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 从 OpenAI 风格的响应中提取推理（思考）文本。
 * 不同上游使用的字段不一样：DeepSeek、Qwen 等用 reasoning_content，OpenRouter 等用 reasoning / reasoning_details，
 * 这里按 reasoning_content → reasoning → reasoning_details → thinking 的顺序取第一个能拿到非空文本的字段
 */
public final class ReasoningTexts {

    private static final String[] FIELDS = {"reasoning_content", "reasoning", "reasoning_details", "thinking"};
    private static final String[] TEXT_FIELDS = {"text", "thinking", "reasoning", "summary"};

    private ReasoningTexts() {
    }

    /**
     * 返回该节点里的全部推理文本片段；没有则为空列表
     */
    public static List<String> of(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Collections.emptyList();
        }
        for (String field : FIELDS) {
            List<String> texts = new ArrayList<>();
            collectInto(node.get(field), texts);
            if (!texts.isEmpty()) {
                return texts;
            }
        }
        return Collections.emptyList();
    }

    /**
     * 返回第一段推理文本；没有则为空串
     */
    public static String first(JsonNode node) {
        List<String> texts = of(node);
        return texts.isEmpty() ? "" : texts.get(0);
    }

    private static void collectInto(JsonNode value, List<String> texts) {
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isTextual()) {
            if (!JsonUtils.isBlank(value.asText())) {
                texts.add(value.asText());
            }
            return;
        }
        if (value.isArray()) {
            for (JsonNode item : value) {
                collectInto(item, texts);
            }
            return;
        }
        if (value.isObject()) {
            for (String field : TEXT_FIELDS) {
                JsonNode text = value.get(field);
                if (text != null && text.isTextual() && !JsonUtils.isBlank(text.asText())) {
                    texts.add(text.asText());
                    return;
                }
            }
        }
    }
}
