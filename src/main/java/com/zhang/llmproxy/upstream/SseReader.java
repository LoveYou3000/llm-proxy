package com.zhang.llmproxy.upstream;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 按事件读取上游的 SSE 流。
 * 普通事件在遇到空行（事件结束）或流结束时返回；注释行（心跳）自己作为一个事件立即返回，不必等后续数据
 */
public class SseReader implements Closeable {

    private final BufferedReader reader;

    public SseReader(InputStream in) {
        this.reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    }

    /**
     * 读取下一个事件，流结束时返回 null
     */
    public SseEvent next() throws IOException {
        String eventName = null;
        StringBuilder data = null;
        StringBuilder raw = new StringBuilder();
        boolean sawAny = false;
        String line;
        boolean firstLine = true;
        while ((line = reader.readLine()) != null) {
            if (firstLine) {
                firstLine = false;
                if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
                    line = line.substring(1);
                }
            }
            if (line.isEmpty()) {
                if (!sawAny) {
                    continue;
                }
                return new SseEvent(eventName, data == null ? "" : data.toString(), raw.append('\n').toString(), false);
            }
            if (line.startsWith(":") && !sawAny) {
                return new SseEvent(null, "", line + "\n\n", true);
            }
            raw.append(line).append('\n');
            sawAny = true;
            if (line.startsWith("data:")) {
                String value = stripOneSpace(line.substring(5));
                if (data == null) {
                    data = new StringBuilder(value);
                } else {
                    data.append('\n').append(value);
                }
            } else if (line.startsWith("event:")) {
                eventName = stripOneSpace(line.substring(6));
            }
        }
        if (!sawAny) {
            return null;
        }
        return new SseEvent(eventName, data == null ? "" : data.toString(), raw.append('\n').toString(), false);
    }

    private static String stripOneSpace(String value) {
        return value.startsWith(" ") ? value.substring(1) : value;
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }
}
