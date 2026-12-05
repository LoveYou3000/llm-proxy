package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.zhang.llmproxy.router.ProviderTarget;
import com.zhang.llmproxy.util.JsonUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Anthropic Messages 请求 → OpenAI Chat Completions 请求。
 * 只做两种规范之间能对应上的转换，Anthropic 特有且 OpenAI 无法表达的字段（top_k、metadata、cache_control 等）会被丢弃
 */
public final class AnthropicToOpenAiRequest {

    /**
     * OpenAI 的 stop 最多接受 4 个值
     */
    private static final int MAX_STOP_SEQUENCES = 4;

    private static final String TOOL_MEDIA_NOTICE = "Media returned by the preceding tool call(s):";
    private static final String TOOL_MEDIA_PLACEHOLDER =
            "[The tool returned media content; the images or documents follow in the next user message.]";
    private static final String MISSING_TOOL_RESULT = "[Tool result not provided]";
    private static final String UNSUPPORTED_DOCUMENT = "[Unsupported document content]";
    private static final String MISSING_TOOL_USE_ID = "toolu_missing";

    private AnthropicToOpenAiRequest() {
    }

    /**
     * @param upstreamModel 转发给上游的模型名
     * @param stream        是否以流式请求上游
     */
    public static ObjectNode translate(JsonNode anthropic, ProviderTarget provider, String upstreamModel, boolean stream) {
        ObjectNode out = JsonUtils.object();
        out.put("model", upstreamModel);
        out.put("stream", stream);

        JsonNode maxTokens = anthropic.get("max_tokens");
        if (maxTokens != null && maxTokens.isNumber() && maxTokens.asLong() > 0) {
            out.put(provider.getMaxTokensField(), maxTokens.asLong());
        }
        copyNumber(anthropic, out, "temperature");
        copyNumber(anthropic, out, "top_p");

        JsonNode stopSequences = anthropic.get("stop_sequences");
        if (stopSequences != null && stopSequences.isArray()) {
            ArrayNode stop = JsonUtils.array();
            for (JsonNode sequence : stopSequences) {
                if (sequence.isTextual() && !sequence.asText().isEmpty() && stop.size() < MAX_STOP_SEQUENCES) {
                    stop.add(sequence.asText());
                }
            }
            if (stop.size() > 0) {
                out.set("stop", stop);
            }
        }

        String effort = ReasoningEffort.normalize(resolveReasoningEffort(anthropic), provider.getSupportedReasoningEfforts());
        if (effort != null) {
            out.put("reasoning_effort", effort);
        }

        ArrayNode messages = JsonUtils.array();
        String system = joinSystemPrompt(anthropic.get("system"));
        if (!JsonUtils.isBlank(system)) {
            messages.add(textMessage("system", system));
        }
        for (JsonNode message : convertMessages(anthropic.get("messages"), provider)) {
            messages.add(message);
        }
        out.set("messages", messages);

        Map<String, JsonNode> tools = convertTools(anthropic.get("tools"), out);
        convertToolChoice(anthropic.get("tool_choice"), out, tools);

        if (stream && provider.isStreamOptionsIncludeUsage()) {
            out.set("stream_options", JsonUtils.object().put("include_usage", true));
        }
        return out;
    }

    /**
     * Anthropic 的 thinking 配置 / output_config.effort → reasoning_effort 档位（尚未按上游能力收敛）。
     * 未开启思考时返回 null
     */
    static String resolveReasoningEffort(JsonNode anthropic) {
        String explicit = JsonUtils.text(anthropic.path("output_config"), "effort").trim().toLowerCase(Locale.ROOT);
        JsonNode thinking = anthropic.get("thinking");
        if (thinking == null || !thinking.isObject()) {
            return JsonUtils.isBlank(explicit) ? null : explicit;
        }
        String type = JsonUtils.text(thinking, "type");
        if ("enabled".equals(type)) {
            JsonNode budget = thinking.get("budget_tokens");
            if (budget != null && budget.isNumber()) {
                return ReasoningEffort.fromBudget(budget.asLong());
            }
            return JsonUtils.isBlank(explicit) ? ReasoningEffort.fromBudget(-1) : explicit;
        }
        if ("adaptive".equals(type) || "auto".equals(type)) {
            return JsonUtils.isBlank(explicit) ? "xhigh" : explicit;
        }
        // disabled：不传 reasoning_effort，交给上游默认
        return null;
    }

