package com.zhang.llmproxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zhang.llmproxy.util.JsonUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * 用 JDK 自带的 HttpServer 模拟一个 OpenAI 兼容的上游，记录收到的请求，并按测试设定的方式应答
 */
public final class MockUpstream implements AutoCloseable {

    public static final String COMPLETION = "{\"id\":\"chatcmpl-up\",\"object\":\"chat.completion\",\"created\":1700000000,"
            + "\"model\":\"upstream-model\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Hello from upstream\"},"
            + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14}}";

    /**
     * 收到的一次请求
     */
    public static final class Request {
        private final String path;
        private final Map<String, String> headers;
        private final String body;

        private Request(String path, Map<String, String> headers, String body) {
            this.path = path;
            this.headers = Collections.unmodifiableMap(headers);
            this.body = body;
        }

        public String getPath() {
            return path;
        }

        public String header(String name) {
            return headers.get(name.toLowerCase());
        }

        public String getBody() {
            return body;
        }

        public JsonNode json() {
            return JsonUtils.parseStrict(body);
        }
    }

    /**
     * 一次应答：完整的 JSON 响应，或者逐帧写出的 SSE 流
     */
    public static final class Reply {
        private final int status;
        private final String contentType;
        private final String body;
        private final List<String> chunks;
        private final Map<String, String> headers = new LinkedHashMap<>();

        private Reply(int status, String contentType, String body, List<String> chunks) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
            this.chunks = chunks;
        }

        public static Reply json(String body) {
            return new Reply(200, "application/json", body, null);
        }

        public static Reply error(int status, String message) {
            return new Reply(status, "application/json",
                    "{\"error\":{\"message\":\"" + message + "\",\"type\":\"upstream_error\"}}", null);
        }

        /**
         * 按顺序写出的事件，每个事件原样写出并立即刷新
         */
        public static Reply sse(String... events) {
            return new Reply(200, "text/event-stream", null, Arrays.asList(events));
        }

        public Reply header(String name, String value) {
            headers.put(name, value);
            return this;
        }
    }

    private final HttpServer server;
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private volatile Function<Request, Reply> behavior = request -> Reply.json(COMPLETION);

    private MockUpstream(HttpServer server) {
        this.server = server;
    }

    public static MockUpstream start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MockUpstream upstream = new MockUpstream(server);
            server.createContext("/", upstream::handle);
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
            server.start();
            return upstream;
        } catch (IOException e) {
            throw new IllegalStateException("无法启动模拟上游", e);
        }
    }

    /**
     * 上游地址（不含 /chat/completions）
     */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    /**
     * 设定应答方式：根据收到的请求决定怎么应答
     */
    public void replyWith(Function<Request, Reply> behavior) {
        this.behavior = behavior;
    }

    public void reset() {
        requests.clear();
        behavior = request -> Reply.json(COMPLETION);
    }

    public List<Request> requests() {
        return Collections.unmodifiableList(requests);
    }

    public Request request(int index) {
        return requests.get(index);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String body = readAll(exchange.getRequestBody());
            Map<String, String> headers = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> header : exchange.getRequestHeaders().entrySet()) {
                headers.put(header.getKey().toLowerCase(), header.getValue().isEmpty() ? "" : header.getValue().get(0));
            }
            Request request = new Request(exchange.getRequestURI().getPath(), headers, body);
            requests.add(request);
            Reply reply;
            try {
                reply = behavior.apply(request);
            } catch (RuntimeException e) {
                reply = Reply.error(500, "mock failure: " + e.getMessage());
            }
            exchange.getResponseHeaders().set("Content-Type", reply.contentType);
            for (Map.Entry<String, String> header : reply.headers.entrySet()) {
                exchange.getResponseHeaders().set(header.getKey(), header.getValue());
            }
            if (reply.chunks != null) {
                exchange.sendResponseHeaders(reply.status, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    for (String chunk : reply.chunks) {
                        out.write(chunk.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                }
            } else {
                byte[] bytes = reply.body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(reply.status, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        } finally {
            exchange.close();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int read;
        while ((read = in.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
