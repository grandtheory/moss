package io.github.grandtheory.moss.portal.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import io.github.grandtheory.moss.application.LocalFileService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.application.port.NodeStreamSink;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.harness.NodeConnectionHub;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

class NodeFrontDoorServiceTest {

    private final MossAssembly assembly = mock(MossAssembly.class);
    private final NodeRegistryService registry = mock(NodeRegistryService.class);
    private final PortalAuditService audit = mock(PortalAuditService.class);
    private final NodeEmbedTicketService tickets = mock(NodeEmbedTicketService.class);
    private final LocalFileService localFiles = mock(LocalFileService.class);
    private final NodeOriginResolver origins = mock(NodeOriginResolver.class);
    private final NodeConnectionHub connections = mock(NodeConnectionHub.class);
    private final List<Map<String, Object>> sent = new CopyOnWriteArrayList<>();
    private Consumer<Map<String, Object>> onHttpRequest = frame -> { };
    private final NodeProxyTunnel tunnel = new NodeProxyTunnel(connections);
    private final MossPortalProperties properties = new MossPortalProperties(
            "t_default", "Default", null, "moss", "moss",
            "https://moss.example.com", Duration.ofDays(7),
            null, null, null, null,
            new MossPortalProperties.Android(null, List.of()), null,
            new MossPortalProperties.Nodes(
                    "https://node-{nodeKey}.{baseHost}", 1_048_576, 67_108_864L));
    private final NodeFrontDoorService service = buildService();

    private NodeFrontDoorService buildService() {
        when(assembly.nodeRegistryService()).thenReturn(registry);
        when(assembly.nodeConnections()).thenReturn(connections);
        when(assembly.portalAudit()).thenReturn(audit);
        when(connections.isConnected(anyString())).thenReturn(true);
        doAnswer(invocation -> {
            Map<String, Object> frame = invocation.getArgument(1);
            sent.add(frame);
            if ("proxy.http.request".equals(frame.get("type"))) {
                onHttpRequest.accept(frame);
            }
            return null;
        }).when(connections).send(anyString(), anyMap());
        return new NodeFrontDoorService(
                assembly, origins, tickets, localFiles, tunnel, properties);
    }

    @BeforeEach
    void setUp() {
        when(origins.resolveHost(anyString())).thenReturn(NodeOriginResolver.Origin.PARENT);
        when(tickets.resolveView("v_1")).thenReturn(new NodeEmbedTicketService.View(
                "v_1", "t_1", "p_1", "李", "nd-1", "s_1",
                Instant.now().plusSeconds(3600)));
    }

    private static NodeRegistryService.NodeRef nodeRef() {
        return new NodeRegistryService.NodeRef(
                "nd-1", "我的 Mac", false,
                io.github.grandtheory.moss.domain.NodeStatus.ONLINE, "/Users/me/Moss");
    }

    private static MockHttpServletRequest viewRequest(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.addHeader("Cookie", "MOSS_NODE_VIEW=v_1");
        request.addHeader("Host", "moss.example.com");
        return request;
    }

