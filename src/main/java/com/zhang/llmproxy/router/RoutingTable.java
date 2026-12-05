package com.zhang.llmproxy.router;

import lombok.Value;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 路由表：客户端可见的模型名 → 提供该模型的所有上游
 */
@Value
public class RoutingTable {

    /**
     * 模型名 → 候选上游，按配置顺序排列
     */
    Map<String, List<ModelTarget>> targets;

    /**
     * 模型名 → 加权轮询状态
     */
    Map<String, WeightedRoundRobin> selectors;

    /**
     * 客户端可见的模型名（已排序、去重）
     */
    List<String> models;

    /**
     * 上游名称 → 上游
     */
    Map<String, ProviderTarget> providers;

    public List<ModelTarget> candidates(String model) {
        List<ModelTarget> result = targets.get(model);
        return result == null ? Collections.<ModelTarget>emptyList() : result;
    }

    public WeightedRoundRobin selector(String model) {
        return selectors.get(model);
    }
}
