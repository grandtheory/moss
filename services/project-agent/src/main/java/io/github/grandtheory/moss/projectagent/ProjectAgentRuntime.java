package io.github.grandtheory.moss.projectagent;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.grandtheory.lattice.sdk.auth.CredentialProvider;
import cn.grandtheory.lattice.sdk.node.LatticeNode;
import cn.grandtheory.lattice.sdk.node.WebSocketTransport;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.domain.AttentionPolicy;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.harness.UuidIdGenerator;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.catalog.CatalogResponder;
import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;
import io.github.grandtheory.moss.projectagent.events.EventProjector;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;
import io.github.grandtheory.moss.projectagent.events.EventRecorder;
import io.github.grandtheory.moss.projectagent.gateway.ProjectAgentProfile;
import io.github.grandtheory.moss.projectagent.health.HealthServer;
import io.github.grandtheory.moss.projectagent.ops.CommandDispatcher;
import io.github.grandtheory.moss.projectagent.ops.ProjectAgentOperations;
import io.github.grandtheory.moss.projectagent.turns.MossTurnExecutor;
import io.github.grandtheory.moss.projectagent.turns.SessionRecovery;
import io.github.grandtheory.moss.projectagent.turns.SessionTurnRunner;
import io.github.grandtheory.moss.projectagent.turns.TurnExecutor;

