package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.util.JsonUtils;

/**
 * 工具调用参数（OpenAI 里是 JSON 字符串，Anthropic 里是对象）的解析与修复
 */
final class ToolArguments {

    private ToolArguments() {
    }

    /**
     * 把 function.arguments 解析成对象。空串视为空对象；参数被 ``` 代码块包裹时去掉包裹再解析。
     * 解析不出对象时返回 null（例如输出因达到 max_tokens 被截断）
     */
    static JsonNode parseObject(String arguments) {
        String text = stripCodeFences(arguments);
        if (JsonUtils.isBlank(text)) {
            return JsonUtils.object();
        }
        JsonNode parsed = JsonUtils.parse(text);
        return parsed != null && parsed.isObject() ? parsed : null;
    }

    /**
     * 去掉包裹在 JSON 外面的 Markdown 代码块（```json ... ```）
     */
    static String stripCodeFences(String arguments) {
        if (arguments == null) {
            return "";
        }
        String text = arguments.trim();
        if (!text.startsWith("```")) {
            return text;
        }
        int firstBreak = text.indexOf('\n');
        if (firstBreak < 0) {
            return text;
        }
        String body = text.substring(firstBreak + 1);
        int closing = body.lastIndexOf("```");
        if (closing >= 0) {
            body = body.substring(0, closing);
        }
        return body.trim();
    }
}
