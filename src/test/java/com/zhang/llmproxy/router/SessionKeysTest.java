package com.zhang.llmproxy.router;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.common.ClientFormat;
import com.zhang.llmproxy.util.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionKeysTest {

    @Test
    void headerTakesPrecedenceOverEverythingElse() {
        ObjectNode body = body("first message");
        assertEquals("header:abc", SessionKeys.resolve(" abc ", body, ClientFormat.OPENAI));
        assertEquals("header:abc", SessionKeys.resolve("abc", body, ClientFormat.ANTHROPIC));
    }

    @Test
    void anthropicUserIdIsUsedBeforeTheMessageHash() {
        ObjectNode body = body("first message");
        body.putObject("metadata").put("user_id", "user-1_session-9");
        assertEquals("user:user-1_session-9", SessionKeys.resolve(null, body, ClientFormat.ANTHROPIC));
    }

    @Test
    void openAiRequestsFallBackToTheFirstUserMessage() {
        ObjectNode body = body("first message");
        body.putObject("metadata").put("user_id", "ignored-for-openai");
        String key = SessionKeys.resolve(null, body, ClientFormat.OPENAI);
        assertTrue(key.startsWith("msg:"));
    }

    @Test
    void sameFirstMessageGivesTheSameKeyAcrossTurns() {
        ObjectNode turn1 = body("hello, write a poem");
        ObjectNode turn2 = body("hello, write a poem");
        ArrayNode messages = (ArrayNode) turn2.get("messages");
        messages.addObject().put("role", "assistant").put("content", "Sure! Here is a poem:");
        messages.addObject().put("role", "user").put("content", "make it longer");
        assertEquals(SessionKeys.resolve(null, turn1, ClientFormat.OPENAI),
                SessionKeys.resolve(null, turn2, ClientFormat.OPENAI));
    }

    @Test
    void differentFirstMessagesGiveDifferentKeys() {
        String key1 = SessionKeys.resolve(null, body("hello"), ClientFormat.OPENAI);
        String key2 = SessionKeys.resolve(null, body("goodbye"), ClientFormat.OPENAI);
        assertNotEquals(key1, key2);
    }

    @Test
    void imageDataSizeIsPartOfTheFingerprintButNotTheBinaryPayload() {
        ObjectNode small = JsonUtils.object();
        ArrayNode content = small.putArray("messages").addObject().put("role", "user").putArray("content");
        content.addObject().put("type", "text").put("text", "look at this");
        content.addObject().put("type", "image").putObject("source")
                .put("type", "base64").put("media_type", "image/png").put("data", "AAAA");
        String keySmall = SessionKeys.resolve(null, small, ClientFormat.OPENAI);

        ObjectNode same = small.deepCopy();
        ((ObjectNode) same.get("messages").get(0).get("content").get(1).get("source")).put("data", "BBBB");
        assertEquals(keySmall, SessionKeys.resolve(null, same, ClientFormat.OPENAI), "大小相同的图片不应改变会话");

        ObjectNode big = small.deepCopy();
        ((ObjectNode) big.get("messages").get(0).get("content").get(1).get("source")).put("data", "AAAAAAAAAA");
        assertNotEquals(keySmall, SessionKeys.resolve(null, big, ClientFormat.OPENAI));
    }

    @Test
    void noUserMessageMeansNoSession() {
        ObjectNode body = JsonUtils.object();
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "assistant").put("content", "hi");
        assertNull(SessionKeys.resolve(null, body, ClientFormat.OPENAI));
        assertNull(SessionKeys.resolve(null, null, ClientFormat.OPENAI));
    }

    private static ObjectNode body(String firstUserText) {
        ObjectNode body = JsonUtils.object();
        body.putArray("messages").addObject().put("role", "user").put("content", firstUserText);
        return body;
    }
}
