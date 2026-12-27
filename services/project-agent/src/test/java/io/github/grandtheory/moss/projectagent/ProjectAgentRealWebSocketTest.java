package io.github.grandtheory.moss.projectagent;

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
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import cn.grandtheory.lattice.sdk.LatticeProtocol;
import cn.grandtheory.lattice.sdk.auth.CredentialProvider;
import cn.grandtheory.lattice.sdk.node.CommandReply;
import cn.grandtheory.lattice.sdk.node.JdkWebSocketTransport;
import cn.grandtheory.lattice.sdk.node.LatticeNode;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.catalog.CatalogResponder;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;
import io.github.grandtheory.moss.projectagent.events.EventProjector;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;
import io.github.grandtheory.moss.projectagent.gateway.ProjectAgentProfile;

/** T7.1：真实 SDK JdkWebSocketTransport 握手、帧编码、重连新 epoch 与旧 epoch fencing。 */
class ProjectAgentRealWebSocketTest {

    @TempDir
    Path tempDir;

    @Test
    void realWebSocketHandshakeCatalogCommandAndReconnectFencing() throws Exception {
        try (RawWsServer server = new RawWsServer()) {
            int port = server.port();
            String[] args = {
                    "--tenant", "t_default", "--account", "alice",
                    "--tenant-name", "Default", "--account-provider", "cli",
                    "--storage-root", tempDir.toString(), "--file-isolation", "off",
                    "--agent-id", "agent-project-ws",
                    "--agent-network-ws-url",
                    "ws://127.0.0.1:" + port + "/ws/agent-gateway",
                    "--agent-description", "真实 WS 测试项目代理",
                    "--agent-instructions", "# 真实 WS 说明"
            };
            ProjectAgentConfig config = ProjectAgentConfig.parse(args,
                    Map.of("MOSS_PROJECT_AGENT_TOKEN", "real-ws-token"));
            EventPublisher publisher = new EventPublisher(
                    new WorkbenchEventService(new InMemorySessionEventStore()),
                    new EventProjector(null, null));
            SourceRefPolicy policy = SourceRefPolicy.parse("main-agent:alice", null,
                    ProjectOperationCatalog.names());
            List<Map<String, Object>> commands = new CopyOnWriteArrayList<>();
            LatticeNode client = LatticeNode.builder()
                    .gatewayUrl(config.gatewayUrl())
                    .credential(CredentialProvider.staticToken(config.agentToken()))
                    .profile(ProjectAgentProfile.build(config,
                            new InstanceIdentity("t_default", "p_alice", "ws_1",
                                    "main@p_alice")))
                    .catalogHandler(new CatalogResponder(policy, () -> true))
                    .commandHandler(request -> {
                        commands.add(Map.of("commandId", request.commandId(),
                                "operation", request.operation()));
                        return CommandReply.success(Map.of("accepted", true));
                    })
                    .eventReplayHandler(publisher)
                    .transport(new JdkWebSocketTransport())
                    .reconnect(Duration.ofMillis(20), Duration.ofMillis(100), false)
                    .build();
            publisher.bind(client::publish);
            try {
                client.start();
                RawWsConnection first = server.accept();
                assertThat(first.requestLine()).contains("/ws/agent-gateway");
                assertThat(first.header("Authorization")).isEqualTo("Bearer real-ws-token");
                Map<String, Object> hello = first.readJson();
                assertThat(hello).containsEntry("type", "hello")
                        .containsEntry("agentId", "agent-project-ws")
                        .containsEntry("agentType", "moss.project-agent")
                        .containsEntry("description", "真实 WS 测试项目代理");
                assertThat(JsonSupport.toJson(hello)).doesNotContain("real-ws-token");

                first.sendJson(helloAck("conn-real-1", 1, 60_000, 120_000));
                awaitCondition(() -> "conn-real-1".equals(client.connectionId())
                        && client.epoch() != null && client.epoch() == 1L, 4000);

                first.sendJson(frame("catalog.request", "conn-real-1", 1,
                        Map.of("requestId", "catalog-real-1",
                                "sourceRef", "main-agent:alice")));
                Map<String, Object> catalog = first.readJson();
                assertThat(catalog).containsEntry("type", "catalog.response")
                        .containsEntry("requestId", "catalog-real-1")
                        .containsEntry("connectionId", "conn-real-1");
                assertThat((List<?>) catalog.get("operations")).hasSize(14);

                first.sendJson(frame("command", "conn-real-1", 1,
                        Map.of("commandId", "cmd-real-1", "sourceRef", "main-agent:alice",
                                "operation", "project.list", "args", Map.of(),
                                "headers", Map.of())));
                awaitCondition(() -> commands.size() == 1, 3000);

                // 服务端断开旧连接；客户端重连并重新 hello，拿到新 epoch。
                first.close();
                RawWsConnection second = server.accept();
                Map<String, Object> hello2 = second.readJson();
                assertThat(hello2).containsEntry("type", "hello")
                        .containsEntry("agentId", "agent-project-ws");
                second.sendJson(helloAck("conn-real-2", 2, 60_000, 120_000));
                awaitCondition(() -> "conn-real-2".equals(client.connectionId())
                        && client.epoch() != null && client.epoch() == 2L, 4000);

                // 新连接上携带旧 connectionId/epoch 的迟到 command 被拒绝为 E_CONFLICT。
                second.sendJson(frame("command", "conn-real-1", 1,
                        Map.of("commandId", "cmd-stale", "sourceRef", "main-agent:alice",
                                "operation", "project.list", "args", Map.of(),
                                "headers", Map.of())));
                Map<String, Object> error = readUntilType(second, "error");
                assertThat(error).containsEntry("code", "E_CONFLICT")
                        .containsEntry("commandId", "cmd-stale");
                Thread.sleep(100);
                assertThat(commands).hasSize(1);

                // 新 epoch 正常 command 仍可处理。
                second.sendJson(frame("command", "conn-real-2", 2,
                        Map.of("commandId", "cmd-real-2", "sourceRef", "main-agent:alice",
                                "operation", "project.list", "args", Map.of(),
                                "headers", Map.of())));
                awaitCondition(() -> commands.size() == 2, 3000);
                second.close();
            } finally {
                client.close();
            }
        }
    }

