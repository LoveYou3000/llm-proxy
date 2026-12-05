package com.zhang.llmproxy.translate;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhang.llmproxy.TestSupport;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TokenEstimatorTest {

    @Test
    void asciiIsRoughlyFourCharsPerToken() {
        assertEquals(3, TokenEstimator.estimateText("hello world"), "11 个非空白字符向上取整为 3");
        assertEquals(0, TokenEstimator.estimateText("   "));
        assertEquals(0, TokenEstimator.estimateText(null));
    }

    @Test
    void ideographsCountAsOneTokenEach() {
        assertEquals(4, TokenEstimator.estimateText("你好世界"));
        assertEquals(3, TokenEstimator.estimateText("日本語"));
        assertEquals(2, TokenEstimator.estimateText("한국"));
        assertEquals(4, TokenEstimator.estimateText("你好 world"), "混合文本：2 个汉字 + 5 个字母约 2 个 token");
    }

    @Test
    void systemMessagesAndToolsAreAllCounted() {
        ObjectNode request = (ObjectNode) TestSupport.json("{\"model\":\"m\",\"system\":\"you are helpful\","
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hello\"},{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"abc\"}]}],"
                + "\"tools\":[{\"name\":\"get_weather\",\"description\":\"Get weather\",\"input_schema\":{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}}]}");
        long expected = TokenEstimator.estimateText("you are helpful") + TokenEstimator.estimateText("hello") + TokenEstimator.estimateText("abc")
                + TokenEstimator.estimateText("get_weather") + TokenEstimator.estimateText("Get weather")
                + TokenEstimator.estimateText(TestSupport.json("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}").toString());
        assertEquals(expected, TokenEstimator.estimate(request));
        assertTrue(expected > 0);
    }

    @Test
    void imagesAndBinaryDocumentsUseFixedEstimates() {
        ObjectNode request = (ObjectNode) TestSupport.json("{\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"image\",\"source\":{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":\"AAAA\"}},"
                + "{\"type\":\"document\",\"source\":{\"type\":\"base64\",\"media_type\":\"application/pdf\",\"data\":\"BBBB\"}},"
                + "{\"type\":\"document\",\"source\":{\"type\":\"text\",\"media_type\":\"text/plain\"},\"content\":\"hello\"}"
                + "]}]}");
        assertEquals(1600 + 2000 + TokenEstimator.estimateText("hello"), TokenEstimator.estimate(request));
    }

    @Test
    void toolCallsAndEmptyRequests() {
        ObjectNode request = (ObjectNode) TestSupport.json("{\"messages\":["
                + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"name\":\"read\",\"input\":{\"path\":\"a.txt\"}}]},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"content\":\"done\"}]}]}");
        assertTrue(TokenEstimator.estimate(request) > 0);
        assertEquals(0, TokenEstimator.estimate(null));
        assertEquals(0, TokenEstimator.estimate(TestSupport.json("[]")));
    }
}