    @Test
    void proxyPreservesUpstreamStatusAndRewritesEmbedCsp() throws Exception {
        when(registry.requireUsable("t_1", "p_1", "nd-1")).thenReturn(nodeRef());
        onHttpRequest = frame -> {
            String reqId = String.valueOf(frame.get("reqId"));
            tunnel.onFrame("nd-1", Map.of(
                    "type", "proxy.http.response.start", "reqId", reqId,
                    "status", 404,
                    "headers", Map.of(
                            "Content-Type", "application/json",
                            "Content-Security-Policy",
                            "default-src 'self'; frame-ancestors 'none'",
                            "X-Frame-Options", "DENY")));
            tunnel.onFrame("nd-1", Map.of(
                    "type", "proxy.http.response.chunk", "reqId", reqId,
                    "dataBase64", Base64.getEncoder().encodeToString(
                            "missing".getBytes(StandardCharsets.UTF_8))));
            tunnel.onFrame("nd-1", Map.of(
                    "type", "proxy.http.response.end", "reqId", reqId));
        };
        MockHttpServletRequest request = viewRequest("GET", "/api/session/state");
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.handle(request, response);

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).isEqualTo("missing");
        assertThat(response.getHeader("X-Frame-Options")).isNull();
        assertThat(response.getHeader("Content-Security-Policy"))
                .contains("default-src 'self'")
                .contains("frame-ancestors https://moss.example.com");
    }

    @Test
    void proxyErrorBeforeCommitReturns502() throws Exception {
        when(registry.requireUsable("t_1", "p_1", "nd-1")).thenReturn(nodeRef());
        onHttpRequest = frame -> {
            String reqId = String.valueOf(frame.get("reqId"));
            tunnel.onFrame("nd-1", Map.of(
                    "type", "proxy.http.error", "reqId", reqId,
                    "code", "E_UPSTREAM_FAIL", "message", "upstream failed"));
        };
        MockHttpServletRequest request = viewRequest("GET", "/api/session/state");
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.handle(request, response);

        assertThat(response.getStatus()).isEqualTo(502);
        assertThat(response.getContentAsString())
                .contains("E_UPSTREAM_FAIL")
                .contains("upstream failed");
    }

    @Test
    void waitingForFirstProxyEventReturns504() throws Exception {
        when(registry.requireUsable("t_1", "p_1", "nd-1")).thenReturn(nodeRef());
        onHttpRequest = frame -> {
            // 不发送任何响应事件，模拟节点响应前超时。
        };
        MockHttpServletRequest request = viewRequest("GET", "/api/session/state");
        MockHttpServletResponse response = new MockHttpServletResponse();
        Throwable[] workerFailure = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                service.handle(request, response);
            } catch (Throwable failure) {
                workerFailure[0] = failure;
            }
        }, "frontdoor-timeout-test");
        worker.start();
        awaitSent("proxy.http.request");
        worker.interrupt();
        worker.join(2000);

        assertThat(worker.isAlive()).isFalse();
        assertThat(workerFailure[0]).isNull();
        assertThat(response.getStatus()).isEqualTo(504);
        assertThat(response.getContentAsString()).contains("E_NODE_TIMEOUT");
        assertThat(sent.stream().map(frame -> frame.get("type")))
                .contains("proxy.http.cancel");
    }

    @Test
    void proxyErrorAfterStartBeforeChunkResetsUpstreamHeadersAndReturns502() throws Exception {
        when(registry.requireUsable("t_1", "p_1", "nd-1")).thenReturn(nodeRef());
        onHttpRequest = frame -> {
            String reqId = String.valueOf(frame.get("reqId"));
            tunnel.onFrame("nd-1", Map.of(
                    "type", "proxy.http.response.start", "reqId", reqId,
                    "status", 200,
                    "headers", Map.of(
                            "Content-Type", "text/event-stream",
                            "Content-Encoding", "gzip",
                            "ETag", "\"upstream\"",
                            "Content-Security-Policy", "default-src 'self'")));
            tunnel.onFrame("nd-1", Map.of(
                    "type", "proxy.http.error", "reqId", reqId,
                    "code", "E_PROXY_FAILED", "message", "upstream fell"));
        };
        MockHttpServletRequest request = viewRequest("GET", "/api/events");
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.handle(request, response);

        assertThat(response.getStatus()).isEqualTo(502);
        assertThat(response.getContentAsString())
                .contains("E_PROXY_FAILED")
                .contains("upstream fell");
        assertThat(response.getHeader("Content-Encoding")).isNull();
        assertThat(response.getHeader("ETag")).isNull();
        assertThat(response.getHeader("Content-Security-Policy")).isNull();
    }

    @Test
    void proxyTimeoutAfterStartBeforeChunkResetsHeadersAndReturns504() throws Exception {
        when(registry.requireUsable("t_1", "p_1", "nd-1")).thenReturn(nodeRef());
        onHttpRequest = frame -> {
            String reqId = String.valueOf(frame.get("reqId"));
            tunnel.onFrame("nd-1", Map.of(
                    "type", "proxy.http.response.start", "reqId", reqId,
                    "status", 200,
                    "headers", Map.of(
                            "Content-Type", "text/event-stream",
                            "Content-Encoding", "gzip",
                            "ETag", "\"upstream\"")));
        };
        MockHttpServletRequest request = viewRequest("GET", "/api/events");
        MockHttpServletResponse response = new MockHttpServletResponse();
        Throwable[] workerFailure = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                service.handle(request, response);
            } catch (Throwable failure) {
                workerFailure[0] = failure;
            }
        }, "frontdoor-start-timeout-test");
        worker.start();
        awaitSent("proxy.http.request");
        Thread.sleep(50);
        worker.interrupt();
        worker.join(2000);

        assertThat(worker.isAlive()).isFalse();
        assertThat(workerFailure[0]).isNull();
        assertThat(response.getStatus()).isEqualTo(504);
        assertThat(response.getContentAsString()).contains("E_NODE_TIMEOUT");
        assertThat(response.getHeader("Content-Encoding")).isNull();
        assertThat(response.getHeader("ETag")).isNull();
        assertThat(sent.stream().map(frame -> frame.get("type")))
                .contains("proxy.http.cancel");
    }

    @Test
    void headResponseCancelsUpstreamStreamAfterHeaders() throws Exception {
        when(registry.requireUsable("t_1", "p_1", "nd-1")).thenReturn(nodeRef());
        onHttpRequest = frame -> {
            String reqId = String.valueOf(frame.get("reqId"));
            tunnel.onFrame("nd-1", Map.of(
                    "type", "proxy.http.response.start", "reqId", reqId,
                    "status", 200,
                    "headers", Map.of("Content-Type", "text/event-stream")));
        };
        MockHttpServletRequest request = viewRequest("HEAD", "/api/events");
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.handle(request, response);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(sent.stream().map(frame -> frame.get("type")))
                .contains("proxy.http.cancel");
    }

    @Test
    void revokedNodeProxyIsDeniedAndAudited() throws Exception {
        when(registry.requireUsable("t_1", "p_1", "nd-1"))
                .thenThrow(new NodeException(NodeException.REVOKED, "节点已撤销"));
        MockHttpServletRequest request = viewRequest("GET", "/api/session/state");
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.handle(request, response);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("E_NODE_REVOKED");
        verify(audit).record(eq("t_1"), eq("p_1"), eq("moss-node"), eq("nd-1"),
                eq(PortalEventType.NODE_PROXY_DENIED), contains("E_NODE_REVOKED"));
    }

    @Test
    void downloadTraversalErrorMapsTo403PathEscape() throws Exception {
        doAnswer(invocation -> {
            NodeStreamSink sink = invocation.getArgument(5);
            sink.onError("E_PROJECT_DIR_TRAVERSAL", "path escapes project");
            return "str_1";
        }).when(localFiles).download(
                eq("t_1"), eq("p_1"), eq("nd-1"), eq("s_1"), eq("a.txt"), any());
        MockHttpServletRequest request = viewRequest(
                "GET", "/__moss/sessions/s_1/files/download");
        request.setParameter("path", "a.txt");
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.handle(request, response);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("E_PATH_ESCAPE");
        verify(connections).cancelStream("nd-1", "str_1");
    }

    @Test
    void downloadQueueOverflowFailsBeforeCommitWith503() throws Exception {
        doAnswer(invocation -> {
            NodeStreamSink sink = invocation.getArgument(5);
            byte[] chunk = new byte[] {1};
            for (int index = 0; index < 130; index++) {
                sink.onChunk(chunk);
            }
            return "str_overflow";
        }).when(localFiles).download(
                eq("t_1"), eq("p_1"), eq("nd-1"), eq("s_1"), eq("big.bin"), any());
        MockHttpServletRequest request = viewRequest(
                "GET", "/__moss/sessions/s_1/files/download");
        request.setParameter("path", "big.bin");
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.handle(request, response);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("E_NODE_OVERLOAD");
        verify(connections).cancelStream("nd-1", "str_overflow");
    }

    @Test
    void downloadMidStreamErrorAbortsCommittedStream() throws Exception {
        byte[] chunk = "part".getBytes(StandardCharsets.UTF_8);
        doAnswer(invocation -> {
            NodeStreamSink sink = invocation.getArgument(5);
            sink.onChunk(chunk);
            sink.onError("E_PERMISSION", "denied");
            return "str_2";
        }).when(localFiles).download(
                eq("t_1"), eq("p_1"), eq("nd-1"), eq("s_1"), eq("b.txt"), any());
        MockHttpServletRequest request = viewRequest(
                "GET", "/__moss/sessions/s_1/files/download");
        request.setParameter("path", "b.txt");
        CommittingResponse response = new CommittingResponse();

        assertThatThrownBy(() -> service.handle(request, response))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("stream aborted: E_PERMISSION");
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsByteArray()).isEqualTo(chunk);
        verify(connections).cancelStream("nd-1", "str_2");
    }

    private void awaitSent(String type) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (sent.stream().anyMatch(frame -> type.equals(frame.get("type")))) {
                return;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("timed out waiting for frame " + type);
    }

    /** Mock 响应在第一次 flush 时视为已提交，用于验证流中途失败不会伪装成正常结束。 */
    private static final class CommittingResponse extends MockHttpServletResponse {
        private ServletOutputStream out;

        @Override
        public ServletOutputStream getOutputStream() {
            if (out == null) {
                ServletOutputStream delegate = super.getOutputStream();
                out = new ServletOutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        delegate.write(value);
                    }

                    @Override
                    public void write(byte[] data, int offset, int length) throws IOException {
                        delegate.write(data, offset, length);
                    }

                    @Override
                    public void flush() throws IOException {
                        delegate.flush();
                        setCommitted(true);
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setWriteListener(WriteListener listener) {
                    }
                };
            }
            return out;
        }
    }
}
