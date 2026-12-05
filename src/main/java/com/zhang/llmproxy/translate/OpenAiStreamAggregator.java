package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.util.JsonUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.Map;
import java.util.TreeMap;

/**
 * 把上游的 SSE 流聚合为一个完整的 chat.completion 对象。
 * 用于客户端要求非流式、上游却按流式返回的兜底场景
 */
public final class OpenAiStreamAggregator {

    private OpenAiStreamAggregator() {
    }

    public static ObjectNode aggregate(String sseText) throws IOException {
        String id = "";
        String model = "";
        Long created = null;
        JsonNode usage = null;
        String finishReason = "";
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        Map<Integer, ToolCallAccumulator> toolCalls = new TreeMap<>();

        BufferedReader reader = new BufferedReader(new StringReader(sseText == null ? "" : sseText));
        String line;
        while ((line = reader.readLine()) != null) {
            if (!line.startsWith("data:")) {
                continue;
            }
            String data = line.substring(5).trim();
            if (data.isEmpty() || "[DONE]".equals(data)) {
                continue;
            }
            JsonNode node = JsonUtils.parse(data);
            if (node == null || !node.isObject()) {
                continue;
            }
            if (JsonUtils.isBlank(id)) {
                id = JsonUtils.text(node, "id");
            }
            if (JsonUtils.isBlank(model)) {
                model = JsonUtils.text(node, "model");
            }
            if (created == null && node.hasNonNull("created") && node.get("created").isNumber()) {
                created = node.get("created").asLong();
            }
            JsonNode usageNode = node.get("usage");
            if (usageNode != null && usageNode.isObject()) {
                usage = usageNode;
            }
            JsonNode choice = node.path("choices").path(0);
            String finish = JsonUtils.text(choice, "finish_reason");
            if (!finish.isEmpty()) {
                finishReason = finish;
            }
            JsonNode delta = choice.get("delta");
            if (delta == null || !delta.isObject()) {
                continue;
            }
            JsonNode contentNode = delta.get("content");
            if (contentNode != null && contentNode.isTextual()) {
                content.append(contentNode.asText());
            } else if (contentNode != null && contentNode.isArray()) {
                for (JsonNode part : contentNode) {
                    if (part.isTextual()) {
                        content.append(part.asText());
                    } else if ("text".equals(JsonUtils.text(part, "type"))) {
                        content.append(JsonUtils.text(part, "text"));
                    }
                }
            }
            for (String text : ReasoningTexts.of(delta)) {
                reasoning.append(text);
            }
            JsonNode toolCallsDelta = delta.get("tool_calls");
            if (toolCallsDelta != null && toolCallsDelta.isArray()) {
                int position = 0;
                for (JsonNode toolCall : toolCallsDelta) {
                    int index = toolCall.path("index").asInt(position);
                    ToolCallAccumulator accumulator = toolCalls.get(index);
                    if (accumulator == null) {
                        accumulator = new ToolCallAccumulator(index);
                        toolCalls.put(index, accumulator);
                    }
                    if (JsonUtils.isBlank(accumulator.id)) {
                        accumulator.id = JsonUtils.text(toolCall, "id");
                    }
                    JsonNode function = toolCall.get("function");
                    if (function != null && function.isObject()) {
                        if (JsonUtils.isBlank(accumulator.name)) {
                            accumulator.name = JsonUtils.text(function, "name");
                        }
                        JsonNode arguments = function.get("arguments");
                        if (arguments != null && arguments.isTextual()) {
                            accumulator.arguments.append(arguments.asText());
                        }
                    }
                    position++;
                }
            }
        }

        ObjectNode message = JsonUtils.object();
        message.put("role", "assistant");
        message.put("content", content.length() == 0 ? null : content.toString());
        if (reasoning.length() > 0) {
            message.put("reasoning_content", reasoning.toString());
        }
        if (!toolCalls.isEmpty()) {
            ArrayNode calls = JsonUtils.array();
            for (ToolCallAccumulator accumulator : toolCalls.values()) {
                ObjectNode call = JsonUtils.object();
                call.put("id", OpenAiToAnthropicResponse.randomId("call_", accumulator.id));
                call.put("type", "function");
                ObjectNode function = call.putObject("function");
                function.put("name", accumulator.name);
                function.put("arguments", accumulator.arguments.length() == 0 ? "{}" : accumulator.arguments.toString());
                calls.add(call);
            }
            message.set("tool_calls", calls);
        }

        ObjectNode choice = JsonUtils.object();
        choice.put("index", 0);
        choice.set("message", message);
        choice.put("finish_reason", !finishReason.isEmpty() ? finishReason : toolCalls.isEmpty() ? "stop" : "tool_calls");
        ArrayNode choices = JsonUtils.array();
        choices.add(choice);

        ObjectNode out = JsonUtils.object();
        out.put("id", OpenAiToAnthropicResponse.randomId("chatcmpl-", id));
        out.put("object", "chat.completion");
        out.put("created", created == null ? System.currentTimeMillis() / 1000 : created);
        out.put("model", model);
        out.set("choices", choices);
        if (usage != null) {
            out.set("usage", usage.deepCopy());
        }
        return out;
    }

    private static final class ToolCallAccumulator {
        private final int index;
        private String id = "";
        private String name = "";
        private final StringBuilder arguments = new StringBuilder();

        private ToolCallAccumulator(int index) {
            this.index = index;
        }
    }
}
