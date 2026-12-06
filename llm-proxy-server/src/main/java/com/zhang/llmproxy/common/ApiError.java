package com.zhang.llmproxy.common;

import lombok.Value;

/**
 * 要返回给客户端的错误，同时携带 OpenAI 与 Anthropic 两种规范的取值，写出时按客户端规范选择
 */
@Value
public class ApiError {

    /**
     * HTTP 状态码
     */
    int status;

    /**
     * 错误信息
     */
    String message;

    /**
     * OpenAI 规范的 error.type
     */
    String openAiType;

    /**
     * OpenAI 规范的 error.code，可为 null
     */
    String openAiCode;

    /**
     * Anthropic 规范的 error.type
     */
    String anthropicType;
}
