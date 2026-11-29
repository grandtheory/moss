package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.dsh.JsonRpcConnection;
import io.github.grandtheory.moss.adapter.dsh.JsonRpcException;
import io.github.grandtheory.moss.adapter.dsh.JsonRpcTimeoutException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** 换行分隔 JSON-RPC 的基本帧语义。 */
class JsonRpcConnectionTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    @Test
    void requestReceivesResponseByLine() throws Exception {
        Pipes pipes = new Pipes();
        JsonRpcConnection connection = new JsonRpcConnection(
                pipes.clientIn(), pipes.clientOut(), MAPPER, new JsonRpcConnection.Handler() {
                    @Override
                    public void onNotification(String method, JsonNode params) {
                    }
                });
        Thread server = Thread.ofVirtual().start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(pipes.serverIn(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                long id = MAPPER.readTree(line).path("id").asLong();
                write(pipes.serverOut(), response(id, "ok", true));
            } catch (Exception ignored) {
                // 测试线程结束
            }
        });
        try {
            JsonNode result = connection.request("test", null, Duration.ofSeconds(2));
            assertThat(result.path("ok").asBoolean()).isTrue();
        } finally {
            connection.close();
            server.join(2_000);
        }
    }

    @Test
    void requestTimesOutWithoutResponse() {
        Pipes pipes = new Pipes();
        JsonRpcConnection connection = new JsonRpcConnection(
                pipes.clientIn(), pipes.clientOut(), MAPPER, new JsonRpcConnection.Handler() {
                    @Override
                    public void onNotification(String method, JsonNode params) {
                    }
                });
        try {
            assertThatThrownBy(() -> connection.request("test", null, Duration.ofMillis(100)))
                    .isInstanceOf(JsonRpcTimeoutException.class);
        } finally {
            connection.close();
        }
    }

    @Test
    void notificationIsDispatched() throws Exception {
        Pipes pipes = new Pipes();
        CountDownLatch received = new CountDownLatch(1);
        JsonRpcConnection connection = new JsonRpcConnection(
                pipes.clientIn(), pipes.clientOut(), MAPPER, new JsonRpcConnection.Handler() {
                    @Override
                    public void onNotification(String method, JsonNode params) {
                        if ("session.event".equals(method)) {
                            received.countDown();
                        }
                    }
                });
        try {
            ObjectNode frame = JsonNodeFactory.instance.objectNode();
            frame.put("jsonrpc", "2.0");
            frame.put("method", "session.event");
            frame.putObject("params").put("sessionId", "s_1");
            write(pipes.serverOut(), frame);

            assertThat(received.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            connection.close();
        }
    }

    @Test
    void eofFailsPendingRequests() throws Exception {
        Pipes pipes = new Pipes();
        JsonRpcConnection connection = new JsonRpcConnection(
                pipes.clientIn(), pipes.clientOut(), MAPPER, new JsonRpcConnection.Handler() {
                    @Override
                    public void onNotification(String method, JsonNode params) {
                    }
                });
        CountDownLatch requestSeen = new CountDownLatch(1);
        Thread server = Thread.ofVirtual().start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(pipes.serverIn(), StandardCharsets.UTF_8))) {
                reader.readLine();
                requestSeen.countDown();
                pipes.closeServerOut();
            } catch (Exception ignored) {
                // 测试线程结束
            }
        });
        java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread requester = Thread.ofVirtual().start(() -> {
            try {
                connection.request("test", null, Duration.ofSeconds(2));
            } catch (Throwable caught) {
                failure.set(caught);
            }
        });
        try {
            // 等请求真的写出去、进入 pending，再断连接，才能证明 EOF 会失败 pending。
            assertThat(requestSeen.await(2, TimeUnit.SECONDS)).isTrue();
            requester.join(2_000);
            assertThat(failure.get()).isInstanceOf(JsonRpcException.class);
        } finally {
            connection.close();
            server.join(2_000);
        }
    }

    private static ObjectNode response(long id, String field, boolean value) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put(field, value);
        ObjectNode frame = JsonNodeFactory.instance.objectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("id", id);
        frame.set("result", result);
        return frame;
    }

    private static void write(java.io.OutputStream out, ObjectNode frame) throws Exception {
        BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(out, StandardCharsets.UTF_8));
        writer.write(MAPPER.writeValueAsString(frame));
        writer.write("\n");
        writer.flush();
    }

    /** 客户端与服务端各一对管道；每次测试独立。 */
    private static final class Pipes {

        private final java.io.PipedInputStream clientIn = new java.io.PipedInputStream();
        private final java.io.PipedOutputStream serverOut = new java.io.PipedOutputStream();
        private final java.io.PipedInputStream serverIn = new java.io.PipedInputStream();
        private final java.io.PipedOutputStream clientOut = new java.io.PipedOutputStream();

        Pipes() {
            try {
                serverOut.connect(clientIn);
                clientOut.connect(serverIn);
            } catch (java.io.IOException failure) {
                throw new IllegalStateException(failure);
            }
        }

        java.io.InputStream clientIn() {
            return clientIn;
        }

        java.io.OutputStream clientOut() {
            return clientOut;
        }

        java.io.InputStream serverIn() {
            return serverIn;
        }

        java.io.OutputStream serverOut() {
            return serverOut;
        }

        void closeServerOut() {
            try {
                serverOut.close();
            } catch (java.io.IOException ignored) {
                // 测试清理
            }
        }
    }
}
