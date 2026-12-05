package com.zhang.llmproxy.service;

/**
 * 客户端在响应完成前断开连接。此时不应再换上游重试，也没有必要记录为上游失败
 */
public class ClientAbortException extends RuntimeException {

    public ClientAbortException(Throwable cause) {
        super(cause);
    }
}
