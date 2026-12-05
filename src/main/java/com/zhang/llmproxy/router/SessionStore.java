package com.zhang.llmproxy.router;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话与上游的绑定关系（仅保存在内存中）。
 * 同一会话的请求优先发给绑定的上游，以提升上游 prompt cache 的命中；绑定在 TTL 内每次命中都会续期
 */
public class SessionStore {

    /**
     * 最多保留的绑定数量，超出后淘汰最久未使用的
     */
    private static final int MAX_ENTRIES = 10_000;

    private static final class Binding {
        private final String provider;
        private long expiresAtMillis;

        private Binding(String provider, long expiresAtMillis) {
            this.provider = provider;
            this.expiresAtMillis = expiresAtMillis;
        }
    }

    private final Map<String, Binding> bindings = Collections.synchronizedMap(
            new LinkedHashMap<String, Binding>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Binding> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    private volatile long ttlMillis = Duration.ofHours(1).toMillis();

    public void setTtl(Duration ttl) {
        this.ttlMillis = ttl == null ? Duration.ofHours(1).toMillis() : Math.max(1L, ttl.toMillis());
    }

    /**
     * 查找会话绑定的上游，未绑定或已过期返回 null
     */
    public String get(String key) {
        if (key == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        synchronized (bindings) {
            Binding binding = bindings.get(key);
            if (binding == null) {
                return null;
            }
            if (binding.expiresAtMillis < now) {
                bindings.remove(key);
                return null;
            }
            // 访问即续期，同时把它移到 LRU 队尾
            bindings.remove(key);
            binding.expiresAtMillis = now + ttlMillis;
            bindings.put(key, binding);
            return binding.provider;
        }
    }

    public void put(String key, String provider) {
        if (key == null || provider == null) {
            return;
        }
        synchronized (bindings) {
            bindings.remove(key);
            bindings.put(key, new Binding(provider, System.currentTimeMillis() + ttlMillis));
        }
    }

    public void remove(String key) {
        if (key != null) {
            bindings.remove(key);
        }
    }

    public int size() {
        return bindings.size();
    }
}