    /**
     * system 可以是字符串或文本块数组，统一合并成一段文本
     */
    static String joinSystemPrompt(JsonNode system) {
        if (system == null || system.isNull()) {
            return "";
        }
        if (system.isTextual()) {
            return system.asText();
        }
        if (!system.isArray()) {
            return "";
        }
        List<String> texts = new ArrayList<>();
        for (JsonNode block : system) {
            if (block.isTextual()) {
                if (!JsonUtils.isBlank(block.asText())) {
                    texts.add(block.asText());
                }
            } else if (block.isObject() && JsonUtils.hasText(block, "text")) {
                texts.add(JsonUtils.text(block, "text"));
            }
        }
        return String.join("\n\n", texts);
    }

    private static ArrayNode convertMessages(JsonNode messages, ProviderTarget provider) {
        MessageSink sink = new MessageSink();
        if (messages != null && messages.isArray()) {
            for (JsonNode message : messages) {
                if (!message.isObject()) {
                    continue;
                }
                boolean assistant = "assistant".equals(JsonUtils.text(message, "role"));
                JsonNode content = message.get("content");
                if (content == null || content.isNull()) {
                    continue;
                }
                if (content.isTextual()) {
                    if (!JsonUtils.isBlank(content.asText())) {
                        sink.add(textMessage(assistant ? "assistant" : "user", content.asText()));
                    }
                    continue;
                }
                if (content.isArray()) {
                    convertBlocks(assistant, content, provider, sink);
                }
            }
        }
        sink.flushPending();
        ArrayNode result = JsonUtils.array();
        for (ObjectNode message : sink.messages) {
            result.add(message);
        }
        return result;
    }

    /**
     * 消息收集器。OpenAI 要求 role=tool 的消息必须紧跟在带 tool_calls 的 assistant 消息之后，
     * 所以这里顺带修复历史消息里不完整的工具调用链
     */
    private static final class MessageSink {

        private final List<ObjectNode> messages = new ArrayList<>();
        private final Set<String> pendingToolCallIds = new LinkedHashSet<>();

        void addToolResult(ObjectNode toolMessage) {
            String toolCallId = JsonUtils.text(toolMessage, "tool_call_id");
            if (pendingToolCallIds.remove(toolCallId)) {
                messages.add(toolMessage);
            } else {
                // 找不到对应的 tool_call（历史被截断等）：降级为一条 user 消息，避免上游因 tool 消息孤儿化而报错
                String content = JsonUtils.text(toolMessage, "content");
                messages.add(textMessage("user", "[Tool result for " + toolCallId + "]" + (JsonUtils.isBlank(content) ? "" : ": " + content)));
            }
        }

        void add(ObjectNode message) {
            flushPending();
            messages.add(message);
            if ("assistant".equals(JsonUtils.text(message, "role")) && message.has("tool_calls")) {
                for (JsonNode toolCall : message.get("tool_calls")) {
                    pendingToolCallIds.add(JsonUtils.text(toolCall, "id"));
                }
            }
        }

        /**
         * 为尚未返回结果的 tool_call 补一条占位结果，否则上游会拒绝这段历史
         */
        void flushPending() {
            for (String toolCallId : pendingToolCallIds) {
                ObjectNode placeholder = JsonUtils.object();
                placeholder.put("role", "tool");
                placeholder.put("tool_call_id", toolCallId);
                placeholder.put("content", MISSING_TOOL_RESULT);
                messages.add(placeholder);
            }
            pendingToolCallIds.clear();
        }
    }

