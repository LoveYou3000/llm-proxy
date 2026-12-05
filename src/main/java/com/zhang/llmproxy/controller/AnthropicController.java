package com.zhang.llmproxy.controller;

import com.zhang.llmproxy.common.ClientFormat;
import com.zhang.llmproxy.service.ProxyService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * Anthropic 规范的接口
 */
@Slf4j
@RestController
public class AnthropicController {

    @Autowired
    private ProxyService proxyService;

    /**
     * Anthropic Messages。请求转换为 OpenAI Chat Completions 发给上游，响应再转换回 Anthropic 规范
     */
    @PostMapping(value = "/v1/messages")
    public void messages(HttpServletRequest request, HttpServletResponse response) throws IOException {
        proxyService.proxy(ClientFormat.ANTHROPIC, request, response);
    }

    /**
     * 估算输入 token 数。Claude Code 用它来统计上下文占用
     */
    @PostMapping(value = "/v1/messages/count_tokens")
    public void countTokens(HttpServletRequest request, HttpServletResponse response) throws IOException {
        proxyService.countTokens(request, response);
    }
}
