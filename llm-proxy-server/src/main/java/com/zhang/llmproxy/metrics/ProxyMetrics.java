package com.zhang.llmproxy.metrics;

import com.zhang.llmproxy.router.ProviderTarget;
import com.zhang.llmproxy.router.SessionStore;
import com.zhang.llmproxy.router.UpstreamFailure;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Prometheus 指标，通过 /actuator/prometheus 暴露。
 * 指标名在 Prometheus 中会把点换成下划线，计数器会追加 _total，例如 llm_proxy_requests_total。
 * 标签只使用取值范围可控的维度：模型名限定为配置里出现过的名字（未匹配到记为 unknown），
 * 上游名限定为配置里的上游，客户端 API Key 不进入标签
 */
@Slf4j
@Component
public class ProxyMetrics {

    /**
     * 标签缺省值
     */
    public static final String NONE = "-";

    /**
     * 请求的模型不在配置中时使用的标签值
     */
    public static final String UNKNOWN_MODEL = "unknown";

    public static final String OUTCOME_SUCCESS = "success";
    public static final String OUTCOME_ERROR = "error";
    public static final String OUTCOME_CLIENT_ABORTED = "client_aborted";
    public static final String OUTCOME_RETRYABLE_FAILURE = "retryable_failure";
    public static final String OUTCOME_FAILURE = "failure";

    private static final String TAG_API = "api";
    private static final String TAG_MODEL = "model";
    private static final String TAG_PROVIDER = "provider";
    private static final String TAG_UPSTREAM_MODEL = "upstream_model";
    private static final String TAG_STREAM = "stream";
    private static final String TAG_OUTCOME = "outcome";
    private static final String TAG_STATUS = "status";
    private static final String TAG_REASON = "reason";
    private static final String TAG_TYPE = "type";

    @Autowired
    private MeterRegistry registry;

    private final Map<String, List<Meter>> providerMeters = new ConcurrentHashMap<>();
    private final AtomicBoolean sessionGaugeRegistered = new AtomicBoolean(false);

    /**
     * 让上游相关的 Gauge 与当前配置保持一致：新出现的上游注册，已移除的上游注销
     */
    public void syncProviders(Map<String, ProviderTarget> providers, SessionStore sessionStore) {
        if (registry == null) {
            return;
        }
        if (sessionGaugeRegistered.compareAndSet(false, true)) {
            Gauge.builder("llm.proxy.sessions", sessionStore, SessionStore::size)
                    .description("当前保存的会话粘性绑定数量")
                    .register(registry);
        }
        for (final ProviderTarget provider : providers.values()) {
            providerMeters.computeIfAbsent(provider.getName(), name -> {
                Gauge available = Gauge.builder("llm.proxy.upstream.available", provider.getCircuit(),
                        circuit -> circuit.isAvailable(System.currentTimeMillis()) ? 1 : 0)
                        .tag(TAG_PROVIDER, name)
                        .description("上游是否可用：1 可用，0 处于熔断冷却")
                        .register(registry);
                Gauge inFlight = Gauge.builder("llm.proxy.upstream.in.flight", provider.getInFlight(), value -> value.get())
                        .tag(TAG_PROVIDER, name)
                        .description("该上游上正在进行中的请求数")
                        .register(registry);
                return Arrays.<Meter>asList(available, inFlight);
            });
        }
        for (String name : new ArrayList<>(providerMeters.keySet())) {
            if (!providers.containsKey(name)) {
                List<Meter> removed = providerMeters.remove(name);
                if (removed != null) {
                    for (Meter meter : removed) {
                        registry.remove(meter.getId());
                    }
                }
            }
        }
    }

    /**
     * 记录一次客户端请求的最终结果
     *
     * @param ttfbNanos 流式请求首字节耗时；非流式或没有产出内容时为 null
     */
    public void recordRequest(String api, String model, String provider, boolean stream, String outcome, int status,
                              long durationNanos, Long ttfbNanos) {
        if (registry == null) {
            return;
        }
        Counter.builder("llm.proxy.requests").description("客户端请求总数")
                .tags(TAG_API, api, TAG_MODEL, model, TAG_PROVIDER, provider, TAG_STREAM, Boolean.toString(stream),
                        TAG_OUTCOME, outcome, TAG_STATUS, Integer.toString(status))
                .register(registry).increment();
        Timer.builder("llm.proxy.request.duration").description("客户端请求总耗时")
                .tags(TAG_API, api, TAG_MODEL, model, TAG_PROVIDER, provider, TAG_STREAM, Boolean.toString(stream),
                        TAG_OUTCOME, outcome)
                .register(registry).record(durationNanos, TimeUnit.NANOSECONDS);
        if (ttfbNanos != null) {
            Timer.builder("llm.proxy.time.to.first.byte").description("流式请求从接收到首个内容块写出的耗时")
                    .tags(TAG_API, api, TAG_MODEL, model, TAG_PROVIDER, provider)
                    .register(registry).record(ttfbNanos, TimeUnit.NANOSECONDS);
        }
    }

    /**
     * 记录一次上游尝试
     */
    public void recordAttempt(String provider, String model, String upstreamModel, String outcome, int status,
                              UpstreamFailure.Reason reason, long durationNanos) {
        if (registry == null) {
            return;
        }
        String reasonTag = reason == null ? "ok" : reason.name().toLowerCase(Locale.ROOT);
        Counter.builder("llm.proxy.upstream.attempts").description("对上游的尝试总数")
                .tags(TAG_PROVIDER, provider, TAG_MODEL, model, TAG_UPSTREAM_MODEL, upstreamModel,
                        TAG_OUTCOME, outcome, TAG_STATUS, Integer.toString(status), TAG_REASON, reasonTag)
                .register(registry).increment();
        Timer.builder("llm.proxy.upstream.duration").description("单次上游尝试的耗时")
                .tags(TAG_PROVIDER, provider, TAG_MODEL, model, TAG_OUTCOME, outcome, TAG_REASON, reasonTag)
                .register(registry).record(durationNanos, TimeUnit.NANOSECONDS);
    }

    /**
     * 累加 token 用量
     *
     * @param input        输入 token（不含缓存部分）
     * @param output       输出 token
     * @param cachedRead   命中缓存的输入 token
     * @param cachedWrite  写入缓存的 token
     * @param reasoning    输出中的推理 token，未知传负数
     */
    public void recordTokens(String model, String provider, long input, long output, long cachedRead,
                             long cachedWrite, long reasoning) {
        if (registry == null) {
            return;
        }
        incrementToken(model, provider, "input", input);
        incrementToken(model, provider, "output", output);
        incrementToken(model, provider, "cached_read", cachedRead);
        incrementToken(model, provider, "cached_write", cachedWrite);
        if (reasoning >= 0) {
            incrementToken(model, provider, "reasoning", reasoning);
        }
    }

    private void incrementToken(String model, String provider, String type, long amount) {
        if (amount <= 0) {
            return;
        }
        Counter.builder("llm.proxy.tokens").description("token 用量")
                .tags(TAG_MODEL, model, TAG_PROVIDER, provider, TAG_TYPE, type)
                .register(registry).increment(amount);
    }
}
