package io.github.grandtheory.moss.portal.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Base64;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.github.grandtheory.moss.application.port.NodeConnectionPort;

class NodeProxyTunnelTest {

    @Test
    void httpQueueOverflowIsTerminalErrorEvenWhenEndArrives() throws Exception {
        NodeConnectionPort connections = mock(NodeConnectionPort.class);
        when(connections.isConnected("nd-1")).thenReturn(true);
        NodeProxyTunnel tunnel = new NodeProxyTunnel(connections);
        NodeProxyTunnel.HttpHandle handle = tunnel.openHttp(
                "nd-1", "GET", "/api/stream", null, Map.of(), new byte[0]);
        String reqId = handle.reqId();
        tunnel.onFrame("nd-1", Map.of(
                "type", "proxy.http.response.start", "reqId", reqId,
                "status", 200, "headers", Map.of()));
        String data = Base64.getEncoder().encodeToString(new byte[] {7});
        for (int index = 0; index < 1024; index++) {
            tunnel.onFrame("nd-1", Map.of(
                    "type", "proxy.http.response.chunk", "reqId", reqId,
                    "dataBase64", data));
        }
        // END 不得覆盖已经产生的 overflow 终态。
        tunnel.onFrame("nd-1", Map.of("type", "proxy.http.response.end", "reqId", reqId));

        NodeProxyTunnel.HttpEvent first = handle.next(1000);
        assertThat(first).isInstanceOf(NodeProxyTunnel.Error.class);
        assertThat(((NodeProxyTunnel.Error) first).code()).isEqualTo("E_NODE_OVERLOAD");
        assertThat(handle.next(50)).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void openHttpSendFailureRemovesCallAndSendsCancel() {
        NodeConnectionPort connections = mock(NodeConnectionPort.class);
        when(connections.isConnected("nd-1")).thenReturn(true);
        doThrow(new IllegalStateException("socket broke"))
                .when(connections).send(eq("nd-1"), anyMap());
        NodeProxyTunnel tunnel = new NodeProxyTunnel(connections);

        assertThatThrownBy(() -> tunnel.openHttp(
                "nd-1", "POST", "/api/run", null, Map.of(), new byte[] {1}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("socket broke");

        ArgumentCaptor<Map<String, Object>> frames = ArgumentCaptor.forClass(Map.class);
        verify(connections, times(2)).send(eq("nd-1"), frames.capture());
        assertThat(frames.getAllValues()).anySatisfy(frame ->
                assertThat(frame.get("type")).isEqualTo("proxy.http.cancel"));
    }
}
