package com.zhang.llmproxy.router;

import com.zhang.llmproxy.TestSupport;
import com.zhang.llmproxy.config.LlmProxyProperties;
import org.apache.http.NoHttpResponseException;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.conn.ConnectionPoolTimeoutException;
import org.apache.http.conn.HttpHostConnectException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UpstreamFailureTest {

    @Test
    void ioExceptionsAreClassified() {
        assertEquals(UpstreamFailure.Reason.POOL_TIMEOUT, UpstreamFailure.io(new ConnectionPoolTimeoutException("pool")).getReason());
        assertEquals(UpstreamFailure.Reason.CONNECT_TIMEOUT, UpstreamFailure.io(new ConnectTimeoutException()).getReason());
        assertEquals(UpstreamFailure.Reason.READ_TIMEOUT, UpstreamFailure.io(new SocketTimeoutException("Read timed out")).getReason());
        HttpHostConnectException hostUnreachable =
                new HttpHostConnectException(new org.apache.http.HttpHost("h", 443, "https"), new ConnectException());
        assertEquals(UpstreamFailure.Reason.CONNECTION_ERROR, UpstreamFailure.io(hostUnreachable).getReason());
        assertEquals(UpstreamFailure.Reason.CONNECTION_ERROR, UpstreamFailure.io(new UnknownHostException("nope.example")).getReason());
        assertEquals(UpstreamFailure.Reason.CONNECTION_ERROR, UpstreamFailure.io(new NoHttpResponseException("stale")).getReason());
        assertEquals(UpstreamFailure.Reason.CONNECTION_ERROR, UpstreamFailure.io(new IOException("")).getReason());

        UpstreamFailure pool = UpstreamFailure.io(new ConnectionPoolTimeoutException("pool"));
        assertTrue(pool.isRetryable(), "网络层面的失败都可以换上游重试");
        assertEquals(0, pool.getStatus());
        assertEquals(502, pool.getClientStatus());
    }

    @Test
    void clientStatusKeepsUpstreamStatusAndFallsBackToGatewayErrors() {
        assertEquals(429, UpstreamFailure.http(429, null, null, true).getClientStatus());
        assertEquals(503, UpstreamFailure.http(503, null, null, true).getClientStatus());
        assertEquals(504, UpstreamFailure.io(new SocketTimeoutException()).getClientStatus());
        assertEquals(504, UpstreamFailure.io(new ConnectTimeoutException()).getClientStatus());
        assertEquals(502, UpstreamFailure.http(302, null, null, false).getClientStatus(), "上游返回 3xx 之类无法直接透出的状态码时按 502 处理");
        assertEquals(502, UpstreamFailure.emptyStream().getClientStatus());
    }

    @Test
    void errorMessageIsExtractedFromTheCommonErrorShapes() {
        assertEquals("boom", UpstreamFailure.extractErrorMessage("{\"error\":{\"message\":\"boom\",\"type\":\"x\"}}", "fallback"));
        assertEquals("plain", UpstreamFailure.extractErrorMessage("{\"error\":\"plain\"}", "fallback"));
        assertEquals("m", UpstreamFailure.extractErrorMessage("{\"message\":\"m\"}", "fallback"));
        assertEquals("d", UpstreamFailure.extractErrorMessage("{\"detail\":\"d\"}", "fallback"));
        assertEquals("{\"code\":5}", UpstreamFailure.extractErrorMessage("{\"error\":{\"code\":5}}", "fallback"));
        assertEquals("<html>503</html>", UpstreamFailure.extractErrorMessage("<html>503</html>", "fallback"));
        assertEquals("fallback", UpstreamFailure.extractErrorMessage("", "fallback"));
        assertEquals("fallback", UpstreamFailure.extractErrorMessage(null, "fallback"));
    }

    @Test
    void httpFailureKeepsTheRawBodyAndRetryAfter() {
        UpstreamFailure failure = UpstreamFailure.http(400, "{\"error\":{\"message\":\"bad\"}}", null, false);
        assertFalse(failure.isRetryable());
        assertEquals("{\"error\":{\"message\":\"bad\"}}", failure.getRawBody());
        assertEquals("bad", failure.getMessage());
        assertEquals(UpstreamFailure.Reason.HTTP_ERROR, failure.getReason());
    }

    @Test
    void streamErrorUsesTheErrorCodeToDecideWhetherToFailOver() {
        LlmProxyProperties.Routing routing = new LlmProxyProperties.Routing();
        UpstreamFailure limited = UpstreamFailure.streamError(TestSupport.json("{\"message\":\"slow down\",\"code\":429}"), routing);
        assertEquals(429, limited.getStatus());
        assertTrue(limited.isRetryable());
        assertEquals("slow down", limited.getMessage());

        UpstreamFailure invalid = UpstreamFailure.streamError(TestSupport.json("{\"message\":\"bad request\",\"code\":400}"), routing);
        assertFalse(invalid.isRetryable(), "请求本身的问题换上游也没用");

        UpstreamFailure unknown = UpstreamFailure.streamError(TestSupport.json("{\"message\":\"provider dropped\"}"), routing);
        assertTrue(unknown.isRetryable());
        assertEquals(502, unknown.getClientStatus());
        assertNull(unknown.getRawBody());
    }
}
