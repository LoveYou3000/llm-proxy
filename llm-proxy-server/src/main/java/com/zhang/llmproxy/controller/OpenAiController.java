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
 * OpenAI 规范的接口
 */
@Slf4j
@RestController
public class OpenAiController {

    @Autowired
    private ProxyService proxyService;

    /**
     * OpenAI Chat Completions。上游同为 OpenAI 规范，请求体除 model 外原样透传
     */
    @PostMapping(value = "/v1/chat/completions")
    public void chatCompletions(HttpServletRequest request, HttpServletResponse response) throws IOException {
        proxyService.proxy(ClientFormat.OPENAI, request, response);
    }
}
