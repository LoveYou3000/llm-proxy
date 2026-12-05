package com.zhang.llmproxy.service;

/**
 * 流式响应已经提交给客户端后上游出错。此时没法再换上游重试：
 * 错误已经通过流告知客户端，失败的尝试也已经记录，转发流程到此结束，不能把它当成成功
 */
public class StreamInterruptedException extends RuntimeException {

    public StreamInterruptedException() {
        super(null, null, false, false);
    }
}
