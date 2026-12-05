package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.util.JsonUtils;

import java.util.UUID;

/**
 * OpenAI Chat Completions 响应 → Anthropic Messages 响应（非流式）
 */
public final class OpenAiToAnthropicResponse {

    public static final String STOP_END_TURN = "end_turn";
    public static final String STOP_TOOL_USE = "tool_use";
    public static final String STOP_MAX_TOKENS = "max_tokens";
    public static final String STOP_REFUSAL = "refusal";

    private OpenAiToAnthropicResponse() {
    }

    /**
     * @param requestModel 客户端请求的模型名
     * @param rewriteModel 响应里的 model 是否改写为客户端请求的模型名
     */
    public static ObjectNode toMessage(JsonNode openAi, String requestModel, boolean rewriteModel) {
        ObjectNode out = JsonUtils.object();
        out.put("id", randomId("msg_", JsonUtils.text(openAi, "id")));
        out.put("type", "message");
        out.put("role", "assistant");
        out.put("model", resolveModel(JsonUtils.text(openAi, "model"), requestModel, rewriteModel));

        ArrayNode content = JsonUtils.array();
        JsonNode choice = openAi.path("choices").path(0);
        JsonNode message = choice.path("message");
        boolean hasToolCall = false;
        boolean toolArgumentsValid = true;
        if (message.isObject()) {
            for (String reasoning : ReasoningTexts.of(message)) {
                if (!JsonUtils.isBlank(reasoning)) {
                    content.add(thinkingBlock(reasoning));
                }
            }
            appendTextContent(message.get("content"), content);
            JsonNode toolCalls = message.get("tool_calls");
            if (toolCalls != null && toolCalls.isArray()) {
                for (JsonNode toolCall : toolCalls) {
                    hasToolCall = true;
                    JsonNode input = ToolArguments.parseObject(JsonUtils.text(toolCall.path("function"), "arguments"));
                    if (input == null) {
                        toolArgumentsValid = false;
                        input = JsonUtils.object();
                    }
                    ObjectNode block = JsonUtils.object();
                    block.put("type", "tool_use");
                    block.put("id", randomId("toolu_", JsonUtils.text(toolCall, "id")));
                    block.put("name", JsonUtils.text(toolCall.path("function"), "name"));
                    block.set("input", input);
                    content.add(block);
                }
            }
        }
        if (content.size() == 0) {
            // Anthropic 的 message 至少要有一个内容块
            content.add(textBlock(""));
        }
        out.set("content", content);
        out.put("stop_reason", stopReason(JsonUtils.text(choice, "finish_reason"), hasToolCall, toolArgumentsValid));
        out.putNull("stop_sequence");
        out.set("usage", TokenUsage.fromOpenAi(openAi.get("usage")).toAnthropic());
        return out;
    }

    /**
     * OpenAI finish_reason → Anthropic stop_reason。
     * 有工具调用时：参数完整为 tool_use，参数被截断则为 max_tokens，让客户端知道输出不完整
     */
    static String stopReason(String finishReason, boolean hasToolCall, boolean toolArgumentsValid) {
        if ("length".equals(finishReason)) {
            return STOP_MAX_TOKENS;
        }
        if ("content_filter".equals(finishReason)) {
            return STOP_REFUSAL;
        }
        if (hasToolCall) {
            return toolArgumentsValid ? STOP_TOOL_USE : STOP_MAX_TOKENS;
        }
        if ("tool_calls".equals(finishReason) || "function_call".equals(finishReason)) {
            return STOP_TOOL_USE;
        }
        return STOP_END_TURN;
    }

    static String resolveModel(String upstreamModel, String requestModel, boolean rewriteModel) {
        if (rewriteModel || JsonUtils.isBlank(upstreamModel)) {
            return requestModel;
        }
        return upstreamModel;
    }

    static String randomId(String prefix, String upstreamId) {
        if (!JsonUtils.isBlank(upstreamId)) {
            return upstreamId.trim();
        }
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    static ObjectNode thinkingBlock(String thinking) {
        ObjectNode block = JsonUtils.object();
        block.put("type", "thinking");
        block.put("thinking", thinking);
        return block;
    }

    static ObjectNode textBlock(String text) {
        ObjectNode block = JsonUtils.object();
        block.put("type", "text");
        block.put("text", text);
        return block;
    }

    /**
     * message.content（字符串或内容块数组）→ text / thinking 块，相邻的文本块合并为一个
     */
    private static void appendTextContent(JsonNode content, ArrayNode blocks) {
        if (content == null || content.isNull()) {
            return;
        }
        if (content.isTextual()) {
            if (!content.asText().isEmpty()) {
                blocks.add(textBlock(content.asText()));
            }
            return;
        }
        if (!content.isArray()) {
            return;
        }
        StringBuilder text = null;
        for (JsonNode part : content) {
            String type = part.isObject() ? JsonUtils.text(part, "type") : "";
            if (part.isTextual() || "text".equals(type)) {
                String piece = part.isTextual() ? part.asText() : JsonUtils.text(part, "text");
                if (piece.isEmpty()) {
                    continue;
                }
                if (text == null) {
                    text = new StringBuilder();
                }
                text.append(piece);
            } else if ("thinking".equals(type) || "reasoning".equals(type)) {
                String reasoning = ReasoningTexts.first(part);
                if (JsonUtils.isBlank(reasoning)) {
                    continue;
                }
                if (text != null) {
                    blocks.add(textBlock(text.toString()));
                    text = null;
                }
                blocks.add(thinkingBlock(reasoning));
            }
        }
        if (text != null) {
            blocks.add(textBlock(text.toString()));
        }
    }
}
