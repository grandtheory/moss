package io.github.grandtheory.moss.projectagent.gateway;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.projectagent.api.ErrorCodes;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.catalog.CatalogResponder;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;

/**
 * 出站 Gateway 客户端：连接/hello/心跳/重连/epoch fencing；
 * 分发 command/catalog/subscribe/event_ack；实现 GatewayOutbound/GatewaySender。
 */
public final class GatewayClient implements GatewayOutbound, GatewaySender {

    private static final Logger log = LoggerFactory.getLogger(GatewayClient.class);
    public static final int MAX_FRAME_BYTES = 256 * 1024;
    private static final String PROTOCOL_VERSION = "v1";
    private static final String CATALOG_VERSION = "v1";

    public enum State {
        DISCONNECTED,
        CONNECTING,
        HANDSHAKE,
        ESTABLISHED
    }

    private final ProjectAgentConfig config;
    private final InstanceIdentity identity;
    private final CatalogResponder catalogResponder;
    private final EventPublisher eventPublisher;
    private final GatewayTransport transport;
    private final ScheduledExecutorService scheduler;
    private final Duration baseReconnectDelay;
    private final Duration maxReconnectDelay;
    private final boolean jitter;
    private final Duration handshakeTimeout;

    private final Object stateLock = new Object();
    private final Object writeLock = new Object();
    private volatile State state = State.DISCONNECTED;
    private volatile long generation;
    private volatile String connectionId;
    private volatile long epoch;
    private volatile long heartbeatIntervalMs = 15_000L;
    private volatile long heartbeatTimeoutMs = 45_000L;
    private volatile long lastHeartbeatAckNanos;
    private volatile boolean closing;
    private volatile boolean fatal;
    private int reconnectAttempt;
    private ScheduledFuture<?> reconnectTask;
    private ScheduledFuture<?> handshakeTask;
    private volatile Consumer<Map<String, Object>> commandHandler;

    public GatewayClient(ProjectAgentConfig config, InstanceIdentity identity,
                         CatalogResponder catalogResponder, EventPublisher eventPublisher,
                         GatewayTransport transport) {
        this(config, identity, catalogResponder, eventPublisher, transport,
                Duration.ofSeconds(1), Duration.ofSeconds(30), true);
    }

    public GatewayClient(ProjectAgentConfig config, InstanceIdentity identity,
                         CatalogResponder catalogResponder, EventPublisher eventPublisher,
                         GatewayTransport transport, Duration baseReconnectDelay,
                         Duration maxReconnectDelay, boolean jitter) {
        this(config, identity, catalogResponder, eventPublisher, transport,
                baseReconnectDelay, maxReconnectDelay, jitter, Duration.ofSeconds(10));
    }

