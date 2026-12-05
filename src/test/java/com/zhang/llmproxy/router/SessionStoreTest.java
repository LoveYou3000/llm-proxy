package com.zhang.llmproxy.router;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SessionStoreTest {

    @Test
    void returnsTheBoundProvider() {
        SessionStore store = new SessionStore();
        store.put("s1", "a");
        assertEquals("a", store.get("s1"));
        assertNull(store.get("s2"));
        assertNull(store.get(null));
    }

    @Test
    void bindingExpiresAfterTtlAndIsRenewedOnAccess() {
        SessionStore store = new SessionStore();
        store.setTtl(Duration.ofMillis(120));
        store.put("s1", "a");
        sleep(70);
        assertEquals("a", store.get("s1"), "命中应续期");
        sleep(70);
        assertEquals("a", store.get("s1"), "距上次命中才过 70ms，应仍然有效");
        sleep(150);
        assertNull(store.get("s1"), "超过 TTL 未访问，应过期");
    }

    @Test
    void removeDropsTheBinding() {
        SessionStore store = new SessionStore();
        store.put("s1", "a");
        store.remove("s1");
        assertNull(store.get("s1"));
        assertEquals(0, store.size());
    }

    @Test
    void rebindingMovesTheSessionToTheNewProvider() {
        SessionStore store = new SessionStore();
        store.put("s1", "a");
        store.put("s1", "b");
        assertEquals("b", store.get("s1"));
        assertEquals(1, store.size());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