    private static void convertBlocks(boolean assistant, JsonNode blocks, ProviderTarget provider, MessageSink sink) {
        List<JsonNode> parts = new ArrayList<>();
        StringBuilder reasoning = new StringBuilder();
        ArrayNode toolCalls = null;
        List<ObjectNode> toolResults = new ArrayList<>();
        List<JsonNode> relayedMedia = null;

        for (JsonNode block : blocks) {
            if (block.isTextual()) {
                if (!JsonUtils.isBlank(block.asText())) {
                    parts.add(textPart(block.asText()));
                }
                continue;
            }
            if (!block.isObject()) {
                continue;
            }
            String type = JsonUtils.text(block, "type");
            if ("text".equals(type)) {
                String text = JsonUtils.text(block, "text");
                if (!JsonUtils.isBlank(text)) {
                    parts.add(textPart(text));
                }
            } else if ("image".equals(type)) {
                JsonNode image = imagePart(block);
                if (image != null) {
                    parts.add(image);
                }
            } else if ("document".equals(type)) {
                parts.addAll(documentParts(block));
            } else if ("thinking".equals(type) || "redacted_thinking".equals(type)) {
                // 仅当上游要求回传时才把 assistant 的 thinking 转成 reasoning_content；
                // redacted_thinking 是加密内容，无法还原，直接忽略
                if (assistant && "thinking".equals(type) && provider.isReplayThinking()) {
                    String text = JsonUtils.text(block, "thinking");
                    if (!JsonUtils.isBlank(text)) {
                        if (reasoning.length() > 0) {
                            reasoning.append("\n\n");
                        }
                        reasoning.append(text);
                    }
                }
            } else if ("tool_use".equals(type)) {
                // 只接受 assistant 消息里的 tool_use，避免 user 消息伪造工具调用
                if (assistant) {
                    if (toolCalls == null) {
                        toolCalls = JsonUtils.array();
                    }
                    toolCalls.add(toolCall(block));
                }
            } else if ("tool_result".equals(type)) {
                ObjectNode toolResult = JsonUtils.object();
                List<JsonNode> media = new ArrayList<>();
                convertToolResult(block, toolResult, media);
                toolResults.add(toolResult);
                if (!media.isEmpty()) {
                    if (relayedMedia == null) {
                        relayedMedia = new ArrayList<>();
                    }
                    relayedMedia.addAll(media);
                }
            } else {
                // 未知类型的内容块如果带 text，按文本处理
                String text = JsonUtils.text(block, "text");
                if (!JsonUtils.isBlank(text)) {
                    parts.add(textPart(text));
                }
            }
        }

        // OpenAI 要求 tool 消息紧跟在带 tool_calls 的 assistant 消息之后，所以先输出工具结果
        for (ObjectNode toolResult : toolResults) {
            sink.addToolResult(toolResult);
        }

        // OpenAI 的 tool 消息只能放文本，工具返回的图片、文件改为放进紧随其后的 user 消息
        if (relayedMedia != null) {
            List<JsonNode> relay = new ArrayList<>();
            relay.add(textPart(TOOL_MEDIA_NOTICE));
            relay.addAll(relayedMedia);
            if (!assistant && !parts.isEmpty()) {
                // 当前本身就是 user 消息，直接并入，保持对话轮次不变
                parts.addAll(0, relay);
            } else {
                sink.add(userContentMessage(relay));
            }
        }

        if (assistant) {
            boolean hasContent = !parts.isEmpty();
            boolean hasReasoning = reasoning.length() > 0;
            boolean hasToolCalls = toolCalls != null;
            if (hasContent || hasReasoning || hasToolCalls) {
                // 文本、推理、工具调用合并在同一条 assistant 消息里，拆开会导致 tool_calls 与其结果之间隔着别的消息
                ObjectNode message = JsonUtils.object();
                message.put("role", "assistant");
                message.set("content", hasContent ? contentOf(parts) : TextNode.valueOf(""));
                if (hasReasoning) {
                    message.put("reasoning_content", reasoning.toString());
                }
                if (hasToolCalls) {
                    message.set("tool_calls", toolCalls);
                }
                sink.add(message);
            }
        } else if (!parts.isEmpty()) {
            ObjectNode message = JsonUtils.object();
            message.put("role", "user");
            message.set("content", contentOf(parts));
            sink.add(message);
        }
    }

    private static void convertToolResult(JsonNode block, ObjectNode toolMessage, List<JsonNode> mediaOut) {
        toolMessage.put("role", "tool");
        toolMessage.put("tool_call_id", toolUseId(JsonUtils.text(block, "tool_use_id")));
        toolMessage.put("content", toolResultText(block.get("content"), mediaOut));
    }

