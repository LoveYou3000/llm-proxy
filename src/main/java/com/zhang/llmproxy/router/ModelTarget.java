package com.zhang.llmproxy.router;

import lombok.Value;

/**
 * 客户端请求的某个模型在一个上游上的落点
 */
@Value
public class ModelTarget {

    /**
     * 提供该模型的上游
     */
    ProviderTarget provider;

    /**
     * 转发给上游时使用的模型名（配置里的 name）
     */
    String upstreamModel;
}
