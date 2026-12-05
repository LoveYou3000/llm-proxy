package com.zhang.llmproxy.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.common.ClientFormat;
import com.zhang.llmproxy.util.JsonUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 会话标识推导。同一个会话的多次请求应推导出相同的 key，才能一直路由到同一上游。
 * 识别顺序：
 * <ol>
 *     <li>请求头 X-Session-Id</li>
 *     <li>Anthropic 请求的 metadata.user_id</li>
 *     <li>首条 user 消息的内容哈希：同一会话的历史消息会被反复重发，首条消息保持不变</li>
 * </ol>
 */
public final class SessionKeys {

    public static final String HEADER = "X-Session-Id";

    private SessionKeys() {
    }

    public static String resolve(String headerSessionId, JsonNode body, ClientFormat format) {
        if (!JsonUtils.isBlank(headerSessionId)) {
            return "header:" + headerSessionId.trim();
        }
        if (format == ClientFormat.ANTHROPIC && body != null) {
            String userId = JsonUtils.text(body.path("metadata"), "user_id");
            if (!JsonUtils.isBlank(userId)) {
                return "user:" + userId.trim();
            }
        }
        String fingerprint = firstUserMessageFingerprint(body);
        return fingerprint == null ? null : "msg:" + fingerprint;
    }

    /**
     * 计算首条 user 消息的指纹。只取文本内容以及其它内容块的类型和规模，不哈希图片、文件的完整数据
     */
    static String firstUserMessageFingerprint(JsonNode body) {
        if (body == null) {
            return null;
        }
        JsonNode messages = body.get("messages");
        if (messages == null || !messages.isArray()) {
            return null;
        }
        for (JsonNode message : messages) {
            if (message == null || !"user".equals(JsonUtils.text(message, "role"))) {
                continue;
            }
            JsonNode content = message.get("content");
            if (content == null || content.isNull()) {
                return null;
            }
            StringBuilder canonical = new StringBuilder();
            if (content.isTextual()) {
                canonical.append("text:").append(content.asText());
            } else if (content.isArray()) {
                for (JsonNode block : content) {
                    appendBlock(canonical, block);
                }
            }
            return sha256Hex(canonical.toString());
        }
        return null;
    }

    private static void appendBlock(StringBuilder canonical, JsonNode block) {
        if (block.isTextual()) {
            canonical.append("text:").append(block.asText()).append('\n');
            return;
        }
        if (!block.isObject()) {
            return;
        }
        String type = JsonUtils.text(block, "type");
        canonical.append(type).append(':');
        if ("text".equals(type)) {
            canonical.append(JsonUtils.text(block, "text"));
        } else {
            JsonNode source = block.get("source");
            if (source != null && source.isObject()) {
                canonical.append(JsonUtils.text(source, "type")).append(':')
                        .append(JsonUtils.text(source, "media_type")).append(':')
                        .append(JsonUtils.text(source, "data").length()).append(':')
                        .append(JsonUtils.text(source, "url"));
            }
            canonical.append(':').append(block.toString().length());
        }
        canonical.append('\n');
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
