package com.zhang.llmproxy.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * JSON 工具类。转换逻辑全部基于 Jackson 树模型，便于在保留未知字段的同时做局部改写
 */
public final class JsonUtils {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonUtils() {
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    public static ArrayNode array() {
        return MAPPER.createArrayNode();
    }

    /**
     * 解析 JSON，内容非法时返回 null
     */
    public static JsonNode parse(String text) {
        if (text == null) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(text);
            return node == null || node.isMissingNode() ? null : node;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 解析 JSON，内容非法时抛出 IllegalArgumentException
     */
    public static JsonNode parseStrict(String text) {
        JsonNode node = parse(text);
        if (node == null) {
            throw new IllegalArgumentException("内容不是合法的 JSON");
        }
        return node;
    }

    public static JsonNode parse(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(bytes);
            return node == null || node.isMissingNode() ? null : node;
        } catch (IOException e) {
            return null;
        }
    }

    public static JsonNode parse(InputStream in) throws IOException {
        JsonNode node = MAPPER.readTree(in);
        return node == null || node.isMissingNode() ? null : node;
    }

    /**
     * 序列化为紧凑的 JSON 字符串
     */
    public static String write(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] writeBytes(JsonNode node) {
        return write(node).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 读取字符串字段，字段不存在或不是字符串时返回空串
     */
    public static String text(JsonNode node, String field) {
        if (node == null) {
            return "";
        }
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : "";
    }

    /**
     * 字段存在且为非空白字符串
     */
    public static boolean hasText(JsonNode node, String field) {
        return !isBlank(text(node, field));
    }

    public static boolean isBlank(String text) {
        if (text == null) {
            return true;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isWhitespace(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 截断过长的文本，用于日志和错误信息
     */
    public static String truncate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String squeezed = text.trim().replaceAll("\\s+", " ");
        return squeezed.length() <= maxLength ? squeezed : squeezed.substring(0, maxLength) + "...(truncated)";
    }
}