    /**
     * tool_result 的 content → 纯文本；其中的图片、文件被抽出放进 mediaOut
     */
    private static String toolResultText(JsonNode content, List<JsonNode> mediaOut) {
        if (content == null || content.isNull()) {
            return "";
        }
        if (content.isTextual()) {
            return content.asText();
        }
        if (!content.isObject() && !content.isArray()) {
            return content.asText();
        }
        List<String> texts = new ArrayList<>();
        if (content.isArray()) {
            for (JsonNode item : content) {
                collectResultContent(item, texts, mediaOut);
            }
        } else {
            collectResultContent(content, texts, mediaOut);
        }
        String joined = String.join("\n\n", texts);
        if (!JsonUtils.isBlank(joined)) {
            return joined;
        }
        if (!mediaOut.isEmpty()) {
            return TOOL_MEDIA_PLACEHOLDER;
        }
        // 没有可识别的文本，原样给出 JSON
        return content.isArray() && content.size() == 0 ? "" : content.toString();
    }

    private static void collectResultContent(JsonNode item, List<String> texts, List<JsonNode> mediaOut) {
        if (item.isTextual()) {
            texts.add(item.asText());
            return;
        }
        if (!item.isObject()) {
            return;
        }
        String type = JsonUtils.text(item, "type");
        if ("text".equals(type)) {
            texts.add(JsonUtils.text(item, "text"));
        } else if ("image".equals(type)) {
            JsonNode image = imagePart(item);
            if (image != null) {
                mediaOut.add(image);
            } else {
                texts.add(UNSUPPORTED_DOCUMENT);
            }
        } else if ("document".equals(type)) {
            for (JsonNode part : documentParts(item)) {
                if ("text".equals(JsonUtils.text(part, "type"))) {
                    texts.add(JsonUtils.text(part, "text"));
                } else {
                    mediaOut.add(part);
                }
            }
        } else if (item.hasNonNull("text") && item.get("text").isTextual()) {
            texts.add(item.get("text").asText());
        } else {
            texts.add(item.toString());
        }
    }

    private static ObjectNode toolCall(JsonNode block) {
        ObjectNode toolCall = JsonUtils.object();
        toolCall.put("id", toolUseId(JsonUtils.text(block, "id")));
        toolCall.put("type", "function");
        ObjectNode function = JsonUtils.object();
        function.put("name", JsonUtils.text(block, "name"));
        function.put("arguments", argumentsOf(block.get("input")));
        toolCall.set("function", function);
        return toolCall;
    }

    /**
     * tool_use.input 必须是对象；个别客户端会把 JSON 当字符串传，这里兼容一下，其余情况一律按空参数处理
     */
    static String argumentsOf(JsonNode input) {
        if (input == null || input.isNull()) {
            return "{}";
        }
        if (input.isObject()) {
            return JsonUtils.write(input);
        }
        if (input.isTextual()) {
            JsonNode parsed = JsonUtils.parse(input.asText());
            return parsed != null && parsed.isObject() ? JsonUtils.write(parsed) : "{}";
        }
        return "{}";
    }

    private static String toolUseId(String id) {
        return JsonUtils.isBlank(id) ? MISSING_TOOL_USE_ID : id.trim();
    }

    /**
     * Anthropic 图片块 → OpenAI image_url。base64 的转成 data URL，url 来源的直接使用
     */
    static JsonNode imagePart(JsonNode block) {
        JsonNode source = block.get("source");
        String url = "";
        if (source != null && source.isObject()) {
            String sourceType = JsonUtils.text(source, "type");
            if ("base64".equals(sourceType)) {
                String data = JsonUtils.text(source, "data");
                if (!JsonUtils.isBlank(data)) {
                    String mediaType = JsonUtils.text(source, "media_type");
                    url = "data:" + (JsonUtils.isBlank(mediaType) ? "application/octet-stream" : mediaType) + ";base64," + data;
                }
            } else if ("url".equals(sourceType)) {
                url = JsonUtils.text(source, "url");
            }
        }
        if (JsonUtils.isBlank(url)) {
            url = JsonUtils.text(block, "url");
        }
        if (JsonUtils.isBlank(url)) {
            return null;
        }
        ObjectNode part = JsonUtils.object();
        part.put("type", "image_url");
        part.putObject("image_url").put("url", url);
        return part;
    }

