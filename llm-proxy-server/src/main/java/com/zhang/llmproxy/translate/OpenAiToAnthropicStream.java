package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.util.JsonUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI Chat Completions 流式响应 → Anthropic Messages 流式响应。
 * 有状态的转换器，每个流式请求新建一个实例。
 * <p>
 * Anthropic 要求内容块严格顺序出现（一个块 stop 之后才能 start 下一个），而 OpenAI 的 chunk 里
 * 文本、推理、工具调用可能交替出现，所以这里跟踪当前打开的块，类型切换时先关再开。
 * 工具调用的参数在工具块结束时一次性下发：参数必须攒齐才能判断是否完整
 */
public final class OpenAiToAnthropicStream {

    private final String requestModel;
    private final boolean rewriteModel;
    private final List<String> out = new ArrayList<>();

    private String messageId = "";
    private String model = "";
    private boolean messageStarted;
    private int nextIndex;
    private int textBlockIndex = -1;
    private int thinkingBlockIndex = -1;
    private final Map<Integer, ToolCall> toolCalls = new LinkedHashMap<>();
    private ToolCall openTool;
    private String finishReason = "";
    private JsonNode usage;
    private boolean finished;

    public OpenAiToAnthropicStream(String requestModel, boolean rewriteModel) {
        this.requestModel = requestModel;
        this.rewriteModel = rewriteModel;
    }

