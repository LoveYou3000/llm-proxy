package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhang.llmproxy.TestSupport;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonSchemaNormalizerTest {

    @Test
    void objectTypeGetsEmptyProperties() {
        JsonNode node = JsonSchemaNormalizer.normalize(TestSupport.json("{\"type\":\"object\"}"));
        assertEquals("object", node.get("type").asText());
        assertEquals(0, node.get("properties").size());
    }

    @Test
    void trueSubschemasBecomeEmptyObjectsButAdditionalPropertiesBooleansAreKept() {
        JsonNode node = JsonSchemaNormalizer.normalize(TestSupport.json(
                "{\"type\":\"object\",\"additionalProperties\":true,\"items\":true,\"properties\":{\"any\":true,\"closed\":false,"
                        + "\"nested\":{\"additionalProperties\":false}}}"));
        assertTrue(node.get("additionalProperties").isBoolean(), "结构化输出依赖 additionalProperties 的布尔值");
        assertTrue(node.get("additionalProperties").asBoolean());
        assertTrue(node.get("items").isObject());
        assertTrue(node.get("properties").get("any").isObject());
        assertTrue(node.get("properties").get("closed").isBoolean(), "false 表示拒绝一切，保留原样");
        assertFalse(node.get("properties").get("closed").asBoolean());
        assertTrue(node.get("properties").get("nested").get("additionalProperties").isBoolean());
    }

    @Test
    void booleanSchemaItselfIsNormalized() {
        JsonNode fromTrue = JsonSchemaNormalizer.normalize(TestSupport.json("true"));
        assertEquals("object", fromTrue.get("type").asText(), "工具参数一定是对象，空的 schema 补成对象类型");
        assertEquals(0, fromTrue.get("properties").size());
        assertFalse(JsonSchemaNormalizer.normalize(TestSupport.json("false")).asBoolean());
        assertEquals("object", JsonSchemaNormalizer.normalize(null).get("type").asText());
    }

    @Test
    void unicodePropertyEscapesAreRemoved() {
        JsonNode node = JsonSchemaNormalizer.normalize(TestSupport.json(
                "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\",\"pattern\":\"\\\\p{L}+\"},"
                        + "\"ok\":{\"type\":\"string\",\"pattern\":\"^[a-z]+$\"}}}"));
        assertFalse(node.get("properties").get("name").has("pattern"), "ECMAScript 正则不认识 \\p{...}");
        assertEquals("^[a-z]+$", node.get("properties").get("ok").get("pattern").asText());
    }

    @Test
    void patternPropertiesWithUnicodeEscapesAreDropped() {
        JsonNode node = JsonSchemaNormalizer.normalize(TestSupport.json(
                "{\"type\":\"object\",\"patternProperties\":{\"\\\\p{L}+\":{\"type\":\"string\"},\"^ok$\":true}}}"));
        assertFalse(node.get("patternProperties").has("\\p{L}+"));
        assertTrue(node.get("patternProperties").get("^ok$").isObject());
    }

    @Test
    void subschemasInsideCompositionKeywordsAreNormalized() {
        JsonNode node = JsonSchemaNormalizer.normalize(TestSupport.json(
                "{\"type\":\"object\",\"definitions\":{\"d\":{\"type\":\"object\"}},\"$defs\":{\"x\":true},"
                        + "\"allOf\":[{\"type\":\"object\"},true],\"anyOf\":[{\"items\":true}],\"oneOf\":[false],"
                        + "\"prefixItems\":[true],\"items\":{\"type\":\"object\"},\"not\":true,\"if\":true,\"then\":{\"type\":\"object\"},\"else\":true,"
                        + "\"contains\":{\"type\":\"object\"},\"propertyNames\":{\"type\":\"object\"}}"));
        assertEquals(0, node.get("definitions").get("d").get("properties").size());
        assertTrue(node.get("$defs").get("x").isObject());
        assertEquals(0, node.get("allOf").get(0).get("properties").size());
        assertTrue(node.get("allOf").get(1).isObject());
        assertTrue(node.get("anyOf").get(0).get("items").isObject());
        assertFalse(node.get("oneOf").get(0).asBoolean());
        assertTrue(node.get("prefixItems").get(0).isObject());
        assertEquals(0, node.get("items").get("properties").size());
        assertTrue(node.get("not").isObject());
        assertTrue(node.get("if").isObject());
        assertEquals(0, node.get("then").get("properties").size());
        assertTrue(node.get("else").isObject());
        assertEquals(0, node.get("contains").get("properties").size());
        assertEquals(0, node.get("propertyNames").get("properties").size());
    }

    @Test
    void inputIsNeverMutated() {
        JsonNode input = TestSupport.json("{\"type\":\"object\",\"items\":true}");
        JsonSchemaNormalizer.normalize(input);
        assertFalse(input.has("properties"));
        assertTrue(input.get("items").isBoolean());
    }
}