    /**
     * Anthropic 文档块 → OpenAI 内容块列表。文本类文档转成文本，base64 文档转成 file，
     * 无法转换的（例如 url 来源的文档）用占位文本提示模型
     */
    static List<JsonNode> documentParts(JsonNode block) {
        List<JsonNode> parts = new ArrayList<>();
        JsonNode source = block.get("source");
        String sourceType = source != null && source.isObject() ? JsonUtils.text(source, "type") : "";
        if ("text".equals(sourceType)) {
            String text = source.hasNonNull("data") ? source.get("data").asText() : JsonUtils.text(block, "content");
            if (JsonUtils.isBlank(text)) {
                text = JsonUtils.text(block, "text");
            }
            parts.add(textPart(JsonUtils.isBlank(text) ? UNSUPPORTED_DOCUMENT : text));
        } else if ("content".equals(sourceType)) {
            JsonNode inner = source.get("content");
            if (inner != null && inner.isArray()) {
                for (JsonNode item : inner) {
                    if (!item.isObject()) {
                        continue;
                    }
                    if ("image".equals(JsonUtils.text(item, "type"))) {
                        JsonNode image = imagePart(item);
                        if (image != null) {
                            parts.add(image);
                        }
                    } else {
                        String text = JsonUtils.text(item, "text");
                        if (!JsonUtils.isBlank(text)) {
                            parts.add(textPart(text));
                        }
                    }
                }
            }
        } else if ("base64".equals(sourceType)) {
            String data = JsonUtils.text(source, "data");
            if (JsonUtils.isBlank(data)) {
                parts.add(textPart(UNSUPPORTED_DOCUMENT));
            } else {
                String mediaType = JsonUtils.text(source, "media_type");
                if (JsonUtils.isBlank(mediaType)) {
                    mediaType = "application/octet-stream";
                }
                ObjectNode part = JsonUtils.object();
                part.put("type", "file");
                ObjectNode file = part.putObject("file");
                file.put("filename", documentFileName(block, mediaType));
                file.put("file_data", "data:" + mediaType + ";base64," + data);
                parts.add(part);
            }
        } else {
            parts.add(textPart(UNSUPPORTED_DOCUMENT));
        }
        return parts;
    }

    private static String documentFileName(JsonNode block, String mediaType) {
        String name = JsonUtils.text(block, "filename");
        if (JsonUtils.isBlank(name)) {
            name = JsonUtils.text(block, "title");
        }
        if (JsonUtils.isBlank(name)) {
            name = JsonUtils.text(block, "name");
        }
        if (JsonUtils.isBlank(name)) {
            name = "document";
        }
        String trimmed = name.trim();
        if (trimmed.contains(".")) {
            return trimmed;
        }
        String extension = fileExtension(mediaType);
        return extension.isEmpty() ? trimmed : trimmed + "." + extension;
    }

    private static String fileExtension(String mediaType) {
        switch (mediaType.toLowerCase(Locale.ROOT)) {
            case "application/pdf":
                return "pdf";
            case "text/plain":
                return "txt";
            case "text/csv":
                return "csv";
            case "text/markdown":
                return "md";
            case "text/x-python":
            case "text/python":
                return "py";
            case "application/json":
                return "json";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document":
                return "docx";
            case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet":
                return "xlsx";
            case "application/vnd.openxmlformats-officedocument.presentationml.presentation":
                return "pptx";
            case "application/msword":
                return "doc";
            case "application/vnd.ms-excel":
                return "xls";
            case "application/vnd.ms-powerpoint":
                return "ppt";
            default:
                return mediaType.startsWith("image/") ? mediaType.substring("image/".length()).replaceAll("[^a-z0-9]", "") : "";
        }
    }

    /**
     * 纯文本的内容块合并成一个字符串（兼容性最好），含图片或文件的保持数组形式
     */
    private static JsonNode contentOf(List<JsonNode> parts) {
        boolean allText = true;
        for (JsonNode part : parts) {
            if (!"text".equals(JsonUtils.text(part, "type"))) {
                allText = false;
                break;
            }
        }
        if (allText) {
            if (parts.size() == 1) {
                return TextNode.valueOf(JsonUtils.text(parts.get(0), "text"));
            }
            List<String> texts = new ArrayList<>(parts.size());
            for (JsonNode part : parts) {
                texts.add(JsonUtils.text(part, "text"));
            }
            return TextNode.valueOf(String.join("\n\n", texts));
        }
        ArrayNode content = JsonUtils.array();
        for (JsonNode part : parts) {
            content.add(part);
        }
        return content;
    }

