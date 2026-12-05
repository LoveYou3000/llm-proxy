package com.zhang.llmproxy.router;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 上游熔断状态。连续失败达到阈值后进入冷却期，冷却期内新请求优先选择其它上游；
 * 冷却到期后自动放行，成功一次即恢复
 */
public class CircuitState {

    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile long openUntilMillis;

    /**
     * 当前是否可以接收新请求
     */
    public boolean isAvailable(long nowMillis) {
        return nowMillis >= openUntilMillis;
    }

    public long getOpenUntilMillis() {
        return openUntilMillis;
    }

    public void recordSuccess() {
        consecutiveFailures.set(0);
        openUntilMillis = 0L;
    }

    /**
     * 记录一次失败；连续失败次数达到 minFailures 时打开熔断
     */
    public void recordFailure(long nowMillis, long cooldownMillis, int minFailures) {
        if (consecutiveFailures.incrementAndGet() >= minFailures) {
            openUntilMillis = nowMillis + cooldownMillis;
        }
    }
}
