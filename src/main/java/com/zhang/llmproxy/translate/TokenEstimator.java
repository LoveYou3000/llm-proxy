package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.util.JsonUtils;

/**
 * 估算 Anthropic 请求的输入 token 数，供 /v1/messages/count_tokens 使用。
 * 上游是 OpenAI 规范的接口，没有对应的计数能力，只能按字符数做启发式估算：
 * 表意文字（中日韩）按每个字 1 个 token 计，其余字符按每 4 个字符 1 个 token 计，图片和二进制文档按固定值计
 */
public final class TokenEstimator {

    private static final int CHARS_PER_TOKEN = 4;
    private static final long IMAGE_TOKENS = 1600;
    private static final long BINARY_DOCUMENT_TOKENS = 2000;

    private TokenEstimator() {
    }

    public static long estimate(JsonNode anthropic) {
        long tokens = 0;
        if (anthropic == null || !anthropic.isObject()) {
            return 0;
        }
        tokens += estimateText(AnthropicToOpenAiRequest.joinSystemPrompt(anthropic.get("system")));
        for (JsonNode message : anthropic.path("messages")) {
            if (!message.isObject()) {
                continue;
            }
            tokens += estimateContent(message.get("content"));
        }
        for (JsonNode tool : anthropic.path("tools")) {
            if (!tool.isObject()) {
                continue;
            }
            tokens += estimateText(JsonUtils.text(tool, "name"));
            tokens += estimateText(JsonUtils.text(tool, "description"));
            tokens += estimateJson(tool.get("input_schema"));
        }
        return tokens;
    }

    static long estimateContent(JsonNode content) {
        if (content == null || content.isNull()) {
            return 0;
        }
        if (content.isTextual()) {
            return estimateText(content.asText());
        }
        if (!content.isArray()) {
            return estimateBlock(content);
        }
        long tokens = 0;
        for (JsonNode block : content) {
            tokens += estimateBlock(block);
        }
        return tokens;
    }

    private static long estimateBlock(JsonNode block) {
        if (block == null || block.isNull()) {
            return 0;
        }
        if (block.isTextual()) {
            return estimateText(block.asText());
        }
        if (!block.isObject()) {
            return 0;
        }
        String type = JsonUtils.text(block, "type");
        if ("text".equals(type)) {
            return estimateText(JsonUtils.text(block, "text"));
        }
        if ("image".equals(type)) {
            return IMAGE_TOKENS;
        }
        if ("document".equals(type)) {
            JsonNode source = block.get("source");
            String sourceType = source != null && source.isObject() ? JsonUtils.text(source, "type") : "";
            if ("content".equals(sourceType)) {
                return estimateContent(source.get("content"));
            }
            if ("text".equals(sourceType)) {
                return estimateText(source.hasNonNull("data") ? source.get("data").asText() : JsonUtils.text(block, "content"));
            }
            return BINARY_DOCUMENT_TOKENS;
        }
        if ("tool_use".equals(type)) {
            return estimateText(JsonUtils.text(block, "name")) + estimateJson(block.get("input"));
        }
        if ("tool_result".equals(type)) {
            return estimateContent(block.get("content"));
        }
        return estimateJson(block);
    }

    static long estimateText(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        long tokens = 0;
        int otherChars = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            i += Character.charCount(codePoint);
            if (isIdeographic(codePoint)) {
                tokens += 1;
            } else if (!Character.isWhitespace(codePoint)) {
                otherChars++;
            }
        }
        return tokens + (otherChars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
    }

    private static boolean isIdeographic(int codePoint) {
        Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL
                || script == Character.UnicodeScript.BOPOMOFO
                || script == Character.UnicodeScript.YI;
    }

    private static long estimateJson(JsonNode node) {
        return node == null || node.isNull() ? 0 : estimateText(JsonUtils.write(node));
    }
}
