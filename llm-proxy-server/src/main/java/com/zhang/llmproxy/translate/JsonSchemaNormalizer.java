package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.util.JsonUtils;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 把 Anthropic 工具的 input_schema 整理成 OpenAI function calling 能接受的 parameters：
 * <ul>
 *     <li>type 为 object 但缺 properties 的补上空 properties</li>
 *     <li>值为布尔值的子模式 true 改写成空对象 {}（additionalProperties 的布尔值保持不变，结构化输出依赖它）</li>
 *     <li>pattern 里含 \p{...} 这类 Unicode 属性转义的直接去掉 pattern —— OpenAI 的校验器使用 ECMAScript 正则，不认识这种写法</li>
 * </ul>
 */
public final class JsonSchemaNormalizer {

    private static final String[] MAP_KEYWORDS = {"definitions", "$defs", "properties", "patternProperties"};
    private static final String[] SCHEMA_KEYWORDS = {"items", "additionalItems", "not", "if", "then", "else",
            "contains", "propertyNames", "additionalProperties", "unevaluatedProperties", "unevaluatedItems"};
    private static final String[] ARRAY_KEYWORDS = {"allOf", "anyOf", "oneOf", "prefixItems"};

    private JsonSchemaNormalizer() {
    }

    /**
     * 返回规范化后的新对象，不修改入参
     */
    public static JsonNode normalize(JsonNode schema) {
        if (schema == null || schema.isNull()) {
            return emptyObjectSchema();
        }
        JsonNode normalized = normalizeValue(schema.deepCopy());
        // 工具参数一定是对象；空的参数 schema 明确写成对象类型，部分上游要求必须带 type
        return normalized.isObject() && normalized.size() == 0 ? emptyObjectSchema() : normalized;
    }

    private static ObjectNode emptyObjectSchema() {
        ObjectNode schema = JsonUtils.object();
        schema.put("type", "object");
        schema.set("properties", JsonUtils.object());
        return schema;
    }

    private static JsonNode normalizeValue(JsonNode node) {
        if (node.isBoolean()) {
            return node.booleanValue() ? JsonUtils.object() : node;
        }
        if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                ((ArrayNode) node).set(i, normalizeValue(node.get(i)));
            }
            return node;
        }
        if (!node.isObject()) {
            return node;
        }
        ObjectNode object = (ObjectNode) node;
        JsonNode type = object.get("type");
        if (type != null && type.isTextual() && "object".equals(type.asText()) && !object.has("properties")) {
            object.set("properties", JsonUtils.object());
        }
        JsonNode pattern = object.get("pattern");
        if (pattern != null && pattern.isTextual() && hasUnicodePropertyEscape(pattern.asText())) {
            object.remove("pattern");
        }
        for (String keyword : MAP_KEYWORDS) {
            JsonNode map = object.get(keyword);
            if (map == null || !map.isObject()) {
                continue;
            }
            ObjectNode mapObject = (ObjectNode) map;
            List<String> names = new ArrayList<>();
            Iterator<String> fieldNames = mapObject.fieldNames();
            while (fieldNames.hasNext()) {
                names.add(fieldNames.next());
            }
            for (String name : names) {
                if ("patternProperties".equals(keyword) && hasUnicodePropertyEscape(name)) {
                    mapObject.remove(name);
                    continue;
                }
                mapObject.set(name, normalizeValue(mapObject.get(name)));
            }
        }
        for (String keyword : SCHEMA_KEYWORDS) {
            JsonNode value = object.get(keyword);
            if (value == null) {
                continue;
            }
            if (value.isBoolean()) {
                if (!"additionalProperties".equals(keyword) && value.booleanValue()) {
                    object.set(keyword, JsonUtils.object());
                }
            } else {
                object.set(keyword, normalizeValue(value));
            }
        }
        for (String keyword : ARRAY_KEYWORDS) {
            JsonNode value = object.get(keyword);
            if (value != null) {
                object.set(keyword, normalizeValue(value));
            }
        }
        return object;
    }

    static boolean hasUnicodePropertyEscape(String regex) {
        return regex.contains("\\p{") || regex.contains("\\P{");
    }
}
