package com.zhang.llmproxy.plugin.api;

/**
 * 客户端使用的 API 规范。代理内部一律转换为 OpenAI 规范后访问上游
 */
public enum ProxyFormat {

    /**
     * OpenAI Chat Completions
     */
    OPENAI,

    /**
     * Anthropic Messages
     */
    ANTHROPIC
}
