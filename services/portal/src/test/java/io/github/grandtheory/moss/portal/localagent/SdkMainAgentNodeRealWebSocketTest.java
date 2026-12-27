package io.github.grandtheory.moss.portal.localagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import cn.grandtheory.lattice.sdk.model.AgentProfile;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T1：真实 SDK LatticeNode 出站 WebSocket 握手，验证 Main Agent 身份与节点凭据。 */
class SdkMainAgentNodeRealWebSocketTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void realSdkNodeConnectsWithMainProfileAndSuppliedCredential() throws Exception {
        try (RawWsServer server = new RawWsServer()) {
            int port = server.port();
            String base = "http://127.0.0.1:" + port;
            LocalAgentProperties properties = LocalAgentTestSupport.props(
                    base, Duration.ofSeconds(3), Duration.ofSeconds(3),
                    Duration.ofMinutes(15), Duration.ofSeconds(30),
                    Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30));
            LocalAgentProperties wsProperties = new LocalAgentProperties(
                    true,
                    new LocalAgentProperties.Lattice(
                            base, "ws://127.0.0.1:" + port + "/ws/agent-gateway",
                            "caller-secret-token", "admin-secret-token"),
                    properties.connectTimeout(), properties.requestTimeout(),
                    properties.nodeIdle(), properties.nodeReapInterval(), properties.stream());
            AgentProfile profile = new MainAgentProfileFactory().profile("p_alice");
            SdkMainAgentNodeFactory factory = new SdkMainAgentNodeFactory(wsProperties);
            MainAgentNode node = factory.create(profile, () -> "real-node-token");
            try {
                node.start();
                RawWsConnection connection = server.accept();
                assertThat(connection.requestLine()).contains("/ws/agent-gateway");
                assertThat(connection.header("Authorization")).isEqualTo("Bearer real-node-token");
                Map<String, Object> hello = connection.readJson();
                assertThat(hello).containsEntry("type", "hello")
                        .containsEntry("agentId", "main@p_alice")
                        .containsEntry("agentType", "moss.main-agent");
                assertThat(JSON.writeValueAsString(hello)).doesNotContain("real-node-token");
                connection.sendJson(helloAck("conn-main-1", 1));

                long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
                while (System.nanoTime() < deadline && !node.isEstablished()) {
                    Thread.sleep(10);
                }
                assertThat(node.isEstablished()).isTrue();
                assertThat(node.state()).isEqualTo(cn.grandtheory.lattice.sdk.node.NodeState.ESTABLISHED);
            } finally {
                node.close();
            }
        }
    }

    private static Map<String, Object> helloAck(String connectionId, long epoch) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "hello.ack");
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        frame.put("heartbeatIntervalMs", 60_000);
        frame.put("heartbeatTimeoutMs", 120_000);
        frame.put("serverTime", Instant.now().toString());
        frame.put("protocolVersion", "v1");
        return frame;
    }

    /** 极简 RFC6455 测试服务端：只处理文本帧与 close。 */
    private static final class RawWsServer implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final List<RawWsConnection> connections = new ArrayList<>();

        RawWsServer() throws IOException {
            serverSocket = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
            serverSocket.setSoTimeout(8000);
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        RawWsConnection accept() throws IOException {
            Socket socket = serverSocket.accept();
            socket.setSoTimeout(8000);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            String requestLine = readLine(in);
            if (requestLine == null) throw new IOException("connection closed");
            Map<String, String> headers = new LinkedHashMap<>();
            while (true) {
                String line = readLine(in);
                if (line == null || line.isEmpty()) break;
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(),
                            line.substring(colon + 1).trim());
                }
            }
            String key = headers.get("sec-websocket-key");
            String accept;
            try {
                MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                accept = Base64.getEncoder().encodeToString(sha1.digest(
                        (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                .getBytes(StandardCharsets.US_ASCII)));
            } catch (Exception failure) {
                throw new IOException(failure);
            }
            OutputStream out = socket.getOutputStream();
            String response = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(response.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            RawWsConnection connection = new RawWsConnection(socket, in, out, requestLine, headers);
            connections.add(connection);
            return connection;
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            int previous = -1;
            while (true) {
                int current = in.read();
                if (current < 0) {
                    return buffer.size() == 0 ? null : buffer.toString(StandardCharsets.US_ASCII);
                }
                if (previous == '\r' && current == '\n') {
                    byte[] bytes = buffer.toByteArray();
                    return new String(bytes, 0, bytes.length - 1, StandardCharsets.US_ASCII);
                }
                buffer.write(current);
                previous = current;
            }
        }

        @Override
        public void close() throws IOException {
            for (RawWsConnection connection : connections) connection.close();
            serverSocket.close();
        }
    }

    private static final class RawWsConnection {
        private final Socket socket;
        private final BufferedInputStream in;
        private final OutputStream out;
        private final String requestLine;
        private final Map<String, String> headers;

        RawWsConnection(Socket socket, BufferedInputStream in, OutputStream out,
                        String requestLine, Map<String, String> headers) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.requestLine = requestLine;
            this.headers = headers;
        }

        String requestLine() {
            return requestLine;
        }

        String header(String name) {
            return headers.get(name.toLowerCase());
        }

        Map<String, Object> readJson() throws IOException {
            String text = readTextFrame();
            if (text == null) throw new IOException("connection closed");
            JsonNode node = JSON.readTree(text);
            Map<String, Object> map = new LinkedHashMap<>();
            node.properties().forEach(entry -> map.put(entry.getKey(),
                    JSON.treeToValue(entry.getValue(), Object.class)));
            return map;
        }

        void sendJson(Map<String, Object> frame) throws IOException {
            sendFrame(1, JSON.writeValueAsString(frame).getBytes(StandardCharsets.UTF_8));
        }

        private String readTextFrame() throws IOException {
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            while (true) {
                int first = in.read();
                if (first < 0) return null;
                boolean fin = (first & 0x80) != 0;
                int opcode = first & 0x0F;
                int second = in.read();
                if (second < 0) return null;
                boolean masked = (second & 0x80) != 0;
                long length = second & 0x7F;
                if (length == 126) {
                    length = ((long) in.read() << 8) | in.read();
                } else if (length == 127) {
                    length = 0;
                    for (int i = 0; i < 8; i++) length = (length << 8) | in.read();
                }
                byte[] mask = new byte[4];
                if (masked) readFully(mask);
                byte[] payload = new byte[(int) length];
                readFully(payload);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                }
                if (opcode == 1 || (opcode == 0 && message.size() > 0)) {
                    message.write(payload);
                    if (fin) return message.toString(StandardCharsets.UTF_8);
                    continue;
                }
                if (opcode == 8) {
                    sendFrame(8, payload);
                    socket.close();
                    return null;
                }
                if (opcode == 9) sendFrame(10, payload);
            }
        }

        private void readFully(byte[] target) throws IOException {
            int offset = 0;
            while (offset < target.length) {
                int read = in.read(target, offset, target.length - offset);
                if (read < 0) throw new IOException("unexpected eof");
                offset += read;
            }
        }

        private synchronized void sendFrame(int opcode, byte[] payload) throws IOException {
            ByteArrayOutputStream header = new ByteArrayOutputStream();
            header.write(0x80 | opcode);
            if (payload.length < 126) {
                header.write(payload.length);
            } else if (payload.length < 65536) {
                header.write(126);
                header.write(payload.length >> 8);
                header.write(payload.length & 0xff);
            } else {
                header.write(127);
                for (int i = 7; i >= 0; i--) {
                    header.write((int) ((long) payload.length >> (8 * i)) & 0xff);
                }
            }
            out.write(header.toByteArray());
            out.write(payload);
            out.flush();
        }

        void close() throws IOException {
            try {
                sendFrame(8, new byte[0]);
            } catch (IOException ignored) {
                // already closed
            }
            socket.close();
        }
    }
}