    /**
     * Anthropic tools → OpenAI functions，返回 name → 转换后的工具。
     * Anthropic 的内置服务端工具（web_search 等）没有 input_schema，无法映射为 function calling，直接忽略
     */
    private static Map<String, JsonNode> convertTools(JsonNode tools, ObjectNode out) {
        Map<String, JsonNode> converted = new LinkedHashMap<>();
        if (tools == null || !tools.isArray()) {
            return converted;
        }
        ArrayNode outTools = JsonUtils.array();
        for (JsonNode tool : tools) {
            if (!tool.isObject()) {
                continue;
            }
            JsonNode schema = tool.get("input_schema");
            if (schema == null || schema.isNull()) {
                continue;
            }
            ObjectNode function = JsonUtils.object();
            function.put("name", JsonUtils.text(tool, "name"));
            if (tool.hasNonNull("description")) {
                function.put("description", JsonUtils.text(tool, "description"));
            }
            function.set("parameters", JsonSchemaNormalizer.normalize(schema));
            ObjectNode outTool = JsonUtils.object();
            outTool.put("type", "function");
            outTool.set("function", function);
            outTools.add(outTool);
            converted.put(JsonUtils.text(tool, "name"), outTool);
        }
        if (outTools.size() > 0) {
            out.set("tools", outTools);
        }
        return converted;
    }

    private static void convertToolChoice(JsonNode toolChoice, ObjectNode out, Map<String, JsonNode> tools) {
        if (toolChoice == null || toolChoice.isNull() || !toolChoice.isObject()) {
            return;
        }
        String type = JsonUtils.text(toolChoice, "type");
        if ("auto".equals(type)) {
            out.put("tool_choice", "auto");
        } else if ("any".equals(type)) {
            out.put("tool_choice", "required");
        } else if ("none".equals(type)) {
            out.put("tool_choice", "none");
        } else if ("tool".equals(type)) {
            String name = JsonUtils.text(toolChoice, "name");
            if (JsonUtils.isBlank(name)) {
                out.put("tool_choice", "none");
            } else {
                out.set("tool_choice", namedToolChoice(name));
            }
        } else if ("allowed_tools".equals(type)) {
            // 只保留允许的工具，再按 mode 决定是自动调用还是必须调用
            ArrayNode allowed = JsonUtils.array();
            for (JsonNode reference : toolChoice.path("tools")) {
                String name = JsonUtils.text(reference, "name");
                if (JsonUtils.isBlank(name)) {
                    name = JsonUtils.text(reference, "tool_name");
                }
                JsonNode tool = tools.get(name);
                if (tool != null) {
                    allowed.add(tool);
                }
            }
            if (allowed.size() == 0) {
                out.put("tool_choice", "none");
            } else {
                out.set("tools", allowed);
                out.put("tool_choice", "any".equals(JsonUtils.text(toolChoice, "mode")) ? "required" : "auto");
            }
        } else {
            // 无法识别的取值一律按 none 处理，避免意外放开工具调用
            out.put("tool_choice", "none");
        }
        if (toolChoice.path("disable_parallel_tool_use").asBoolean(false)) {
            out.put("parallel_tool_calls", false);
        }
    }

    private static ObjectNode namedToolChoice(String name) {
        ObjectNode choice = JsonUtils.object();
        choice.put("type", "function");
        choice.putObject("function").put("name", name);
        return choice;
    }

    private static void copyNumber(JsonNode from, ObjectNode to, String field) {
        JsonNode value = from.get(field);
        if (value != null && value.isNumber()) {
            to.set(field, value.deepCopy());
        }
    }

    private static ObjectNode textMessage(String role, String content) {
        ObjectNode message = JsonUtils.object();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    private static ObjectNode userContentMessage(List<JsonNode> parts) {
        ObjectNode message = JsonUtils.object();
        message.put("role", "user");
        ArrayNode content = JsonUtils.array();
        for (JsonNode part : parts) {
            content.add(part);
        }
        message.set("content", content);
        return message;
    }

    private static ObjectNode textPart(String text) {
        ObjectNode part = JsonUtils.object();
        part.put("type", "text");
        part.put("text", text);
        return part;
    }
}
