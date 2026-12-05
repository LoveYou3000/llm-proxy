package com.zhang.llmproxy.controller;

import com.zhang.llmproxy.common.ApiErrors;
import com.zhang.llmproxy.common.ClientFormat;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 把控制器抛出的异常转成客户端所用规范的错误响应
 */
@Slf4j
@RestControllerAdvice
public class ControllerExceptionHandler {

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public void methodNotSupported(HttpServletRequest request, HttpServletResponse response, Exception e)
            throws IOException {
        ApiErrors.write(response, ClientFormat.detect(request), ApiErrors.methodNotAllowed(request.getMethod()));
    }

    @ExceptionHandler(Exception.class)
    public void unexpected(HttpServletRequest request, HttpServletResponse response, Exception e) throws IOException {
        log.error("处理请求异常 {} {}", request.getMethod(), request.getRequestURI(), e);
        if (!response.isCommitted()) {
            ApiErrors.write(response, ClientFormat.detect(request), ApiErrors.internal("llm-proxy internal error"));
        }
    }
}
