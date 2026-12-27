package io.github.grandtheory.moss.adapter.dsh;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** 换行分隔的 JSON-RPC 2.0：一行一个 JSON 对象。 */
public final class JsonRpcConnection implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JsonRpcConnection.class);

    /** 远端发来的通知与请求。 */
    public interface Handler {

        void onNotification(String method, JsonNode params);

        default Reply onRequest(JsonNode id, String method, JsonNode params) {
            return Reply.error(-32601, "method not found: " + method);
        }

        /** 连接断开（EOF 或本地关闭），只通知一次。 */
        default void onClosed() {
        }
    }

    public record Reply(JsonNode result, JsonNode error) {

        public static Reply of(JsonNode result) {
            return new Reply(result, null);
        }

        public static Reply error(int code, String message) {
            ObjectNode error = JsonNodeFactory.instance.objectNode();
            error.put("code", code);
            error.put("message", message);
            return new Reply(null, error);
        }
    }

    private final ObjectMapper mapper;
    private final Handler handler;
    private final OutputStream out;
    private final BufferedWriter writer;
    private final BufferedReader reader;
    private final Thread readerThread;
    private final AtomicLong ids = new AtomicLong();
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean closedNotified = new AtomicBoolean();

    public JsonRpcConnection(InputStream in, OutputStream out, ObjectMapper mapper, Handler handler) {
        this(in, out, mapper, handler, "dsh-jsonrpc-reader");
    }

    public JsonRpcConnection(InputStream in, OutputStream out, ObjectMapper mapper, Handler handler,
            String threadName) {
        this.mapper = mapper;
        this.handler = handler;
        this.out = out;
        this.writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        this.reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        // 读子进程 stdout 是阻塞的 native I/O：虚拟线程会 pin 在 carrier 上；JDK 只
        // 会临时补 spare carrier，spare 空闲约 30s 退休后不再补偿，常驻 reader 最终会
        // 占满调度器。daemon 平台线程阻塞只影响它自己。
        this.readerThread = Thread.ofPlatform().daemon(true)
                .name(threadName).start(this::readLoop);
    }

    /** 读循环线程；读管道是阻塞 native I/O，必须是平台线程。 */
    Thread readerThread() {
        return readerThread;
    }

    /** EOF 或本地关闭后为 true；比 Process.isAlive() 更早反映子进程已不可用。 */
    public boolean isClosed() {
        return closed.get();
    }

    public JsonNode request(String method, JsonNode params, Duration timeout) {
        if (closed.get()) {
            throw new JsonRpcException("connection is closed");
        }
        long id = ids.incrementAndGet();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            write(frame(id, method, params));
            JsonNode reply = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (reply.has("error")) {
                JsonNode error = reply.get("error");
                throw new JsonRpcException(error.path("code").asInt(-32603),
                        error.path("message").asText("unknown error"));
            }
            return reply.path("result");
        } catch (TimeoutException timeoutError) {
            throw new JsonRpcTimeoutException(method);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new JsonRpcTimeoutException(method);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new JsonRpcException(-32603, String.valueOf(cause));
        } finally {
            pending.remove(id);
        }
    }

    private static ObjectNode frame(long id, String method, JsonNode params) {
        ObjectNode frame = JsonNodeFactory.instance.objectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("id", id);
        frame.put("method", method);
        if (params != null) {
            frame.set("params", params);
        }
        return frame;
    }

    private synchronized void write(JsonNode frame) {
        if (closed.get()) {
            throw new JsonRpcException("connection is closed");
        }
        try {
            writer.write(mapper.writeValueAsString(frame));
            writer.write("\n");
            writer.flush();
        } catch (IOException failure) {
            throw new JsonRpcException("write failed: " + failure.getMessage());
        } catch (RuntimeException failure) {
            if (failure instanceof JsonRpcException rpcFailure) {
                throw rpcFailure;
            }
            throw new JsonRpcException("serialize failed: " + failure.getMessage());
        }
    }

    private void readLoop() {
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode message;
                try {
                    message = mapper.readTree(line);
                } catch (RuntimeException notJson) {
                    log.warn("DSH sent a non-JSON line ({} chars)", line.length());
                    continue;
                }
                if (message == null) {
                    continue;
                }
                dispatch(message);
            }
        } catch (IOException failure) {
            if (!closed.get()) {
                log.warn("DSH stdout closed: {}", failure.getMessage());
            }
        } finally {
            closed.set(true);
            failPending();
            notifyClosed();
        }
    }

    private void dispatch(JsonNode message) {
        try {
            if (message.has("method")) {
                String method = message.path("method").asText();
                JsonNode params = message.path("params");
                JsonNode id = message.get("id");
                if (id == null || id.isNull()) {
                    handler.onNotification(method, params);
                    return;
                }
                Reply reply = handler.onRequest(id, method, params);
                respond(id, reply == null ? Reply.error(-32601, "method not found: " + method) : reply);
                return;
            }
            JsonNode id = message.get("id");
            if (id != null && id.canConvertToLong()) {
                complete(id.asLong(), message);
            }
        } catch (RuntimeException failure) {
            // 单个通知/请求失败不能打死读线程；否则后续应答全部失聪。
            log.warn("DSH message handling failed: {}", failure.getMessage());
        }
    }

    private void respond(JsonNode id, Reply reply) {
        ObjectNode frame = JsonNodeFactory.instance.objectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", id);
        if (reply.error() != null) {
            frame.set("error", reply.error());
        } else {
            frame.set("result", reply.result() == null
                    ? JsonNodeFactory.instance.objectNode() : reply.result());
        }
        try {
            write(frame);
        } catch (RuntimeException failure) {
            log.debug("could not answer request {}: {}", id, failure.getMessage());
        }
    }

    private void complete(long id, JsonNode reply) {
        CompletableFuture<JsonNode> future = pending.get(id);
        if (future != null) {
            future.complete(reply);
        } else {
            log.debug("response for unknown request id {}", id);
        }
    }

    private void failPending() {
        JsonRpcException failure = new JsonRpcException("connection closed");
        for (Long id : pending.keySet()) {
            CompletableFuture<JsonNode> future = pending.remove(id);
            if (future != null) {
                future.completeExceptionally(failure);
            }
        }
    }

    private void notifyClosed() {
        if (closedNotified.compareAndSet(false, true)) {
            try {
                handler.onClosed();
            } catch (RuntimeException failure) {
                log.warn("onClosed handler failed: {}", failure.getMessage());
            }
        }
    }

    @Override
    public void close() {
        if (closed.getAndSet(true)) {
            return;
        }
        failPending();
        try {
            // 关底层流而不是 BufferedWriter.close()：后者会先 flush，
            // 子进程不读 stdin 时会把停机线程卡在写锁上。停机路径宁可丢缓冲。
            out.close();
        } catch (IOException ignored) {
            // 进程可能已经退出
        }
        readerThread.interrupt();
        notifyClosed();
    }
}