    /**
     * 处理一个上游 chunk，返回需要写给客户端的 SSE 帧
     */
    public List<String> onChunk(JsonNode chunk) {
        out.clear();
        if (finished || chunk == null || !chunk.isObject()) {
            return new ArrayList<>(out);
        }
        if (JsonUtils.isBlank(messageId)) {
            messageId = JsonUtils.text(chunk, "id");
        }
        if (JsonUtils.isBlank(model)) {
            model = JsonUtils.text(chunk, "model");
        }
        JsonNode usageNode = chunk.get("usage");
        if (usageNode != null && usageNode.isObject()) {
            usage = usageNode;
        }
        JsonNode choice = chunk.path("choices").path(0);
        JsonNode finish = choice.get("finish_reason");
        if (finish != null && finish.isTextual() && !finish.asText().isEmpty()) {
            finishReason = finish.asText();
        }
        JsonNode delta = choice.get("delta");
        if (delta != null && delta.isObject()) {
            for (String reasoning : ReasoningTexts.of(delta)) {
                emitThinking(reasoning);
            }
            emitContent(delta.get("content"));
            JsonNode toolCallsDelta = delta.get("tool_calls");
            if (toolCallsDelta != null && toolCallsDelta.isArray()) {
                int position = 0;
                for (JsonNode toolCall : toolCallsDelta) {
                    acceptToolCall(toolCall, position);
                    position++;
                }
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * 上游的流已经结束：关闭所有打开的块，下发 message_delta 与 message_stop
     */
    public List<String> finish() {
        out.clear();
        finishInternal();
        return new ArrayList<>(out);
    }

    /**
     * 上游没有按流式返回，而是给了一个完整的 chat.completion：把它展开成一次完整的 Anthropic 流
     */
    public List<String> fromCompleteMessage(JsonNode complete) {
        out.clear();
        messageId = JsonUtils.text(complete, "id");
        model = JsonUtils.text(complete, "model");
        usage = complete.get("usage");
        JsonNode choice = complete.path("choices").path(0);
        finishReason = JsonUtils.text(choice, "finish_reason");
        JsonNode message = choice.path("message");
        if (message.isObject()) {
            for (String reasoning : ReasoningTexts.of(message)) {
                emitThinking(reasoning);
            }
            emitContent(message.get("content"));
            JsonNode toolCallsArray = message.get("tool_calls");
            if (toolCallsArray != null && toolCallsArray.isArray()) {
                int index = 0;
                for (JsonNode toolCall : toolCallsArray) {
                    ObjectNode function = JsonUtils.object();
                    function.put("name", JsonUtils.text(toolCall.path("function"), "name"));
                    function.put("arguments", JsonUtils.text(toolCall.path("function"), "arguments"));
                    ObjectNode delta = JsonUtils.object();
                    delta.put("index", index);
                    delta.put("id", JsonUtils.text(toolCall, "id"));
                    delta.set("function", function);
                    acceptToolCall(delta, index);
                    index++;
                }
            }
        }
        finishInternal();
        return new ArrayList<>(out);
    }

    /**
     * 流中途出错：下发 error 事件。Anthropic 规范里 error 事件之后不再有 message_stop
     */
    public List<String> error(String message) {
        out.clear();
        finished = true;
        ObjectNode frame = JsonUtils.object();
        frame.put("type", "error");
        frame.putObject("error").put("type", "api_error").put("message", message);
        out.add(frame("error", frame));
        return new ArrayList<>(out);
    }

    private void finishInternal() {
        startMessage();
        closeTextBlock();
        closeThinkingBlock();
        finalizeOpenTool();
        boolean anyToolStarted = false;
        boolean argumentsValid = true;
        for (ToolCall call : toolCalls.values()) {
            if (!call.started) {
                if (JsonUtils.isBlank(call.id) && JsonUtils.isBlank(call.name) && call.arguments.length() == 0) {
                    continue;
                }
                // 上游自始至终没有给出工具名：合成一个，避免整个工具调用丢失
                if (JsonUtils.isBlank(call.name)) {
                    call.name = "tool_" + call.index;
                }
                startTool(call);
                finalizeOpenTool();
            }
            anyToolStarted = true;
            if (ToolArguments.parseObject(call.arguments.toString()) == null) {
                argumentsValid = false;
            }
        }
        String stopReason = OpenAiToAnthropicResponse.stopReason(finishReason, anyToolStarted, argumentsValid);

        ObjectNode frame = JsonUtils.object();
        frame.put("type", "message_delta");
        ObjectNode delta = frame.putObject("delta");
        delta.put("stop_reason", stopReason);
        delta.putNull("stop_sequence");
        frame.set("usage", TokenUsage.fromOpenAi(usage).toAnthropic());
        out.add(frame("message_delta", frame));
        out.add(frame("message_stop", JsonUtils.object().put("type", "message_stop")));
        finished = true;
    }

    private void emitThinking(String text) {
        if (JsonUtils.isBlank(text) && thinkingBlockIndex < 0) {
            return;
        }
        startMessage();
        if (openTool != null) {
            finalizeOpenTool();
        }
        if (thinkingBlockIndex < 0) {
            closeTextBlock();
            thinkingBlockIndex = nextIndex++;
            ObjectNode block = JsonUtils.object();
            block.put("type", "thinking");
            block.put("thinking", "");
            out.add(blockStart(thinkingBlockIndex, block));
        }
        ObjectNode delta = JsonUtils.object();
        delta.put("type", "thinking_delta");
        delta.put("thinking", text);
        out.add(blockDelta(thinkingBlockIndex, delta));
    }

    private void emitContent(JsonNode content) {
        if (content == null || content.isNull()) {
            return;
        }
        if (content.isTextual()) {
            emitText(content.asText());
            return;
        }
        if (!content.isArray()) {
            return;
        }
        for (JsonNode part : content) {
            if (part.isTextual()) {
                emitText(part.asText());
            } else if (part.isObject()) {
                String type = JsonUtils.text(part, "type");
                if ("text".equals(type)) {
                    emitText(JsonUtils.text(part, "text"));
                } else if ("thinking".equals(type) || "reasoning".equals(type)) {
                    emitThinking(ReasoningTexts.first(part));
                }
            }
        }
    }

    private void emitText(String text) {
        if (text.isEmpty()) {
            return;
        }
        startMessage();
        if (openTool != null) {
            finalizeOpenTool();
        }
        if (textBlockIndex < 0) {
            closeThinkingBlock();
            textBlockIndex = nextIndex++;
            ObjectNode block = JsonUtils.object();
            block.put("type", "text");
            block.put("text", "");
            out.add(blockStart(textBlockIndex, block));
        }
        ObjectNode delta = JsonUtils.object();
        delta.put("type", "text_delta");
        delta.put("text", text);
        out.add(blockDelta(textBlockIndex, delta));
    }

    private void acceptToolCall(JsonNode toolCall, int position) {
        int index = toolCall.path("index").asInt(position);
        ToolCall call = toolCalls.get(index);
        if (call == null) {
            call = new ToolCall(index);
            toolCalls.put(index, call);
        }
        String id = JsonUtils.text(toolCall, "id");
        if (!JsonUtils.isBlank(id) && JsonUtils.isBlank(call.id)) {
            call.id = id;
        }
        JsonNode function = toolCall.get("function");
        if (function != null && function.isObject()) {
            String name = JsonUtils.text(function, "name");
            if (!JsonUtils.isBlank(name) && JsonUtils.isBlank(call.name)) {
                call.name = name;
            }
            JsonNode arguments = function.get("arguments");
            if (arguments != null && arguments.isTextual()) {
                call.arguments.append(arguments.asText());
            }
        }
        // content_block_start 里要带上 id 和 name，所以等两者都到齐再开块；参数在此之前先攒着
        if (!call.started && !JsonUtils.isBlank(call.id) && !JsonUtils.isBlank(call.name)) {
            startTool(call);
        }
    }

    private void startTool(ToolCall call) {
        startMessage();
        closeTextBlock();
        closeThinkingBlock();
        if (openTool != null) {
            finalizeOpenTool();
        }
        call.started = true;
        call.blockIndex = nextIndex++;
        openTool = call;
        ObjectNode block = JsonUtils.object();
        block.put("type", "tool_use");
        block.put("id", OpenAiToAnthropicResponse.randomId("toolu_", call.id));
        block.put("name", call.name);
        block.set("input", JsonUtils.object());
        out.add(blockStart(call.blockIndex, block));
    }

    private void finalizeOpenTool() {
        ToolCall call = openTool;
        if (call == null) {
            return;
        }
        openTool = null;
        String arguments = ToolArguments.stripCodeFences(call.arguments.toString());
        if (!arguments.isEmpty()) {
            ObjectNode delta = JsonUtils.object();
            delta.put("type", "input_json_delta");
            delta.put("partial_json", arguments);
            out.add(blockDelta(call.blockIndex, delta));
        }
        out.add(blockStop(call.blockIndex));
    }

    private void closeTextBlock() {
        if (textBlockIndex >= 0) {
            out.add(blockStop(textBlockIndex));
            textBlockIndex = -1;
        }
    }

    private void closeThinkingBlock() {
        if (thinkingBlockIndex >= 0) {
            out.add(blockStop(thinkingBlockIndex));
            thinkingBlockIndex = -1;
        }
    }

    private void startMessage() {
        if (messageStarted) {
            return;
        }
        messageStarted = true;
        ObjectNode message = JsonUtils.object();
        message.put("id", OpenAiToAnthropicResponse.randomId("msg_", messageId));
        message.put("type", "message");
        message.put("role", "assistant");
        message.put("model", OpenAiToAnthropicResponse.resolveModel(model, requestModel, rewriteModel));
        message.set("content", JsonUtils.array());
        message.putNull("stop_reason");
        message.putNull("stop_sequence");
        message.putObject("usage").put("input_tokens", 0).put("output_tokens", 0)
                .put("cache_creation_input_tokens", 0).put("cache_read_input_tokens", 0);
        ObjectNode frame = JsonUtils.object();
        frame.put("type", "message_start");
        frame.set("message", message);
        out.add(frame("message_start", frame));
        // 官方接口在 message_start 之后会跟一个 ping，这里保持一致
        out.add(frame("ping", JsonUtils.object().put("type", "ping")));
    }

    private String blockStart(int index, JsonNode contentBlock) {
        ObjectNode frame = JsonUtils.object();
        frame.put("type", "content_block_start");
        frame.put("index", index);
        frame.set("content_block", contentBlock);
        return frame("content_block_start", frame);
    }

    private String blockDelta(int index, JsonNode delta) {
        ObjectNode frame = JsonUtils.object();
        frame.put("type", "content_block_delta");
        frame.put("index", index);
        frame.set("delta", delta);
        return frame("content_block_delta", frame);
    }

    private String blockStop(int index) {
        ObjectNode frame = JsonUtils.object();
        frame.put("type", "content_block_stop");
        frame.put("index", index);
        return frame("content_block_stop", frame);
    }

    private static String frame(String event, JsonNode data) {
        return "event: " + event + "\ndata: " + JsonUtils.write(data) + "\n\n";
    }

    private static final class ToolCall {
        private final int index;
        private final StringBuilder arguments = new StringBuilder();
        private String id = "";
        private String name = "";
        private boolean started;
        private int blockIndex = -1;

        private ToolCall(int index) {
            this.index = index;
        }
    }
}