    @Test
    void oversizedInboundFrameIsRejectedAndReconnects() throws Exception {
        try (RawWsServer server = new RawWsServer()) {
            int port = server.port();
            String[] args = {
                    "--tenant", "t_default", "--account", "alice",
                    "--tenant-name", "Default", "--account-provider", "cli",
                    "--storage-root", tempDir.resolve("inbound-cap").toString(),
                    "--file-isolation", "off", "--agent-id", "agent-project-cap",
                    "--agent-network-ws-url",
                    "ws://127.0.0.1:" + port + "/ws/agent-gateway",
                    "--agent-description", "入站帧上限测试",
                    "--agent-instructions", "# 入站帧上限"
            };
            ProjectAgentConfig config = ProjectAgentConfig.parse(args,
                    Map.of("MOSS_PROJECT_AGENT_TOKEN", "cap-token"));
            EventPublisher publisher = new EventPublisher(
                    new WorkbenchEventService(new InMemorySessionEventStore()),
                    new EventProjector(null, null));
            SourceRefPolicy policy = SourceRefPolicy.parse("main-agent:alice", null,
                    ProjectOperationCatalog.names());
            LatticeNode client = LatticeNode.builder()
                    .gatewayUrl(config.gatewayUrl())
                    .credential(CredentialProvider.staticToken(config.agentToken()))
                    .profile(ProjectAgentProfile.build(config,
                            new InstanceIdentity("t_default", "p_alice", "ws_1",
                                    "main@p_alice")))
                    .catalogHandler(new CatalogResponder(policy, () -> true))
                    .commandHandler(request -> CommandReply.success(Map.of("accepted", true)))
                    .eventReplayHandler(publisher)
                    .transport(new JdkWebSocketTransport())
                    .reconnect(Duration.ofMillis(20), Duration.ofMillis(100), false)
                    .build();
            publisher.bind(client::publish);
            try {
                client.start();
                RawWsConnection first = server.accept();
                assertThat(first.readJson()).containsEntry("type", "hello");
                first.sendJson(helloAck("conn-cap-1", 1, 60_000, 120_000));
                awaitCondition(() -> "conn-cap-1".equals(client.connectionId()), 4000);
                first.sendText("{\"type\":\"error\",\"padding\":\""
                        + "中".repeat(LatticeProtocol.MAX_FRAME_BYTES / 3 + 20) + "\"}");
                RawWsConnection second = server.accept();
                assertThat(second.readJson()).containsEntry("type", "hello");
                second.sendJson(helloAck("conn-cap-2", 2, 60_000, 120_000));
                awaitCondition(() -> "conn-cap-2".equals(client.connectionId()), 4000);
                second.close();
            } finally {
                client.close();
            }
        }
    }

