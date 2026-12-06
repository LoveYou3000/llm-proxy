package com.zhang.llmproxy.upstream;

import com.zhang.llmproxy.router.CircuitState;
import com.zhang.llmproxy.router.ProviderTarget;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 上游请求头的构造规则：这是插件 onUpstreamRequest 钩子直接操作的契约
 */
class UpstreamClientTest {

    @Test
    void upstreamHeadersAreCaseInsensitiveAndConfigWins() {
        ProviderTarget target = new ProviderTarget("p", "http://x.test/v1/chat/completions", "key-default",
                Collections.singletonMap("authorization", "Bearer key-override"), 1, 10_000, 300_000,
                false, false, null, "max_tokens", new CircuitState(), new AtomicInteger());

        Map<String, String> stream = new UpstreamClient().upstreamHeaders(target, true);

        assertEquals("text/event-stream", stream.get("accept"), "流式请求的 Accept");
        assertEquals("Bearer key-override", stream.get("AUTHORIZATION"), "headers 配置覆盖默认凭证，键大小写不敏感");
        assertEquals("application/json; charset=UTF-8", stream.get("Content-Type"));

        Map<String, String> plain = new UpstreamClient().upstreamHeaders(target, false);
        assertEquals("application/json", plain.get("accept"), "非流式请求的 Accept");
    }
}
