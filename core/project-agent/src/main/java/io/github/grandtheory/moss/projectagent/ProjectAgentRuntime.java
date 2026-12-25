package io.github.grandtheory.moss.projectagent;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.domain.AttentionPolicy;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.harness.UuidIdGenerator;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.catalog.CatalogResponder;
import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;
import io.github.grandtheory.moss.projectagent.events.EventProjector;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;
import io.github.grandtheory.moss.projectagent.events.EventRecorder;
import io.github.grandtheory.moss.projectagent.gateway.GatewayClient;
import io.github.grandtheory.moss.projectagent.gateway.JdkWebSocketTransport;
import io.github.grandtheory.moss.projectagent.health.HealthServer;
import io.github.grandtheory.moss.projectagent.ops.CommandDispatcher;
import io.github.grandtheory.moss.projectagent.ops.ProjectAgentOperations;
import io.github.grandtheory.moss.projectagent.turns.MossTurnExecutor;
import io.github.grandtheory.moss.projectagent.turns.SessionRecovery;
import io.github.grandtheory.moss.projectagent.turns.SessionTurnRunner;
import io.github.grandtheory.moss.projectagent.turns.TurnExecutor;

/** Project Agent 进程装配：核心 MossAssembly + operations + 事件 + Gateway + 健康端点。 */
public final class ProjectAgentRuntime implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ProjectAgentRuntime.class);

    private final ProjectAgentConfig config;
    private final MossAssembly assembly;
    private final InstanceIdentity identity;
    private final GatewayClient gatewayClient;
    private final HealthServer healthServer;
    private final SessionTurnRunner turnRunner;
    private final CommandDispatcher dispatcher;
    private final SessionRecovery recovery;
    private final AtomicBoolean closing;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ProjectAgentRuntime(ProjectAgentConfig config, MossAssembly assembly,
                                InstanceIdentity identity, GatewayClient gatewayClient,
                                HealthServer healthServer, SessionTurnRunner turnRunner,
                                CommandDispatcher dispatcher, SessionRecovery recovery,
                                AtomicBoolean closing) {
        this.config = config;
        this.assembly = assembly;
        this.identity = identity;
        this.gatewayClient = gatewayClient;
        this.healthServer = healthServer;
        this.turnRunner = turnRunner;
        this.dispatcher = dispatcher;
        this.recovery = recovery;
        this.closing = closing;
    }

    /** 按启动顺序装配并开始连接 Gateway。 */
    public static ProjectAgentRuntime start(ProjectAgentConfig config) {
        MossAssembly assembly = null;
        HealthServer healthServer = null;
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
            // AttentionService（含审批/到期扫描）提交后的事件统一交给 EventPublisher 实时投影。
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
            GatewayClient client = new GatewayClient(config, identity, catalogResponder,
                    publisher, new JdkWebSocketTransport());
            CommandDispatcher dispatcher = new CommandDispatcher(
                    config.sourcePolicy(), operations, client, clock);
            client.setCommandHandler(dispatcher::handleCommand);
            publisher.bind(client);

            if (config.healthPort() != null) {
                healthServer = new HealthServer(config.agentId(), config.healthPort(),
                        () -> active.server().health().storesOk(), client,
                        closing::get, Instant.now());
                try {
                    healthServer.start();
                } catch (IOException failure) {
                    throw new IllegalStateException("健康端点启动失败", failure);
                }
            }
            ProjectAgentRuntime runtime = new ProjectAgentRuntime(
                    config, assembly, identity, client, healthServer, turnRunner,
                    dispatcher, recovery, closing);
            client.start();
            log.info("project agent started agentId={} principalId={} gatewayHost={}",
                    config.agentId(), identity.principalId(), config.gatewayUrl().getHost());
            return runtime;
        } catch (RuntimeException | Error failure) {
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

    public GatewayClient gatewayClient() {
        return gatewayClient;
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
        gatewayClient.close();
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