    private static Map<String, Object> helloAck(String connectionId, long epoch,
                                                long interval, long timeout) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "hello.ack");
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        frame.put("heartbeatIntervalMs", interval);
        frame.put("heartbeatTimeoutMs", timeout);
        frame.put("serverTime", Instant.now().toString());
        frame.put("protocolVersion", "v1");
        return frame;
    }

    private static Map<String, Object> frame(String type, String connectionId, long epoch,
                                             Map<String, Object> fields) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", type);
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        frame.putAll(fields);
        return frame;
    }

    private static Map<String, Object> readUntilType(RawWsConnection connection, String type)
            throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            Map<String, Object> frame = connection.readJson();
            if (type.equals(frame.get("type"))) {
                return frame;
            }
        }
        throw new AssertionError("did not receive frame type " + type);
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition,
                                       long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("timed out waiting for condition");
    }

    /** 极简 RFC6455 测试服务端：只处理文本帧与 close。 */
    static final class RawWsServer implements AutoCloseable {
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
            String requestLine;
            Map<String, String> headers = new LinkedHashMap<>();
            while (true) {
                requestLine = readLine(in);
                if (requestLine == null) {
                    throw new IOException("connection closed before request line");
                }
                break;
            }
            while (true) {
                String line = readLine(in);
                if (line == null || line.isEmpty()) {
                    break;
                }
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
            RawWsConnection connection = new RawWsConnection(socket, in, out,
                    requestLine, headers);
            connections.add(connection);
            return connection;
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            int previous = -1;
            while (true) {
                int current = in.read();
                if (current < 0) {
                    return buffer.size() == 0 ? null
                            : buffer.toString(StandardCharsets.US_ASCII);
                }
                if (previous == '\r' && current == '\n') {
                    byte[] bytes = buffer.toByteArray();
                    return new String(bytes, 0, bytes.length - 1,
                            StandardCharsets.US_ASCII);
                }
                buffer.write(current);
                previous = current;
            }
        }

        @Override
        public void close() throws IOException {
            for (RawWsConnection connection : connections) {
                connection.close();
            }
            serverSocket.close();
        }
    }

    static final class RawWsConnection {
        private final Socket socket;
        private final BufferedInputStream in;
        private final OutputStream out;
        private final String requestLine;
        private final Map<String, String> headers;
        private final Object sendLock = new Object();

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
            if (text == null) {
                throw new IOException("connection closed");
            }
            assertThat(text.getBytes(StandardCharsets.UTF_8).length).isLessThan(256 * 1024);
            return JsonSupport.parseObject(text);
        }

        String readTextFrame() throws IOException {
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            while (true) {
                int first = in.read();
                if (first < 0) {
                    return null;
                }
                boolean fin = (first & 0x80) != 0;
                int opcode = first & 0x0F;
                int second = in.read();
                if (second < 0) {
                    return null;
                }
                boolean masked = (second & 0x80) != 0;
                long length = second & 0x7F;
                if (length == 126) {
                    length = ((long) in.read() << 8) | in.read();
                } else if (length == 127) {
                    length = 0;
                    for (int i = 0; i < 8; i++) {
                        length = (length << 8) | in.read();
                    }
                }
                byte[] mask = new byte[4];
                if (masked) {
                    readFully(mask);
                }
                byte[] payload = new byte[(int) length];
                readFully(payload);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= mask[i % 4];
                    }
                }
                if (opcode == 1 || (opcode == 0 && message.size() > 0)) {
                    message.write(payload);
                    if (fin) {
                        return message.toString(StandardCharsets.UTF_8);
                    }
                    continue;
                }
                if (opcode == 8) {
                    sendFrame(8, payload);
                    socket.close();
                    return null;
                }
                if (opcode == 9) {
                    sendFrame(10, payload);
                }
            }
        }

        private void readFully(byte[] target) throws IOException {
            int offset = 0;
            while (offset < target.length) {
                int read = in.read(target, offset, target.length - offset);
                if (read < 0) {
                    throw new IOException("unexpected eof");
                }
                offset += read;
            }
        }

        void sendJson(Map<String, Object> frame) throws IOException {
            sendFrame(1, JsonSupport.toJson(frame).getBytes(StandardCharsets.UTF_8));
        }

        void sendText(String text) throws IOException {
            sendFrame(1, text.getBytes(StandardCharsets.UTF_8));
        }

        private void sendFrame(int opcode, byte[] payload) throws IOException {
            synchronized (sendLock) {
                ByteArrayOutputStream frame = new ByteArrayOutputStream();
                frame.write(0x80 | opcode);
                if (payload.length < 126) {
                    frame.write(payload.length);
                } else if (payload.length <= 0xFFFF) {
                    frame.write(126);
                    frame.write((payload.length >> 8) & 0xFF);
                    frame.write(payload.length & 0xFF);
                } else {
                    frame.write(127);
                    for (int shift = 56; shift >= 0; shift -= 8) {
                        frame.write((int) ((((long) payload.length) >> shift) & 0xFF));
                    }
                }
                frame.write(payload);
                out.write(frame.toByteArray());
                out.flush();
            }
        }

        void close() throws IOException {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing test connection
            }
        }
    }
}
