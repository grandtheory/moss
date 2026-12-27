package io.github.grandtheory.moss.portal.localagent;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import cn.grandtheory.lattice.sdk.model.AgentDescriptor;
import cn.grandtheory.lattice.sdk.model.AgentEvent;
import cn.grandtheory.lattice.sdk.model.AgentProfile;
import cn.grandtheory.lattice.sdk.model.AgentRelation;
import cn.grandtheory.lattice.sdk.model.CommandOptions;
import cn.grandtheory.lattice.sdk.model.CommandOutcome;
import cn.grandtheory.lattice.sdk.model.OperationSummary;
import cn.grandtheory.lattice.sdk.model.RelationStatus;
import cn.grandtheory.lattice.sdk.model.RelationType;
import cn.grandtheory.lattice.sdk.node.NodeState;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEvent;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

/** v47 本地 Agent 测试替身与本地假 Lattice admin/节点。 */
final class LocalAgentTestSupport {

    private LocalAgentTestSupport() {
    }

    static LocalAgentProperties props(String httpUrl) {
        return new LocalAgentProperties(
                true,
                new LocalAgentProperties.Lattice(
                        httpUrl, "ws://127.0.0.1:1/ws/agent-gateway",
                        "caller-secret-token", "admin-secret-token"),
                Duration.ofSeconds(2),
                Duration.ofSeconds(2),
                Duration.ofMinutes(15),
                Duration.ofSeconds(30),
                new LocalAgentProperties.Stream(
                        Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30)));
    }

    static LocalAgentProperties props(String httpUrl, Duration connect, Duration request,
                                      Duration idle, Duration reap, Duration revalidate,
                                      Duration heartbeat, Duration streamTimeout) {
        return new LocalAgentProperties(
                true,
                new LocalAgentProperties.Lattice(
                        httpUrl, "ws://127.0.0.1:1/ws/agent-gateway",
                        "caller-secret-token", "admin-secret-token"),
                connect, request, idle, reap,
                new LocalAgentProperties.Stream(revalidate, heartbeat, streamTimeout));
    }

    static LocalAgentProperties disabled() {
        return new LocalAgentProperties(false,
                new LocalAgentProperties.Lattice("", "", "", ""),
                Duration.ofSeconds(2), Duration.ofSeconds(2),
                Duration.ofMinutes(15), Duration.ofSeconds(30),
                new LocalAgentProperties.Stream(
                        Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30)));
    }

    static AgentDescriptor descriptor(String agentId, String displayName, String health,
                                      String agentType, Instant revokedAt) {
        return new AgentDescriptor(agentId, agentType, "project-agent:test", displayName,
                "测试本地 Agent", null, "v1", "v1", Map.of(), true, health,
                Instant.parse("2026-12-27T00:00:00Z"), Instant.parse("2026-12-27T00:00:00Z"),
                revokedAt, Map.of());
    }

    static AgentDescriptor projectAgent(String agentId, String displayName, String health) {
        return descriptor(agentId, displayName, health,
                MainAgentProfileFactory.PROJECT_AGENT_TYPE, null);
    }

    static AgentRelation relation(String id, String from, String to, RelationStatus status) {
        return new AgentRelation(id, RelationType.PEER, from, to, status, Map.of(),
                Instant.parse("2026-12-27T00:00:00Z"), Instant.parse("2026-12-27T00:00:00Z"), null);
    }

    static MossPortalProperties portalProperties() {
        return new MossPortalProperties("t_default", "Default", null, "moss", "moss",
                "http://localhost:8080", Duration.ofDays(7), null, null, null, null,
                null, null);
    }

    static MossOidcUser user(String principalId) {
        Principal principal = new Principal(principalId, "t_default", PrincipalKind.HUMAN,
                null, "用户" + principalId, 32100, PrincipalStatus.ACTIVE);
        PrincipalContext identity = mock(PrincipalContext.class);
        when(identity.principal()).thenReturn(principal);
        MossOidcUser user = mock(MossOidcUser.class);
        when(user.identity()).thenReturn(identity);
        return user;
    }

    static final class AuditCollector implements io.github.grandtheory.moss.application.port.PortalEventStore {
        final List<PortalEvent> events = new CopyOnWriteArrayList<>();
        private final AtomicInteger seq = new AtomicInteger();

        PortalAuditService service() {
            return new PortalAuditService(this, prefix -> prefix + seq.incrementAndGet(),
                    () -> Instant.parse("2026-12-27T10:00:00Z"));
        }

        @Override
        public void append(PortalEvent event) {
            events.add(event);
        }
    }

    static final class FakeCaller implements LocalAgentCaller {

        final Map<String, List<AgentRelation>> relations = new ConcurrentHashMap<>();
        final Map<String, AgentDescriptor> descriptors = new ConcurrentHashMap<>();
        final Map<String, List<OperationSummary>> help = new ConcurrentHashMap<>();
        final List<String> relationCalls = new CopyOnWriteArrayList<>();
        final List<String> describeCalls = new CopyOnWriteArrayList<>();
        final List<String> helpCalls = new CopyOnWriteArrayList<>();
        final List<StreamCall> streamCalls = new CopyOnWriteArrayList<>();
        volatile LocalAgentException relationsFailure;
        final AtomicInteger relationsNotFoundRemaining = new AtomicInteger();
        volatile LocalAgentException describeFailure;
        volatile LocalAgentException helpFailure;
        final AtomicInteger streamOpenCount = new AtomicInteger();

        @Override
        public List<AgentRelation> relations(String agentId, RelationType type) {
            relationCalls.add(agentId);
            if (relationsFailure != null) {
                throw relationsFailure;
            }
            if (relationsNotFoundRemaining.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
                throw LocalAgentException.notFound();
            }
            return relations.getOrDefault(agentId, List.of());
        }

        @Override
        public AgentDescriptor describe(String agentId) {
            describeCalls.add(agentId);
            if (describeFailure != null) {
                throw describeFailure;
            }
            AgentDescriptor descriptor = descriptors.get(agentId);
            if (descriptor == null) {
                throw LocalAgentException.notFound();
            }
            return descriptor;
        }

        @Override
        public List<OperationSummary> help(String agentId) {
            helpCalls.add(agentId);
            if (helpFailure != null) {
                throw helpFailure;
            }
            return help.getOrDefault(agentId, List.of(
                    summary("project.list"), summary("project.get"),
                    summary("session.list"), summary("session.get"), summary("todo.list")));
        }

        @Override
        public LocalAgentStream streamEvents(String agentId, String streamId, long sinceSeq,
                                             Consumer<AgentEvent> listener) {
            streamOpenCount.incrementAndGet();
            StreamCall call = new StreamCall(agentId, streamId, sinceSeq, listener);
            streamCalls.add(call);
            return call.stream;
        }

        StreamCall lastStream() {
            return streamCalls.get(streamCalls.size() - 1);
        }

        static OperationSummary summary(String name) {
            return new OperationSummary(name, "v1", name, "READ", List.of(), true, Map.of());
        }
    }

    static final class StreamCall {
        final String agentId;
        final String streamId;
        final long sinceSeq;
        final Consumer<AgentEvent> listener;
        final FakeStream stream = new FakeStream();

        StreamCall(String agentId, String streamId, long sinceSeq, Consumer<AgentEvent> listener) {
            this.agentId = agentId;
            this.streamId = streamId;
            this.sinceSeq = sinceSeq;
            this.listener = listener;
        }

        void emit(AgentEvent event) {
            listener.accept(event);
        }
    }

    static final class FakeStream implements LocalAgentStream {
        final CountDownLatch ended = new CountDownLatch(1);
        volatile boolean closed;
        volatile String errorCode;

        @Override
        public boolean awaitTermination(Duration timeout) throws InterruptedException {
            return ended.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public String errorCode() {
            return errorCode;
        }

        @Override
        public void close() {
            closed = true;
            ended.countDown();
        }

        void finish(String code) {
            errorCode = code;
            ended.countDown();
        }
    }

    static final class FakeNode implements MainAgentNode {
        volatile NodeState state = NodeState.DISCONNECTED;
        volatile boolean closed;
        volatile boolean neverEstablishes;
        final List<Invocation> invocations = new CopyOnWriteArrayList<>();
        volatile Function<Invocation, CompletableFuture<CommandOutcome>> handler =
                call -> CompletableFuture.completedFuture(success(Map.of()));

        @Override
        public void start() {
            if (!closed && !neverEstablishes && state == NodeState.DISCONNECTED) {
                state = NodeState.ESTABLISHED;
            }
        }

        @Override
        public boolean isEstablished() {
            return state == NodeState.ESTABLISHED && !closed;
        }

        @Override
        public NodeState state() {
            return state;
        }

        @Override
        public CompletableFuture<CommandOutcome> invoke(String targetAgentId, String operation,
                                                        Map<String, Object> args,
                                                        CommandOptions options) {
            Invocation call = new Invocation(targetAgentId, operation, Map.copyOf(args), options);
            invocations.add(call);
            return handler.apply(call);
        }

        @Override
        public void close() {
            closed = true;
            state = NodeState.STOPPED;
        }

        void stop() {
            state = NodeState.STOPPED;
        }
    }

    static final class Invocation {
        final String targetAgentId;
        final String operation;
        final Map<String, Object> args;
        final CommandOptions options;

        Invocation(String targetAgentId, String operation, Map<String, Object> args,
                   CommandOptions options) {
            this.targetAgentId = targetAgentId;
            this.operation = operation;
            this.args = args;
            this.options = options;
        }
    }

    static final class FakeNodeFactory implements MainAgentNodeFactory {
        final List<FakeNode> nodes = new CopyOnWriteArrayList<>();
        final List<String> tokens = new CopyOnWriteArrayList<>();
        final List<AgentProfile> profiles = new CopyOnWriteArrayList<>();
        volatile boolean failCreate;
        final AtomicInteger stopOnStart = new AtomicInteger();
        final AtomicInteger neverEstablishOnCreate = new AtomicInteger();
        final AtomicInteger createCount = new AtomicInteger();
        volatile boolean hangAfterFirstCreate;
        volatile Function<Invocation, CompletableFuture<CommandOutcome>> handler;

        @Override
        public MainAgentNode create(AgentProfile profile, java.util.function.Supplier<String> credentialToken) {
            if (failCreate) {
                throw LocalAgentException.unavailable("create failed");
            }
            profiles.add(profile);
            tokens.add(credentialToken.get());
            FakeNode node = new FakeNode();
            if (stopOnStart.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
                node.state = NodeState.STOPPED;
            }
            if (neverEstablishOnCreate.getAndUpdate(value -> Math.max(0, value - 1)) > 0
                    || (hangAfterFirstCreate && createCount.incrementAndGet() > 1)) {
                node.neverEstablishes = true;
            }
            if (handler != null) {
                node.handler = handler;
            }
            nodes.add(node);
            return node;
        }

        FakeNode last() {
            return nodes.get(nodes.size() - 1);
        }
    }

    static CommandOutcome success(Map<String, Object> payload) {
        return new CommandOutcome("cmd-1", "corr-1", "SUCCEEDED", false,
                Map.of("accepted", true, "result", payload), null, null, null);
    }

    static CommandOutcome failure(String code, String message) {
        return new CommandOutcome("cmd-1", "corr-1", "FAILED", false,
                Map.of("accepted", false, "error", Map.of("code", code, "message", message)),
                code, message, null);
    }

    static AgentEvent event(String streamId, long sequence, String type,
                            Map<String, Object> payload) {
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("eventId", "evt-" + sequence);
        inner.put("streamId", streamId);
        inner.put("sequence", sequence);
        inner.put("type", type);
        inner.put("occurredAt", "2026-12-27T09:14:00Z");
        inner.put("payload", payload == null ? Map.of() : payload);
        return new AgentEvent("evt-" + sequence, streamId, sequence, "cmd-1", "corr-1",
                inner, Instant.parse("2026-12-27T09:14:00Z"));
    }

    static final class FakeAdminServer implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger registerStatus = new AtomicInteger(200);
        final AtomicInteger rotateStatus = new AtomicInteger(200);
        final AtomicInteger rotateCount = new AtomicInteger();
        final AtomicInteger registerCount = new AtomicInteger();
        final List<String> adminHeaders = new CopyOnWriteArrayList<>();
        final List<String> registerAgentIds = new CopyOnWriteArrayList<>();
        final List<String> requestBodies = new CopyOnWriteArrayList<>();
        final java.util.Set<String> registered = ConcurrentHashMap.newKeySet();
        volatile String rotateToken = "node-token-1";

        FakeAdminServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v1/admin/instances", this::handle);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            String token = exchange.getRequestHeaders().getFirst("X-Admin-Token");
            if (token != null) {
                adminHeaders.add(token);
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if ("POST".equals(exchange.getRequestMethod()) && path.endsWith("/credentials/rotate")) {
                rotateCount.incrementAndGet();
                int status = rotateStatus.get();
                if (status != 200) {
                    respond(exchange, status, "{\"error\":{\"code\":\"E_UNAVAILABLE\"}}");
                    return;
                }
                String agentId = path.substring(
                        "/api/v1/admin/instances/".length(),
                        path.length() - "/credentials/rotate".length());
                respond(exchange, 200, "{\"credentialId\":\"cred-1\",\"agentId\":\""
                        + agentId + "\",\"token\":\"" + rotateToken + "\","
                        + "\"issuedAt\":\"2026-12-27T00:00:00Z\",\"expiresAt\":null}");
                return;
            }
            if ("POST".equals(exchange.getRequestMethod()) && path.equals("/api/v1/admin/instances")) {
                registerCount.incrementAndGet();
                requestBodies.add(body);
                String agentId = extract(body, "agentId");
                registerAgentIds.add(agentId);
                int status = registerStatus.get();
                if (status == 200 && !registered.add(agentId)) {
                    status = 409;
                }
                if (status != 200 && status != 409) {
                    respond(exchange, status, "{\"error\":{\"code\":\"E_UNAVAILABLE\"}}");
                    return;
                }
                if (status == 409) {
                    respond(exchange, 409, "{\"error\":{\"code\":\"E_CONFLICT\"}}");
                    return;
                }
                respond(exchange, 200, "{\"agentId\":\"" + agentId
                        + "\",\"agentType\":\"moss.main-agent\",\"listed\":false,"
                        + "\"registeredAt\":\"2026-12-27T00:00:00Z\"}");
                return;
            }
            respond(exchange, 404, "{\"error\":{\"code\":\"E_NOT_FOUND\"}}");
        }

        private static String extract(String body, String key) {
            String marker = "\"" + key + "\":\"";
            int start = body.indexOf(marker);
            if (start < 0) {
                return "";
            }
            start += marker.length();
            int end = body.indexOf('"', start);
            return end < 0 ? "" : body.substring(start, end);
        }

        private static void respond(HttpExchange exchange, int status, String body)
                throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    static final class Runtime implements AutoCloseable {
        final LocalAgentProperties properties;
        final FakeAdminServer adminServer;
        final LocalAgentAdminClient admin;
        final FakeCaller caller;
        final FakeNodeFactory nodeFactory;
        final AuditCollector auditCollector;
        final LocalAgentAudit audit;
        final MainAgentNodeManager nodeManager;
        final LocalAgentAuthorizer authorizer;
        final ReadOnlyOperationService operations;
        final LocalAgentService service;
        final LocalAgentSseService sse;

        Runtime(LocalAgentProperties properties, FakeAdminServer adminServer, FakeCaller caller)
                throws IOException {
            this.properties = properties;
            this.adminServer = adminServer;
            this.admin = new LocalAgentAdminClient(properties);
            this.caller = caller;
            this.nodeFactory = new FakeNodeFactory();
            this.auditCollector = new AuditCollector();
            this.audit = new LocalAgentAudit(auditCollector.service());
            this.nodeManager = new MainAgentNodeManager(properties, admin, caller, nodeFactory);
            this.authorizer = new LocalAgentAuthorizer(properties, caller, audit, nodeManager);
            this.operations = new ReadOnlyOperationService(
                    properties, authorizer, nodeManager, audit);
            this.service = new LocalAgentService(properties, authorizer, operations, caller);
            this.sse = new LocalAgentSseService(properties, authorizer, caller, audit);
        }

        static Runtime create(LocalAgentProperties properties, FakeCaller caller)
                throws IOException {
            FakeAdminServer server = new FakeAdminServer();
            properties = withAdminUrl(properties, server.baseUrl());
            Runtime runtime = new Runtime(properties, server, caller);
            return runtime;
        }

        private static LocalAgentProperties withAdminUrl(LocalAgentProperties p, String url) {
            return new LocalAgentProperties(p.enabled(),
                    new LocalAgentProperties.Lattice(url, p.lattice().gatewayUrl(),
                            p.lattice().callerToken(), p.lattice().adminToken()),
                    p.connectTimeout(), p.requestTimeout(), p.nodeIdle(), p.nodeReapInterval(),
                    new LocalAgentProperties.Stream(p.stream().revalidateInterval(),
                            p.stream().heartbeatInterval(), p.stream().timeout()));
        }

        @Override
        public void close() {
            sse.close();
            nodeManager.close();
            adminServer.close();
        }
    }

    static List<String> texts(List<PortalEvent> events, io.github.grandtheory.moss.application.audit.PortalEventType type) {
        List<String> out = new ArrayList<>();
        for (PortalEvent event : events) {
            if (event.type() == type) {
                out.add(event.detail());
            }
        }
        return out;
    }
}
