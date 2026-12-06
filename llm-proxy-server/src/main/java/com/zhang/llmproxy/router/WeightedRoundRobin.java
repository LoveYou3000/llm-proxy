package com.zhang.llmproxy.router;

import lombok.Value;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 平滑加权轮询（Smooth Weighted Round-Robin）。
 * 权重全部相同时等价于普通轮询；权重不同时按权重比例把流量尽量均匀地打散，例如权重 5:1:1 得到 A A B A C A A。
 * 每个模型名各自持有一个实例，非线程安全的外部无需加锁，内部对挑选过程加了锁
 */
public class WeightedRoundRobin {

    /**
     * 候选项
     */
    @Value
    public static class Entry {
        String key;
        int weight;
    }

    private final Map<String, Integer> currentWeights = new HashMap<>();

    /**
     * 计算一轮完整的挑选顺序：第 1 个是本次应该选中的上游，其余依次作为故障转移时的备选。
     *
     * @param entries 本次参与挑选的候选项
     * @param commit  是否把第 1 次挑选的结果记入轮询状态。会话粘性命中时不经过轮询，应传 false
     */
    public synchronized List<String> rank(List<Entry> entries, boolean commit) {
        List<String> order = new ArrayList<>(entries.size());
        if (entries.isEmpty()) {
            return order;
        }
        Map<String, Integer> state = new HashMap<>(currentWeights);
        List<Entry> remaining = new ArrayList<>(entries);
        Map<String, Integer> stateAfterFirstPick = null;
        while (!remaining.isEmpty()) {
            int total = 0;
            for (Entry entry : remaining) {
                total += entry.getWeight();
            }
            Entry best = null;
            int bestWeight = Integer.MIN_VALUE;
            for (Entry entry : remaining) {
                int weight = state.getOrDefault(entry.getKey(), 0) + entry.getWeight();
                state.put(entry.getKey(), weight);
                if (weight > bestWeight) {
                    bestWeight = weight;
                    best = entry;
                }
            }
            state.put(best.getKey(), bestWeight - total);
            order.add(best.getKey());
            if (stateAfterFirstPick == null) {
                stateAfterFirstPick = new HashMap<>(state);
            }
            remaining.remove(best);
        }
        if (commit) {
            currentWeights.clear();
            currentWeights.putAll(stateAfterFirstPick);
        }
        return order;
    }
}
