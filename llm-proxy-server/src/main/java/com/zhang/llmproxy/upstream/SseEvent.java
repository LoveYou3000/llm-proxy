package com.zhang.llmproxy.upstream;

import lombok.Value;

/**
 * 一个 SSE 事件。raw 保存事件的原始文本（行之间以 \n 分隔，已补上结尾的空行），透传时原样写出
 */
@Value
public class SseEvent {

    /**
     * event 字段的值，没有则为 null
     */
    String event;

    /**
     * data 字段的内容（多行 data 以 \n 连接），没有则为空串
     */
    String data;

    /**
     * 原始文本
     */
    String raw;

    /**
     * 是否为注释行（以冒号开头，通常用作心跳）
     */
    boolean comment;

    public boolean isDone() {
        return "[DONE]".equals(data.trim());
    }
}