    public GatewayClient(ProjectAgentConfig config, InstanceIdentity identity,
                         CatalogResponder catalogResponder, EventPublisher eventPublisher,
                         GatewayTransport transport, Duration baseReconnectDelay,
                         Duration maxReconnectDelay, boolean jitter,
                         Duration handshakeTimeout) {
        this.config = config;
        this.identity = identity;
        this.catalogResponder = catalogResponder;
        this.eventPublisher = eventPublisher;
        this.transport = transport;
        this.baseReconnectDelay = baseReconnectDelay;
        this.maxReconnectDelay = maxReconnectDelay;
        this.jitter = jitter;
        this.handshakeTimeout = handshakeTimeout == null || handshakeTimeout.isNegative()
                || handshakeTimeout.isZero() ? Duration.ofSeconds(10) : handshakeTimeout;
        AtomicInteger threadNumber = new AtomicInteger();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable,
                    "v44-gateway-" + threadNumber.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    public void setCommandHandler(Consumer<Map<String, Object>> handler) {
        this.commandHandler = handler;
    }

    public void start() {
        connect();
    }

    public void connect() {
        synchronized (stateLock) {
            if (closing || fatal || state != State.DISCONNECTED) {
                return;
            }
            state = State.CONNECTING;
            long gen = ++generation;
            reconnectTask = null;
            try {
                // 与 close() 在同一生命周期锁内创建连接，避免 close 后迟到的 connect 留下悬挂 socket。
                URI uri = config.gatewayUrl();
                transport.connect(uri, config.agentToken(), new Listener(gen));
            } catch (RuntimeException failure) {
                log.warn("gateway connect failed: {}", failure.getClass().getSimpleName());
                failConnection(gen, 1011, "CONNECT_FAILED");
            }
        }
    }

    public void close() {
        long gen;
        synchronized (stateLock) {
            if (closing) {
                return;
            }
            closing = true;
            generation++;
            state = State.DISCONNECTED;
            connectionId = null;
            epoch = 0;
            if (reconnectTask != null) {
                reconnectTask.cancel(false);
                reconnectTask = null;
            }
            cancelHandshakeLocked();
            gen = generation;
        }
        try {
            transport.close(1000, "RUNTIME_STOPPED");
        } catch (RuntimeException ignored) {
            // closing anyway
        }
        eventPublisher.onDisconnected();
        scheduler.shutdownNow();
        log.info("gateway client closed gen={}", gen);
    }

    public boolean isEstablished() {
        return state == State.ESTABLISHED && !closing && connectionId != null;
    }

    public boolean isFatal() {
        return fatal;
    }

    public boolean isClosing() {
        return closing;
    }

    public State state() {
        return state;
    }

    public String connectionId() {
        return connectionId;
    }

    public Long epoch() {
        return connectionId == null ? null : epoch;
    }

    @Override
    public String currentConnectionId() {
        return connectionId;
    }

    @Override
    public Long currentEpoch() {
        return connectionId == null ? null : epoch;
    }

    @Override
    public boolean isCurrent(String candidateConnectionId, long candidateEpoch) {
        return state == State.ESTABLISHED
                && connectionId != null
                && connectionId.equals(candidateConnectionId)
                && epoch == candidateEpoch;
    }

    // ------------------------------------------------------------ outbound

    @Override
    public boolean sendEvent(String eventId, String streamId, long sequence,
                             String commandId, String correlationId,
                             Map<String, Object> envelope) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "event");
        frame.put("eventId", eventId);
        frame.put("streamId", streamId);
        frame.put("sequence", sequence);
        if (commandId != null && !commandId.isBlank()) {
            frame.put("commandId", commandId);
        }
        if (correlationId != null && !correlationId.isBlank()) {
            frame.put("correlationId", correlationId);
        }
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        frame.put("payload", envelope);
        return sendFrame(frame);
    }

    @Override
    public boolean sendFrame(Map<String, Object> frame) {
        long failedGen = generation;
        boolean failed = false;
        synchronized (writeLock) {
            if (state != State.ESTABLISHED || closing || connectionId == null) {
                return false;
            }
            String currentConnection = connectionId;
            long currentEpoch = epoch;
            Object frameConnection = frame.get("connectionId");
            Object frameEpoch = frame.get("epoch");
            if (!(frameConnection instanceof String text && text.equals(currentConnection))
                    || !(frameEpoch instanceof Number number
                    && number.longValue() == currentEpoch)) {
                return false;
            }
            String json;
            try {
                json = JsonSupport.toJson(frame);
            } catch (RuntimeException invalid) {
                log.warn("gateway frame serialization failed: {}", invalid.getClass().getSimpleName());
                return false;
            }
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_FRAME_BYTES) {
                log.warn("gateway frame exceeds {} bytes: type={}",
                        MAX_FRAME_BYTES, frame.get("type"));
                return false;
            }
            try {
                transport.sendText(json);
                return true;
            } catch (RuntimeException writeFailure) {
                log.warn("gateway write failed: {}", writeFailure.getClass().getSimpleName());
                failedGen = generation;
                failed = true;
            }
        }
        if (failed) {
            failConnection(failedGen, 1011, "WRITE_FAILED");
        }
        return false;
    }

    // ------------------------------------------------------------ inbound

    private void handleOpen(long gen) {
        synchronized (stateLock) {
            if (gen != generation || closing || state != State.CONNECTING) {
                return;
            }
            state = State.HANDSHAKE;
        }
        scheduleHandshakeTimeout(gen);
        if (!sendHello(gen)) {
            failConnection(gen, 1011, "HELLO_SEND_FAILED");
        }
    }

    private void scheduleHandshakeTimeout(long gen) {
        synchronized (stateLock) {
            if (gen != generation || closing || state != State.HANDSHAKE) {
                return;
            }
            cancelHandshakeLocked();
            try {
                handshakeTask = scheduler.schedule(() -> {
                    synchronized (stateLock) {
                        if (gen != generation || closing || state != State.HANDSHAKE) {
                            return;
                        }
                    }
                    log.warn("gateway handshake timeout after {}ms",
                            handshakeTimeout.toMillis());
                    failConnection(gen, 1011, "HANDSHAKE_TIMEOUT");
                }, Math.max(1L, handshakeTimeout.toMillis()), TimeUnit.MILLISECONDS);
            } catch (RuntimeException rejected) {
                log.debug("handshake timeout schedule rejected: {}", rejected.getMessage());
            }
        }
    }

    private void cancelHandshakeLocked() {
        if (handshakeTask != null) {
            handshakeTask.cancel(false);
            handshakeTask = null;
        }
    }

    private boolean sendHello(long gen) {
        if (gen != generation) {
            return false;
        }
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("v", 1);
        hello.put("type", "hello");
        hello.put("agentId", config.agentId());
        hello.put("agentType", ProjectAgentConfig.AGENT_TYPE);
        hello.put("runtimeRef", config.runtimeRef());
        hello.put("displayName", displayName());
        hello.put("description", config.description());
        hello.put("instructions", config.instructions());
        hello.put("protocolVersion", PROTOCOL_VERSION);
        hello.put("catalogVersion", CATALOG_VERSION);
        // v43 网络层把 hello.capabilities 写入 AgentInstance.capabilitySummary；
        // v44 契约同时携带 capabilitySummary 字段，两处发送同一份摘要以兼容两侧。
        Map<String, Object> summary = capabilitySummary();
        hello.put("capabilities", summary);
        hello.put("capabilitySummary", summary);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("packageVersion", "0.1.0");
        metadata.put("domains", "project,session,todo");
        hello.put("metadata", metadata);
        String json;
        try {
            json = JsonSupport.toJson(hello);
        } catch (RuntimeException invalid) {
            return false;
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_FRAME_BYTES) {
            return false;
        }
        synchronized (writeLock) {
            if (gen != generation || state != State.HANDSHAKE || closing) {
                return false;
            }
            try {
                transport.sendText(json);
                return true;
            } catch (RuntimeException failure) {
                return false;
            }
        }
    }

    private String displayName() {
        if (config.displayName() != null && !config.displayName().isBlank()) {
            return config.displayName();
        }
        return "Project Agent · " + identity.principalId();
    }

    private static Map<String, Object> capabilitySummary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("domains", "project,session,todo");
        summary.put("project", true);
        summary.put("session", true);
        summary.put("todo", true);
        summary.put("streaming", true);
        summary.put("operations", List.copyOf(ProjectOperationCatalog.names()));
        return summary;
    }

    private void handleFrame(long gen, Map<String, Object> frame) {
        if (gen != generation || closing) {
            return;
        }
        String type = frame.get("type") instanceof String text ? text : null;
        if (type == null) {
            log.warn("gateway frame missing type");
            return;
        }
        State current = state;
        if (current == State.HANDSHAKE) {
            if ("hello.ack".equals(type)) {
                handleHelloAck(gen, frame);
            } else if ("error".equals(type)) {
                log.warn("gateway hello error code={} message={}",
                        frame.get("code"), frame.get("message"));
                failConnection(gen, 1011, "HELLO_ERROR");
            } else {
                log.warn("unexpected gateway frame during handshake: type={}", type);
            }
            return;
        }
        if (current != State.ESTABLISHED) {
            return;
        }
        switch (type) {
            case "heartbeat.ack" -> {
                if (matchesCurrent(frame)) {
                    lastHeartbeatAckNanos = System.nanoTime();
                }
            }
            case "error" -> log.warn("gateway error code={} message={} commandId={} correlationId={}",
                    frame.get("code"), frame.get("message"),
                    frame.get("commandId"), frame.get("correlationId"));
            case "catalog.request" -> handleCatalogRequest(gen, frame);
            case "command" -> handleCommandFrame(gen, frame);
            case "subscribe" -> handleSubscribe(gen, frame);
            case "unsubscribe" -> handleUnsubscribe(gen, frame);
            case "event_ack" -> handleEventAck(gen, frame);
            default -> log.debug("ignoring unsupported gateway frame type={}", type);
        }
    }

    private void handleHelloAck(long gen, Map<String, Object> frame) {
        String ackConnectionId = frame.get("connectionId") instanceof String text
                && !text.isBlank() ? text : null;
        Long ackEpoch = longValue(frame.get("epoch"));
        if (ackConnectionId == null || ackConnectionId.length() > 256
                || ackEpoch == null || ackEpoch < 1) {
            log.warn("gateway hello.ack missing connectionId/epoch");
            failConnection(gen, 1011, "HELLO_ACK_INVALID");
            return;
        }
        Long interval = longValue(frame.get("heartbeatIntervalMs"));
        Long timeout = longValue(frame.get("heartbeatTimeoutMs"));
        synchronized (stateLock) {
            if (gen != generation || state != State.HANDSHAKE || closing) {
                return;
            }
            connectionId = ackConnectionId;
            epoch = ackEpoch;
            heartbeatIntervalMs = interval != null && interval > 0 ? interval : 15_000L;
            heartbeatTimeoutMs = timeout != null && timeout > 0 ? timeout : 45_000L;
            lastHeartbeatAckNanos = System.nanoTime();
            reconnectAttempt = 0;
            cancelHandshakeLocked();
            state = State.ESTABLISHED;
        }
        log.info("gateway established connectionId={} epoch={}", ackConnectionId, ackEpoch);
        scheduleHeartbeat(gen);
        Thread.ofVirtual().name("v44-connected").start(() -> {
            try {
                eventPublisher.onConnected();
            } catch (RuntimeException failure) {
                log.warn("connected event catch-up failed: {}", failure.getClass().getSimpleName());
            }
        });
    }

    private void scheduleHeartbeat(long gen) {
        synchronized (stateLock) {
            if (gen != generation || state != State.ESTABLISHED || closing) {
                return;
            }
        }
        try {
            scheduler.schedule(() -> heartbeatTick(gen), heartbeatIntervalMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException rejected) {
            log.debug("heartbeat schedule rejected: {}", rejected.getMessage());
        }
    }

    private void heartbeatTick(long gen) {
        synchronized (stateLock) {
            if (gen != generation || state != State.ESTABLISHED || closing) {
                return;
            }
        }
        long elapsedMs = (System.nanoTime() - lastHeartbeatAckNanos) / 1_000_000L;
        if (elapsedMs > heartbeatTimeoutMs) {
            failConnection(gen, 4408, "HEARTBEAT_TIMEOUT");
            return;
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "heartbeat");
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        sendFrame(frame);
        scheduleHeartbeat(gen);
    }

    private void handleCatalogRequest(long gen, Map<String, Object> frame) {
        if (!matchesCurrent(frame)) {
            sendError(ErrorCodes.CONFLICT, "catalog.request connectionId/epoch 不是当前连接",
                    null, null);
            return;
        }
        Map<String, Object> response;
        try {
            response = catalogResponder.respond(frame);
        } catch (RuntimeException failure) {
            response = new LinkedHashMap<>();
            response.put("v", 1);
            response.put("type", "catalog.response");
            response.put("requestId", frame.get("requestId"));
            response.put("connectionId", connectionId);
            response.put("epoch", epoch);
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", "E_UNAVAILABLE");
            error.put("message", "operation catalog unavailable");
            response.put("error", error);
        }
        if (response == null) {
            return;
        }
        response.putIfAbsent("v", 1);
        response.putIfAbsent("type", "catalog.response");
        sendFrame(response);
    }

    private void handleCommandFrame(long gen, Map<String, Object> frame) {
        Consumer<Map<String, Object>> handler = commandHandler;
        String correlationId = frame.get("correlationId") instanceof String text
                ? text : null;
        String commandId = frame.get("commandId") instanceof String text ? text : null;
        // 字段缺失/类型错误交给 CommandDispatcher 统一返回 E_VALIDATION；
        // 字段存在但不匹配当前连接时返回 E_CONFLICT。
        boolean hasConnectionFields = frame.get("connectionId") instanceof String text
                && !text.isBlank()
                && frame.get("epoch") instanceof Number epochValue
                && epochValue.longValue() >= 1;
        if (!hasConnectionFields) {
            sendError(ErrorCodes.VALIDATION, "command 缺少或非法 connectionId/epoch",
                    correlationId, commandId);
            return;
        }
        if (!matchesCurrent(frame)) {
            sendError(ErrorCodes.CONFLICT, "connectionId/epoch 不是当前连接",
                    correlationId, commandId);
            return;
        }
        if (handler == null) {
            sendError(ErrorCodes.UNAVAILABLE, "命令处理器未就绪", correlationId, commandId);
            return;
        }
        handler.accept(frame);
    }

    private void handleSubscribe(long gen, Map<String, Object> frame) {
        if (!matchesCurrent(frame)) {
            sendError(ErrorCodes.CONFLICT, "subscribe connectionId/epoch 不是当前连接",
                    null, null);
            return;
        }
        String subscriptionId = frame.get("subscriptionId") instanceof String text && !text.isBlank()
                ? text : null;
        String streamId = frame.get("streamId") instanceof String text && !text.isBlank()
                ? text : null;
        if (subscriptionId == null || streamId == null) {
            sendError(ErrorCodes.VALIDATION, "subscribe 缺少 subscriptionId/streamId",
                    null, null);
            return;
        }
        Long sinceSeq = null;
        if (frame.get("sinceSeq") != null) {
            sinceSeq = longValue(frame.get("sinceSeq"));
            if (sinceSeq == null || sinceSeq < 0) {
                sendError(ErrorCodes.VALIDATION, "subscribe sinceSeq 必须是非负整数",
                        null, null);
                return;
            }
        }
        final String finalSubscriptionId = subscriptionId;
        final String finalStreamId = streamId;
        final Long finalSinceSeq = sinceSeq;
        eventPublisher.prepareSubscription(finalSubscriptionId);
        Thread.ofVirtual().name("v44-replay").start(() -> {
            try {
                eventPublisher.subscribe(finalSubscriptionId, finalStreamId, finalSinceSeq);
            } catch (RuntimeException failure) {
                log.warn("replay subscription failed subscription={}: {}",
                        finalSubscriptionId, failure.getClass().getSimpleName());
            }
        });
    }

    private void handleUnsubscribe(long gen, Map<String, Object> frame) {
        if (!matchesCurrent(frame)) {
            return;
        }
        String subscriptionId = frame.get("subscriptionId") instanceof String text
                ? text : null;
        if (subscriptionId != null) {
            eventPublisher.unsubscribe(subscriptionId);
        }
    }

    private void handleEventAck(long gen, Map<String, Object> frame) {
        if (!matchesCurrent(frame)) {
            return;
        }
        String streamId = frame.get("streamId") instanceof String text ? text : null;
        String eventId = frame.get("eventId") instanceof String text ? text : null;
        Long sequence = longValue(frame.get("sequence"));
        if (streamId != null && eventId != null && sequence != null && sequence > 0) {
            try {
                eventPublisher.onEventAck(streamId, eventId, sequence);
            } catch (RuntimeException failure) {
                log.warn("event_ack handling failed: {}", failure.getClass().getSimpleName());
            }
        }
    }

    private boolean matchesCurrent(Map<String, Object> frame) {
        String frameConnection = frame.get("connectionId") instanceof String text ? text : null;
        Long frameEpoch = longValue(frame.get("epoch"));
        return frameConnection != null && frameEpoch != null
                && isCurrent(frameConnection, frameEpoch);
    }

    private void sendError(String code, String message, String correlationId,
                           String commandId) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "error");
        frame.put("code", code);
        frame.put("message", message);
        frame.put("retryable", ErrorCodes.defaultRetryable(code));
        if (correlationId != null) {
            frame.put("correlationId", correlationId);
        }
        if (commandId != null) {
            frame.put("commandId", commandId);
        }
        String currentConnection = connectionId;
        if (currentConnection != null) {
            frame.put("connectionId", currentConnection);
            frame.put("epoch", epoch);
        }
        sendFrame(frame);
    }

    private void handleClosed(long gen, int code, String reason) {
        boolean wasEstablished = false;
        boolean stopReconnect = false;
        synchronized (stateLock) {
            if (gen != generation) {
                return;
            }
            cancelHandshakeLocked();
            if (code == 4401 || code == 4400 || code == 4409) {
                fatal = true;
                stopReconnect = true;
                if (reconnectTask != null) {
                    reconnectTask.cancel(false);
                    reconnectTask = null;
                }
                if (!closing) {
                    log.error("gateway closed fatally code={} reason={}", code, reason);
                }
            }
            if (state == State.ESTABLISHED) {
                wasEstablished = true;
            }
            state = State.DISCONNECTED;
            connectionId = null;
            epoch = 0;
            if (closing) {
                return;
            }
        }
        if (wasEstablished) {
            eventPublisher.onDisconnected();
        }
        if (stopReconnect || fatal) {
            return;
        }
        log.warn("gateway disconnected code={} reason={}", code, reason);
        scheduleReconnect(gen);
    }

    private void handleError(long gen, Throwable error) {
        if (gen != generation) {
            return;
        }
        log.warn("gateway transport error: {}", error.getClass().getSimpleName());
        failConnection(gen, 1011, "TRANSPORT_ERROR");
    }

    private void failConnection(long gen, int code, String reason) {
        boolean wasEstablished = false;
        synchronized (stateLock) {
            if (gen != generation || closing) {
                return;
            }
            if (state == State.DISCONNECTED) {
                return;
            }
            cancelHandshakeLocked();
            if (state == State.ESTABLISHED) {
                wasEstablished = true;
            }
            state = State.DISCONNECTED;
            connectionId = null;
            epoch = 0;
        }
        try {
            transport.close(code, reason);
        } catch (RuntimeException ignored) {
            // reconnect handles missing transport
        }
        if (wasEstablished) {
            eventPublisher.onDisconnected();
        }
        if (!fatal) {
            scheduleReconnect(gen);
        }
    }

    private void scheduleReconnect(long failedGen) {
        synchronized (stateLock) {
            if (closing || fatal || failedGen != generation
                    || state != State.DISCONNECTED) {
                return;
            }
            if (reconnectTask != null && !reconnectTask.isDone()) {
                return;
            }
            reconnectAttempt = Math.min(reconnectAttempt + 1, 20);
            long base = Math.max(1L, baseReconnectDelay.toMillis());
            long max = Math.max(base, maxReconnectDelay.toMillis());
            long shift = Math.min(reconnectAttempt - 1, 20);
            long delay = base * (1L << shift);
            if (delay <= 0 || delay > max) {
                delay = max;
            }
            if (jitter) {
                long spread = Math.max(1L, delay / 4);
                delay += ThreadLocalRandom.current().nextLong(spread + 1);
            }
            try {
                reconnectTask = scheduler.schedule(() -> {
                    synchronized (stateLock) {
                        if (closing || fatal || state != State.DISCONNECTED
                                || failedGen != generation) {
                            reconnectTask = null;
                            return;
                        }
                        reconnectTask = null;
                    }
                    connect();
                }, delay, TimeUnit.MILLISECONDS);
            } catch (RuntimeException rejected) {
                log.debug("reconnect schedule rejected: {}", rejected.getMessage());
            }
        }
    }

    private static Long longValue(Object value) {
        if (value instanceof Integer n) {
            return n.longValue();
        }
        if (value instanceof Long n) {
            return n;
        }
        if (value instanceof Short n) {
            return n.longValue();
        }
        if (value instanceof Byte n) {
            return n.longValue();
        }
        return null;
    }

    private final class Listener implements GatewayTransport.Listener {
        private final long gen;

        Listener(long gen) {
            this.gen = gen;
        }

        @Override
        public void onOpen() {
            handleOpen(gen);
        }

        @Override
        public void onFrame(Map<String, Object> frame) {
            handleFrame(gen, frame);
        }

        @Override
        public void onClosed(int code, String reason) {
            handleClosed(gen, code, reason);
        }

        @Override
        public void onError(Throwable error) {
            handleError(gen, error);
        }
    }
}