/** Project Agent 进程装配：搬入的 Moss core + operations + 事件 + Lattice SDK Node + 健康端点。 */
public final class ProjectAgentRuntime implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ProjectAgentRuntime.class);

    private final ProjectAgentConfig config;
    private final MossAssembly assembly;
    private final InstanceIdentity identity;
    private final LatticeNode node;
    private final HealthServer healthServer;
    private final SessionTurnRunner turnRunner;
    private final CommandDispatcher dispatcher;
    private final SessionRecovery recovery;
    private final AtomicBoolean closing;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ProjectAgentRuntime(ProjectAgentConfig config, MossAssembly assembly,
                                InstanceIdentity identity, LatticeNode node,
                                HealthServer healthServer, SessionTurnRunner turnRunner,
                                CommandDispatcher dispatcher, SessionRecovery recovery,
                                AtomicBoolean closing) {
        this.config = config;
        this.assembly = assembly;
        this.identity = identity;
        this.node = node;
        this.healthServer = healthServer;
        this.turnRunner = turnRunner;
        this.dispatcher = dispatcher;
        this.recovery = recovery;
        this.closing = closing;
    }

    /** 按启动顺序装配并开始连接 Gateway。 */
    public static ProjectAgentRuntime start(ProjectAgentConfig config) {
        return start(config, null, Duration.ofSeconds(1), Duration.ofSeconds(30), true,
                Duration.ofSeconds(10));
    }

    /** Package-private test entry: inject an SDK WebSocketTransport and reconnect/handshake timings. */
    static ProjectAgentRuntime start(ProjectAgentConfig config, WebSocketTransport transport,
                                     Duration baseReconnect, Duration maxReconnect,
                                     boolean jitter, Duration handshakeTimeout) {
        MossAssembly assembly = null;
        HealthServer healthServer = null;
        LatticeNode node = null;
        try {
            final MossAssembly active = MossAssembly.open(config.moss());
            assembly = active;
            active.server().start();

            var context = active.server().resolve(
                    config.moss().tenantId(), config.moss().identityProvider(),
                    config.moss().accountId(), "Project Agent");
            RuntimeLocation location = active.provisionWorkspace(context);
            Principal principal = context.principal();
            SessionScope scope = new SessionScope(
                    context.tenant().tenantId(), principal.principalId(),
                    context.workspace().workspaceId(), context.agent().agentId());
            InstanceIdentity identity = new InstanceIdentity(
                    context.tenant().tenantId(), principal.principalId(),
                    context.workspace().workspaceId(), context.agent().agentId());

            assembly.attentionPolicyService().register(principal, "moss.project-agent",
                    List.of(new AttentionPolicy("moss.project-agent", "TODO", true, null, null)));

            Clock clock = Clock.system();
            UuidIdGenerator ids = new UuidIdGenerator();
            ensureMain(assembly, scope, ids, clock);

            EventProjector projector = new EventProjector(assembly.attentionService(), principal);
            EventPublisher publisher = new EventPublisher(
                    assembly.workbenchEventService(), projector,
                    sessionId -> active.sessionService().find(sessionId)
                            .filter(session -> session.scope().equals(scope))
                            .isPresent());
            EventRecorder recorder = new EventRecorder(
                    assembly.workbenchEventService(), publisher, clock, ids, identity);
            assembly.attentionService().setEventListener(publisher::onEvent);
            TurnExecutor executor = new MossTurnExecutor(assembly.server());
            Path workspaceRoot = location.workspaceRoot();
            SessionTurnRunner turnRunner = new SessionTurnRunner(
                    executor, assembly.sessionService(), assembly.taskService(),
                    assembly.workbenchEventService(), recorder, identity, workspaceRoot);
            ProjectAgentOperations operations = new ProjectAgentOperations(
                    identity, principal, context.workspace(), assembly.taskService(),
                    assembly.sessionService(), assembly.attentionService(),
                    assembly.workbenchEventService(), turnRunner, recorder, ids, clock,
                    () -> active.server().requireLiveIdentity(context));
            SessionRecovery recovery = new SessionRecovery(
                    assembly.sessionService(), assembly.taskService(),
                    assembly.workbenchEventService(), recorder, identity);
            recovery.recoverDanglingTurns();

            AtomicBoolean closing = new AtomicBoolean(false);
            CatalogResponder catalogResponder = new CatalogResponder(
                    config.sourcePolicy(), () -> !closing.get());
            CommandDispatcher dispatcher = new CommandDispatcher(
                    config.sourcePolicy(), operations, clock);
            LatticeNode.Builder nodeBuilder = LatticeNode.builder()
                    .gatewayUrl(config.gatewayUrl())
                    .credential(CredentialProvider.staticToken(config.agentToken()))
                    .profile(ProjectAgentProfile.build(config, identity))
                    .catalogHandler(catalogResponder)
                    .commandHandler(dispatcher)
                    .eventReplayHandler(publisher)
                    .reconnect(baseReconnect, maxReconnect, jitter)
                    .handshakeTimeout(handshakeTimeout)
                    .maxBufferedEvents(10_000);
            if (transport != null) {
                nodeBuilder.transport(transport);
            }
            node = nodeBuilder.build();
            publisher.bind(node::publish);

            if (config.healthPort() != null) {
                healthServer = new HealthServer(config.agentId(), config.healthPort(),
                        () -> active.server().health().storesOk(), node,
                        closing::get, Instant.now());
                try {
                    healthServer.start();
                } catch (IOException failure) {
                    throw new IllegalStateException("健康端点启动失败", failure);
                }
            }
            ProjectAgentRuntime runtime = new ProjectAgentRuntime(
                    config, assembly, identity, node, healthServer, turnRunner,
                    dispatcher, recovery, closing);
            node.start();
            log.info("project agent started agentId={} principalId={} gatewayHost={}",
                    config.agentId(), identity.principalId(), config.gatewayUrl().getHost());
            return runtime;
        } catch (RuntimeException | Error failure) {
            if (node != null) {
                try {
                    node.close();
                } catch (RuntimeException ignored) {
                    // preserve original failure
                }
            }
            if (healthServer != null) {
                try {
                    healthServer.close();
                } catch (RuntimeException ignored) {
                    // preserve original failure
                }
            }
            if (assembly != null) {
                try {
                    assembly.close();
                } catch (RuntimeException ignored) {
                    // preserve original failure
                }
            }
            throw failure;
        }
    }

    private static void ensureMain(MossAssembly assembly, SessionScope scope,
                                   UuidIdGenerator ids, Clock clock) {
        if (assembly.sessionService().findMain(scope.tenantId(), scope.principalId())
                .isEmpty()) {
            assembly.sessionService().adoptRoot(scope, ids.next("s_"), clock.now());
        }
    }

    public LatticeNode node() {
        return node;
    }

    public HealthServer healthServer() {
        return healthServer;
    }

    public SessionTurnRunner turnRunner() {
        return turnRunner;
    }

    public InstanceIdentity identity() {
        return identity;
    }

    public ProjectAgentConfig config() {
        return config;
    }

    public boolean isClosing() {
        return closing.get();
    }

    @Override
    public void close() {
        closing.set(true);
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Duration grace = config.moss().shutdownGrace();
        if (grace == null || grace.isNegative()) {
            grace = Duration.ofSeconds(5);
        }
        // 契约 §8：停止接收新命令 → 等在途命令/DSH 轮次收口（尽力持久化并发送终态）
        // → 最后关闭 Gateway 与存储，避免终态事件写入竞态或无法发送。
        dispatcher.beginShutdown();
        if (!dispatcher.awaitIdle(grace)) {
            log.warn("command dispatcher still active after close grace agentId={}",
                    config.agentId());
        }
        try {
            assembly.server().close(grace);
        } catch (RuntimeException failure) {
            log.warn("moss server close failed: {}", failure.getMessage());
        }
        if (!turnRunner.awaitIdle(grace)) {
            log.warn("turn runner still active after close grace agentId={}", config.agentId());
        }
        node.close();
        try {
            assembly.close();
        } catch (RuntimeException failure) {
            log.warn("moss assembly close failed: {}", failure.getMessage());
        }
        if (healthServer != null) {
            healthServer.close();
        }
        log.info("project agent closed agentId={}", config.agentId());
    }
}
