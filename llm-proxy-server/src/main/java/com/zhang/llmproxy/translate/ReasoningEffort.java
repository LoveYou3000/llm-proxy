package com.zhang.llmproxy.translate;

import com.zhang.llmproxy.util.JsonUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 思考强度（thinking）与 OpenAI reasoning_effort 之间的换算。
 * 档位由低到高：none &lt; minimal &lt; low &lt; medium &lt; high &lt; xhigh &lt; max，另有 auto 表示交给模型决定
 */
public final class ReasoningEffort {

    /**
     * 全部已知档位，按强度从低到高排列（auto 除外）
     */
    public static final List<String> ORDER = Collections.unmodifiableList(
            Arrays.asList("none", "minimal", "low", "medium", "high", "xhigh", "max"));

    /**
     * 未声明上游能力时默认只发送这三档，绝大多数 OpenAI 兼容接口都接受
     */
    public static final Set<String> DEFAULT_SUPPORTED = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList("low", "medium", "high")));

    private static final int BUDGET_MINIMAL_MAX = 512;
    private static final int BUDGET_LOW_MAX = 1024;
    private static final int BUDGET_MEDIUM_MAX = 8192;
    private static final int BUDGET_HIGH_MAX = 24576;
    private static final int BUDGET_XHIGH_MAX = 32768;

    private ReasoningEffort() {
    }

    /**
     * Anthropic thinking.budget_tokens 换算为档位（与 CLIProxyAPI 的阈值一致）：
     * -1 → auto，0 → none，1-512 → minimal，513-1024 → low，1025-8192 → medium，
     * 8193-24576 → high，24577-32768 → xhigh，更大为 max
     */
    public static String fromBudget(long budgetTokens) {
        if (budgetTokens < 0) {
            return "auto";
        }
        if (budgetTokens == 0) {
            return "none";
        }
        if (budgetTokens <= BUDGET_MINIMAL_MAX) {
            return "minimal";
        }
        if (budgetTokens <= BUDGET_LOW_MAX) {
            return "low";
        }
        if (budgetTokens <= BUDGET_MEDIUM_MAX) {
            return "medium";
        }
        if (budgetTokens <= BUDGET_HIGH_MAX) {
            return "high";
        }
        if (budgetTokens <= BUDGET_XHIGH_MAX) {
            return "xhigh";
        }
        return "max";
    }

    /**
     * 把档位收敛到上游声明的取值范围内：直接支持则原样返回，否则夹取到最接近的一档（距离相同时取较低的一档）。
     * auto、none 以及无法表达且无法夹取的档位返回 null，表示不传 reasoning_effort，交给上游使用默认行为
     *
     * @param level      期望的档位，不区分大小写
     * @param supported  上游支持的档位（小写）；为空表示 {@link #DEFAULT_SUPPORTED}
     */
    public static String normalize(String level, Set<String> supported) {
        if (JsonUtils.isBlank(level)) {
            return null;
        }
        String normalized = level.trim().toLowerCase(Locale.ROOT);
        Set<String> allowed = supported == null || supported.isEmpty() ? DEFAULT_SUPPORTED : supported;
        if (allowed.contains(normalized)) {
            return normalized;
        }
        if ("auto".equals(normalized) || "none".equals(normalized)) {
            return null;
        }
        int wanted = ORDER.indexOf(normalized);
        if (wanted < 0) {
            return null;
        }
        int best = -1;
        int bestDistance = Integer.MAX_VALUE;
        for (int i = 0; i < ORDER.size(); i++) {
            if (!allowed.contains(ORDER.get(i))) {
                continue;
            }
            int distance = Math.abs(i - wanted);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = i;
            }
        }
        return best < 0 ? null : ORDER.get(best);
    }
}
