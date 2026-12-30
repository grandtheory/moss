package io.github.grandtheory.moss.harness;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import io.github.grandtheory.moss.application.AssignmentException;
import io.github.grandtheory.moss.application.AssignmentService;
import io.github.grandtheory.moss.application.ConfirmationException;
import io.github.grandtheory.moss.application.ConfirmationService;
import io.github.grandtheory.moss.application.LocalFileService;
import io.github.grandtheory.moss.application.MainWakeupService;
import io.github.grandtheory.moss.application.NodeAssignmentService;
import io.github.grandtheory.moss.application.NodeDirectoryService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.NodePolicy;
import io.github.grandtheory.moss.application.NodePreferenceService;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.AttentionEnvelope;
import io.github.grandtheory.moss.application.AttentionAccessException;
import io.github.grandtheory.moss.application.AttentionNotFoundException;
import io.github.grandtheory.moss.application.AttentionPolicyException;
import io.github.grandtheory.moss.application.AttentionPolicyService;
import io.github.grandtheory.moss.application.AttentionService;
import io.github.grandtheory.moss.application.NotificationService;
import io.github.grandtheory.moss.application.AttentionTransitionException;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.PromptPreferencesDraft;
import io.github.grandtheory.moss.application.PromptPreferencesService;
import io.github.grandtheory.moss.application.ResultPackService;
import io.github.grandtheory.moss.application.SessionBranchException;
import io.github.grandtheory.moss.application.SessionPendingException;
import io.github.grandtheory.moss.application.SessionProject;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.SessionStateProjector;
import io.github.grandtheory.moss.application.TaskService;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.WorkerFlow;
import io.github.grandtheory.moss.application.audit.WebTurn;
import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.application.port.AttentionQuery;
import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.port.WebTurnStore;
import io.github.grandtheory.moss.application.toolguard.ToolActor;
import io.github.grandtheory.moss.application.toolguard.ToolDecision;
import io.github.grandtheory.moss.application.toolguard.ToolGuardException;
import io.github.grandtheory.moss.application.toolguard.ToolGuardService;
import io.github.grandtheory.moss.application.toolguard.ToolRequest;
import io.github.grandtheory.moss.application.toolguard.TurnLedger;
import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentDelivery;
import io.github.grandtheory.moss.domain.AssignmentMode;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.AssignmentReportKind;
import io.github.grandtheory.moss.domain.AssignmentStage;
import io.github.grandtheory.moss.domain.ConfirmationKind;
import io.github.grandtheory.moss.domain.ConfirmationProposal;
import io.github.grandtheory.moss.domain.ConfirmationResult;
import io.github.grandtheory.moss.domain.ConfirmationStatus;
import io.github.grandtheory.moss.domain.ConfirmationTarget;
import io.github.grandtheory.moss.domain.MainWakeup;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionKinds;
import io.github.grandtheory.moss.domain.AttentionPolicy;
import io.github.grandtheory.moss.domain.AttentionState;
import io.github.grandtheory.moss.domain.FormattingStyle;
import io.github.grandtheory.moss.domain.PromptLanguage;
import io.github.grandtheory.moss.domain.PromptPreferences;
import io.github.grandtheory.moss.domain.ResponseStyle;
import io.github.grandtheory.moss.domain.ResultPack;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventSource;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionState;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.TenancyAccessException;

/**
 * Moss Web Control：Node Web Host 使用的回环内部端点。
 *
 * <p>只绑 {@code 127.0.0.1}，用进程级 service token 认证；浏览器从不接触它。
 * 单 Principal、单当前会话：{@code enter} 建立归属链，{@code session/new} 结束旧会话
 * 再进入，{@code prompt} 直接跑 {@link MossServer#submit}。
 *
 * <p>首期 {@code prompt} 是阻塞的；Node 侧立即回 {@code accepted}，完成后把最终
 * assistant 消息推给浏览器。
 */
public final class MossWebControl implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MossWebControl.class);
    private static final int MAX_BODY = 256 * 1024;
    private static final int RESULT_SUMMARY_MAX_CHARS = 2000;
    private static final int RESULT_ARTIFACT_MAX = 50;
    private static final int ATTENTION_BODY_MAX_CHARS = 2000;
    /** 清理请求可能早于 DSH 的 session/created 采纳；墓碑保留一段时间。 */
    private static final Duration DISCARD_TTL = Duration.ofMinutes(10);

    private final MossServer server;
    private final String tenantId;
    private final String provider;
    private final String accountId;
    private final String displayName;
    private final String serviceToken;
    private final ToolGuardService toolGuard;
    private final TurnLedger turnLedger;
    private final WebTurnStore webTurns;
    private final TaskService tasks;
    private final AttentionService attention;
    private final AttentionPolicyService attentionPolicies;
    private final ResultPackService results;
    private final WorkbenchEventService events;
    private final SessionService sessions;
    private final PromptPreferencesService promptPreferences;
    private final NotificationService notifications;
    private final AssignmentService assignments;
    private final NodeRegistryService nodeRegistry;
    private final NodePreferenceService nodePreferences;
    private final NodeDirectoryService nodeDirectories;
    private final ConfirmationService confirmations;
    private final NodeAssignmentService nodeAssignments;
    private final MainWakeupService mainWakeups;
    private final LocalFileService localFiles;
    private final NodePolicy nodePolicy;
    private volatile WorkerFlow workerFlow;
    private final java.util.Map<String, Boolean> turnWaitingInput = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = JsonMapper.builder().build();

    private final AtomicReference<TenancyContext> context = new AtomicReference<>();
    private final AtomicReference<PrincipalContext> identity = new AtomicReference<>();
    private final AtomicReference<RuntimeInfo> runtime = new AtomicReference<>();
    private final AtomicReference<Path> workspaceRoot = new AtomicReference<>();
    private final ConcurrentHashMap<String, String> turnIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> activeTurns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> discardedSessions = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final Object entering = new Object();

    /** Host 上报的最小身份；不创建 Session，Session 在 P2 由 DSH 事件采纳。 */
    record RuntimeInfo(String runtimeId, long pid, String profile) {
    }

    private HttpServer http;
    private ExecutorService executor;
    private ScheduledExecutorService expiry;

    /**
     * @param server - 已启动的 Moss 宿主
     * @param tenantId - 固定租户
     * @param provider - Principal 来源（配置的 account provider）
     * @param accountId - Principal externalId
     * @param displayName - 浏览器入口展示名
     * @param serviceToken - Node 持有的进程级 token
     */
    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken) {
        this(server, tenantId, provider, accountId, displayName, serviceToken,
                null, null, null, null, null, null, null, null);
    }

    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken,
                          ToolGuardService toolGuard, TurnLedger turnLedger,
                          WebTurnStore webTurns) {
        this(server, tenantId, provider, accountId, displayName, serviceToken,
                toolGuard, turnLedger, webTurns, null, null, null, null, null);
    }

    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken,
                          ToolGuardService toolGuard, TurnLedger turnLedger,
                          WebTurnStore webTurns, TaskService tasks,
                          AttentionService attention, ResultPackService results,
                          WorkbenchEventService events, SessionService sessions) {
        this(server, tenantId, provider, accountId, displayName, serviceToken,
                toolGuard, turnLedger, webTurns, tasks, attention, results,
                events, sessions, null);
    }

    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken,
                          ToolGuardService toolGuard, TurnLedger turnLedger,
                          WebTurnStore webTurns, TaskService tasks,
                          AttentionService attention, ResultPackService results,
                          WorkbenchEventService events, SessionService sessions,
                          AttentionPolicyService attentionPolicies) {
        this(server, tenantId, provider, accountId, displayName, serviceToken,
                toolGuard, turnLedger, webTurns, tasks, attention, results,
                events, sessions, attentionPolicies, null);
    }

    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken,
                          ToolGuardService toolGuard, TurnLedger turnLedger,
                          WebTurnStore webTurns, TaskService tasks,
                          AttentionService attention, ResultPackService results,
                          WorkbenchEventService events, SessionService sessions,
                          AttentionPolicyService attentionPolicies,
                          PromptPreferencesService promptPreferences) {
        this(server, tenantId, provider, accountId, displayName, serviceToken,
                toolGuard, turnLedger, webTurns, tasks, attention, results,
                events, sessions, attentionPolicies, promptPreferences, null);
    }

    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken,
                          ToolGuardService toolGuard, TurnLedger turnLedger,
                          WebTurnStore webTurns, TaskService tasks,
                          AttentionService attention, ResultPackService results,
                          WorkbenchEventService events, SessionService sessions,
                          AttentionPolicyService attentionPolicies,
                          PromptPreferencesService promptPreferences,
                          NotificationService notifications) {
        this(server, tenantId, provider, accountId, displayName, serviceToken,
                toolGuard, turnLedger, webTurns, tasks, attention, results,
                events, sessions, attentionPolicies, promptPreferences, notifications, null);
    }

    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken,
                          ToolGuardService toolGuard, TurnLedger turnLedger,
                          WebTurnStore webTurns, TaskService tasks,
                          AttentionService attention, ResultPackService results,
                          WorkbenchEventService events, SessionService sessions,
                          AttentionPolicyService attentionPolicies,
                          PromptPreferencesService promptPreferences,
                          NotificationService notifications,
                          AssignmentService assignments) {
        this.server = server;
        this.tenantId = tenantId;
        this.provider = provider;
        this.accountId = accountId;
        this.displayName = displayName;
        this.serviceToken = serviceToken;
        this.toolGuard = toolGuard;
        this.turnLedger = turnLedger;
        this.webTurns = webTurns;
        this.tasks = tasks;
        this.attention = attention;
        this.attentionPolicies = attentionPolicies;
        this.results = results;
        this.events = events;
        this.sessions = sessions;
        this.promptPreferences = promptPreferences;
        this.notifications = notifications;
        this.assignments = assignments;
        this.nodeRegistry = null;
        this.nodePreferences = null;
        this.nodeDirectories = null;
        this.confirmations = null;
        this.nodeAssignments = null;
        this.mainWakeups = null;
        this.localFiles = null;
        this.nodePolicy = NodePolicy.defaults();
    }

    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken,
                          ToolGuardService toolGuard, TurnLedger turnLedger,
                          WebTurnStore webTurns, TaskService tasks,
                          AttentionService attention, ResultPackService results,
                          WorkbenchEventService events, SessionService sessions,
                          AttentionPolicyService attentionPolicies,
                          PromptPreferencesService promptPreferences,
                          NotificationService notifications,
                          AssignmentService assignments,
                          NodeRegistryService nodeRegistry,
                          NodePreferenceService nodePreferences,
                          NodeDirectoryService nodeDirectories,
                          ConfirmationService confirmations,
                          NodeAssignmentService nodeAssignments,
                          MainWakeupService mainWakeups,
                          LocalFileService localFiles,
                          NodePolicy nodePolicy) {
        this.server = server;
        this.tenantId = tenantId;
        this.provider = provider;
        this.accountId = accountId;
        this.displayName = displayName;
        this.serviceToken = serviceToken;
        this.toolGuard = toolGuard;
        this.turnLedger = turnLedger;
        this.webTurns = webTurns;
        this.tasks = tasks;
        this.attention = attention;
        this.attentionPolicies = attentionPolicies;
        this.results = results;
        this.events = events;
        this.sessions = sessions;
        this.promptPreferences = promptPreferences;
        this.notifications = notifications;
        this.assignments = assignments;
        this.nodeRegistry = nodeRegistry;
        this.nodePreferences = nodePreferences;
        this.nodeDirectories = nodeDirectories;
        this.confirmations = confirmations;
        this.nodeAssignments = nodeAssignments;
        this.mainWakeups = mainWakeups;
        this.localFiles = localFiles;
        this.nodePolicy = nodePolicy;
    }

    /** {@code moss web} 启动时把解析好的固定身份交给 Control。 */
    public void bind(PrincipalContext resolved) {
        identity.set(resolved);
    }

    /** 同时绑定 Principal 的 workspace 根，Tool Guard 的文件边界以它为准。 */
    public void bind(PrincipalContext resolved, Path workspace) {
        identity.set(resolved);
        workspaceRoot.set(workspace);
    }

    /** 装配层注入当前节点对应的 WorkerFlow 实现（服务器 Host / 本地节点）。 */
    public void setWorkerFlow(WorkerFlow flow) {
        this.workerFlow = flow;
    }

    private WorkerFlow workerFlow() {
        WorkerFlow current = workerFlow;
        if (current != null) {
            return current;
        }
        if (sessions == null || tasks == null || assignments == null || events == null) {
            return null;
        }
        synchronized (this) {
            if (workerFlow == null) {
                workerFlow = new WorkerFlow(sessions, tasks::find, assignments, events,
                        webTurns, io.github.grandtheory.moss.application.port.Clock.system()) {
                    @Override
                    protected void prepareWorkerStorage(
                            io.github.grandtheory.moss.domain.SessionScope scope,
                            io.github.grandtheory.moss.domain.Task task, String sessionId) {
                    }

                    @Override
                    protected void notifyReportReady(
                            io.github.grandtheory.moss.domain.Assignment assignment,
                            io.github.grandtheory.moss.domain.AssignmentReport report,
                            io.github.grandtheory.moss.domain.Session target) {
                    }
                };
            }
            return workerFlow;
        }
    }

    /** 测试或未显式绑定时按配置解析一次；不创建 Session。 */
    private PrincipalContext identity() {
        PrincipalContext current = identity.get();
        if (current != null) {
            return current;
        }
        synchronized (entering) {
            current = identity.get();
            if (current == null) {
                current = server.resolve(tenantId, provider, accountId, displayName);
                identity.set(current);
            }
            return current;
        }
    }

    public synchronized void start() throws IOException {
        if (http != null) {
            return;
        }
        HttpServer created = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        created.setExecutor(executor);
        created.createContext("/moss/web/", this::handle);
        created.start();
        http = created;
        expiry = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "moss-attention-expiry");
            thread.setDaemon(true);
            return thread;
        });
        expiry.scheduleWithFixedDelay(this::expireAttention, 60, 60, TimeUnit.SECONDS);
    }

    /** 时间 producer：每 60 秒把到期的 OPEN 事项置为 EXPIRED。 */
    private void expireAttention() {
        if (attention == null) {
            return;
        }
        try {
            attention.expire(identity().principal(), Instant.now());
        } catch (RuntimeException failure) {
            log.warn("moss attention expiry failed", failure);
        }
    }

    String baseUrl() {
        HttpServer current = http;
        return current == null ? null
                : "http://127.0.0.1:" + current.getAddress().getPort();
    }

    /** 测试用：尚未 enter 时为 null。 */
    TenancyContext context() {
        return context.get();
    }

    @Override
    public synchronized void close() {
        if (http != null) {
            http.stop(0);
            http = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        if (expiry != null) {
            expiry.shutdownNow();
            expiry = null;
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            log.debug("moss web control {} {}", exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath());
            if (!authorized(exchange)) {
                error(exchange, 401, "E_UNAUTHORIZED");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/moss/web/preferences")) {
                promptPreferences(exchange);
                return;
            }
            if (path.equals("/moss/web/prompt-context")) {
                promptContext(exchange);
                return;
            }
            if (path.equals("/moss/web/tasks")) {
                taskCollection(exchange);
                return;
            }
            if (path.equals("/moss/web/nodes")) {
                nodesList(exchange);
                return;
            }
            if (path.equals("/moss/web/confirmations")) {
                confirmationsCollection(exchange);
                return;
            }
            if (path.equals("/moss/web/confirmations/executions/next")) {
                confirmationExecutionNext(exchange);
                return;
            }
            if (path.equals("/moss/web/main-wakeups/next")) {
                mainWakeupNext(exchange);
                return;
            }
            if (path.startsWith("/moss/web/main-wakeups/") && path.endsWith("/ack")) {
                String wakeupId = path.substring("/moss/web/main-wakeups/".length(),
                        path.length() - "/ack".length());
                if (wakeupId.isBlank() || wakeupId.contains("/")) {
                    error(exchange, 404, "E_NOT_FOUND");
                    return;
                }
                mainWakeupAck(exchange, wakeupId);
                return;
            }
            if (path.equals("/moss/web/assignments/local-dispatch")) {
                localDispatch(exchange);
                return;
            }
            if (path.equals("/moss/web/overview")) {
                overview(exchange);
                return;
            }
            if (path.startsWith("/moss/web/tasks/") && path.endsWith("/local-sessions")) {
                String taskId = path.substring("/moss/web/tasks/".length(),
                        path.length() - "/local-sessions".length());
                if (taskId.isBlank() || taskId.contains("/")) {
                    error(exchange, 404, "E_TASK_NOT_FOUND");
                    return;
                }
                taskLocalSession(exchange, taskId);
                return;
            }
            if (path.startsWith("/moss/web/confirmations/")) {
                String rest = path.substring("/moss/web/confirmations/".length());
                if (rest.endsWith("/execution-renew")) {
                    String proposalId = rest.substring(0,
                            rest.length() - "/execution-renew".length());
                    confirmationExecutionRenew(exchange, proposalId);
                    return;
                }
                if (rest.endsWith("/execution-result")) {
                    String proposalId = rest.substring(0,
                            rest.length() - "/execution-result".length());
                    confirmationExecutionResult(exchange, proposalId);
                    return;
                }
            }
            if (path.startsWith("/moss/web/tasks/")) {
                taskItem(exchange, path.substring("/moss/web/tasks/".length()));
                return;
            }
            if (path.equals("/moss/web/attention")) {
                attentionCollection(exchange);
                return;
            }
            if (path.equals("/moss/web/attention/producers")) {
                attentionProducers(exchange);
                return;
            }
            if (path.equals("/moss/web/attention/policies")) {
                attentionPoliciesCollection(exchange);
                return;
            }
            if (path.startsWith("/moss/web/attention/")) {
                String rest = path.substring("/moss/web/attention/".length());
                if (rest.endsWith("/transition")) {
                    attentionTransition(exchange, rest.substring(
                            0, rest.length() - "/transition".length()));
                    return;
                }
                if (rest.endsWith("/resolve")) {
                    attentionTransition(exchange, rest.substring(
                            0, rest.length() - "/resolve".length()));
                    return;
                }
                attentionItem(exchange, rest);
                return;
            }
            if (path.equals("/moss/web/results")) {
                resultSubmit(exchange);
                return;
            }
            if (path.equals("/moss/web/assignments")) {
                assignmentCollection(exchange);
                return;
            }
            if (path.equals("/moss/web/assignments/reconcile")) {
                assignmentReconcile(exchange);
                return;
            }
            if (path.startsWith("/moss/web/assignments/")) {
                assignmentPath(exchange,
                        path.substring("/moss/web/assignments/".length()));
                return;
            }
            if (path.startsWith("/moss/web/results/")) {
                resultItem(exchange, path.substring("/moss/web/results/".length()));
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/project")) {
                sessionProject(exchange, URLDecoder.decode(path.substring(
                        "/moss/web/session/".length(),
                        path.length() - "/project".length()), StandardCharsets.UTF_8));
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/role")) {
                // getPath() 已解码；不要二次 URLDecoder，避免 `+` 被当成空格。
                sessionRole(exchange, path.substring(
                        "/moss/web/session/".length(),
                        path.length() - "/role".length()));
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/children")) {
                sessionChildren(exchange, path.substring(
                        "/moss/web/session/".length(),
                        path.length() - "/children".length()));
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/detail")) {
                String sessionId = pathId(path, "/detail");
                if (sessionId == null) {
                    error(exchange, 404, "E_SESSION_NOT_FOUND");
                    return;
                }
                sessionDetail(exchange, sessionId);
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/unresumable")) {
                String sessionId = pathId(path, "/unresumable");
                if (sessionId == null) {
                    error(exchange, 404, "E_SESSION_NOT_FOUND");
                    return;
                }
                sessionUnresumable(exchange, sessionId);
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/dispatch-context")) {
                String sessionId = pathId(path, "/dispatch-context");
                if (sessionId == null) {
                    error(exchange, 404, "E_SESSION_NOT_FOUND");
                    return;
                }
                dispatchContext(exchange, sessionId);
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/report-context")) {
                String sessionId = pathId(path, "/report-context");
                if (sessionId == null) {
                    error(exchange, 404, "E_SESSION_NOT_FOUND");
                    return;
                }
                reportContext(exchange, sessionId);
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/stop")) {
                String sessionId = pathId(path, "/stop");
                if (sessionId == null) {
                    error(exchange, 404, "E_SESSION_NOT_FOUND");
                    return;
                }
                stopSession(exchange, sessionId);
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/read")) {
                String sessionId = pathId(path, "/read");
                if (sessionId == null) {
                    error(exchange, 404, "E_SESSION_NOT_FOUND");
                    return;
                }
                sessionRead(exchange, sessionId);
                return;
            }
            if (path.startsWith("/moss/web/session/") && path.endsWith("/title")) {
                String sessionId = pathId(path, "/title");
                if (sessionId == null) {
                    error(exchange, 404, "E_SESSION_NOT_FOUND");
                    return;
                }
                sessionTitle(exchange, sessionId);
                return;
            }
            switch (path) {
                case "/moss/web/runtime/ready" -> runtimeReady(exchange);
                case "/moss/web/runtime/stopped" -> runtimeStopped(exchange);
                case "/moss/web/session/created" -> sessionCreated(exchange);
                case "/moss/web/session/adopted" -> sessionCreated(exchange);
                case "/moss/web/session/main" -> mainSession(exchange);
                case "/moss/web/session/branch" -> sessionBranch(exchange);
                case "/moss/web/session/disposed" -> sessionDisposed(exchange);
                case "/moss/web/events" -> workbenchEvents(exchange);
                case "/moss/web/task/reserve" -> taskReserve(exchange);
                case "/moss/web/task/session" -> taskSessionLink(exchange);
                case "/moss/web/task/session/discard" -> taskSessionDiscard(exchange);
                case "/moss/web/task/spawned" -> taskSpawned(exchange);
                case "/moss/web/task/spawn-failed" -> taskSpawnFailed(exchange);
                case "/moss/web/turn/authorize" -> turnAuthorize(exchange);
                case "/moss/web/turn/ended" -> turnEnded(exchange);
                case "/moss/web/tool/authorize" -> toolAuthorize(exchange);
                case "/moss/web/tool/dispatched" -> toolDispatched(exchange);
                case "/moss/web/enter" -> enter(exchange);
                case "/moss/web/session" -> session(exchange);
                case "/moss/web/session/new" -> newSession(exchange);
                case "/moss/web/prompt" -> prompt(exchange);
                case "/moss/web/cancel" -> cancel(exchange);
                case "/moss/web/health" -> health(exchange);
                default -> error(exchange, 404, "E_NOT_FOUND");
            }
        } catch (TenancyAccessException failure) {
            error(exchange, 403, "E_ACCESS_DENIED");
        } catch (SessionPendingException pending) {
            error(exchange, 409, "E_SESSION_UNASSIGNED");
        } catch (SessionBranchException rejected) {
            error(exchange, "E_SESSION_NOT_FOUND".equals(rejected.code()) ? 404 : 409,
                    rejected.code());
        } catch (AttentionNotFoundException failure) {
            error(exchange, 404, "E_ATTENTION_NOT_FOUND");
        } catch (AttentionPolicyException failure) {
            error(exchange, 403, "E_ATTENTION_POLICY");
        } catch (AttentionAccessException failure) {
            error(exchange, 403, "E_ACCESS_DENIED");
        } catch (AttentionTransitionException failure) {
            error(exchange, 409, "E_ATTENTION_TRANSITION");
        } catch (AssignmentException failure) {
            error(exchange, assignmentStatus(failure.code()), failure.code(),
                    failure.getMessage(), null);
        } catch (ConfirmationException failure) {
            error(exchange, confirmationStatus(failure.code()), failure.code(),
                    failure.getMessage(), failure.field());
        } catch (NodeException failure) {
            error(exchange, nodeStatus(failure.code()), failure.code(),
                    failure.getMessage(), failure.field());
        } catch (IllegalStateException failure) {
            error(exchange, 503, "E_UNAVAILABLE");
        } catch (IllegalArgumentException failure) {
            error(exchange, 400, "E_BAD_REQUEST");
        } catch (RuntimeException failure) {
            log.error("moss web control failed: {}", exchange.getRequestURI(), failure);
            error(exchange, 500, "E_INTERNAL");
        } finally {
            exchange.close();
        }
    }

    /**
     * Host 启动后上报自己的 runtime id。P1 只记录身份与健康状态；不创建 Session，
     * 也不接受 Host 自报 Principal——归属仍由固定的 tenant/provider/account 决定。
     */
    private void runtimeReady(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String runtimeId = text(request, "runtimeId");
        if (runtimeId == null || runtimeId.isBlank()) {
            error(exchange, 400, "E_RUNTIME_ID_REQUIRED");
            return;
        }
        String profile = text(request, "profile");
        long pid = request.path("pid").isNumber() ? request.path("pid").asLong() : -1L;
        runtime.set(new RuntimeInfo(runtimeId, pid, profile));
        log.info("moss runtime ready id={} pid={} profile={} principal={}/{}",
                runtimeId, pid, profile, provider, accountId);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        response.put("runtimeId", runtimeId);
        response.put("principal", provider + "/" + accountId);
        json(exchange, 200, response);
    }

    private void runtimeStopped(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        RuntimeInfo stopped = runtime.getAndSet(null);
        if (stopped != null) {
            log.info("moss runtime stopped id={}", stopped.runtimeId());
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        json(exchange, 200, response);
    }

    private void taskCollection(HttpExchange exchange) throws IOException {
        requireWorkbench();
        if ("GET".equals(exchange.getRequestMethod())) {
            if (!requireMainSession(queryParam(exchange, "actorSessionId"), exchange)) {
                return;
            }
            ArchivedFilter archived;
            try {
                archived = ArchivedFilter.parse(queryParam(exchange, "archived"));
            } catch (IllegalArgumentException invalid) {
                error(exchange, 400, "E_ARCHIVED_FILTER");
                return;
            }
            PrincipalContext who = identity();
            ArrayNode array = mapper.createArrayNode();
            tasks.list(who.tenant().tenantId(), who.principal().principalId(), archived)
                    .forEach(task -> array.add(taskListView(task)));
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.set("tasks", array);
            json(exchange, 200, response);
            return;
        }
        if ("POST".equals(exchange.getRequestMethod())) {
            JsonNode request = body(exchange);
            String actorSessionId = optionalText(request, "actorSessionId");
            JsonNode claimNode = request.get("confirmationClaim");
            if (claimNode != null && claimantInvalid(exchange, claimNode)) {
                return;
            }
            if (claimNode != null) {
                createTaskFromConfirmation(exchange, claimNode);
                return;
            }
            if (actorSessionId != null) {
                if (!requireMainSession(actorSessionId, exchange)) {
                    return;
                }
                error(exchange, 403, "E_CONFIRMATION_REQUIRED");
                return;
            }
            String title = text(request, "title");
            if (title == null || title.isBlank()) {
                error(exchange, 400, "E_TITLE_REQUIRED");
                return;
            }
            if (request.has("goal") || request.has("acceptance")) {
                error(exchange, 400, "E_TASK_FIELD");
                return;
            }
            String description;
            String instructions;
            try {
                description = strictOptionalText(request, "description");
                instructions = strictOptionalText(request, "instructions");
            } catch (IllegalArgumentException invalid) {
                error(exchange, 400, "E_TASK_FIELD");
                return;
            }
            if (!withinTaskFieldLimit(description)) {
                error(exchange, 400, "E_TASK_DESCRIPTION");
                return;
            }
            if (!withinTaskFieldLimit(instructions)) {
                error(exchange, 400, "E_TASK_INSTRUCTIONS");
                return;
            }
            String requestedDir = optionalText(request, "projectDir");
            if (requestedDir != null && !requestedDir.isBlank()) {
                error(exchange, 400, "E_PROJECT_DIR_INVALID");
                return;
            }
            PrincipalContext who = identity();
            String requestedNode = optionalText(request, "nodeId");
            String nodeId;
            Task task;
            if (requestedNode == null || requestedNode.isBlank()) {
                if (nodePreferences == null || nodeRegistry == null) {
                    nodeId = Task.DEFAULT_NODE;
                } else {
                    nodeId = nodePreferences.resolveForNewProject(
                            who.tenant().tenantId(), who.principal().principalId(), null).nodeId();
                }
            } else {
                if (nodeRegistry == null) {
                    error(exchange, 503, "E_UNAVAILABLE");
                    return;
                }
                nodeId = nodeRegistry.requireUsable(who.tenant().tenantId(),
                        who.principal().principalId(), requestedNode).nodeId();
            }
            if (Task.DEFAULT_NODE.equals(nodeId)) {
                task = tasks.create(who.principal(), who.workspace(), title,
                        description, instructions);
            } else {
                if (nodeDirectories == null) {
                    error(exchange, 503, "E_UNAVAILABLE");
                    return;
                }
                String taskId = "t_" + UUID.randomUUID();
                NodeDirectoryService.PreparedDir prepared = nodeDirectories.prepare(
                        who.tenant().tenantId(), who.principal().principalId(), nodeId,
                        taskId, title, null);
                task = tasks.createLocal(who.principal(), who.workspace(), taskId, title,
                        description, instructions, nodeId, prepared.projectDir());
            }
            ObjectNode createdPayload = taskView(task);
            String planId = optionalText(request, "planId");
            String batchId = optionalText(request, "batchId");
            JsonNode indexNode = request.get("index");
            if (planId != null) {
                createdPayload.put("planId", planId);
            }
            if (batchId != null) {
                createdPayload.put("batchId", batchId);
            }
            if (indexNode != null && indexNode.isIntegralNumber()) {
                createdPayload.put("index", indexNode.asInt());
            }
            recordEvent("task-" + task.taskId(), task.taskId(),
                    SessionEventType.TASK_CREATED, createdPayload);
            json(exchange, 201, taskView(task));
            return;
        }
        error(exchange, 405, "E_METHOD");
    }


    // ---- v38 Node Registry / Confirmation / Local dispatch endpoints ----

    private void nodesList(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        if (nodeRegistry == null || nodePreferences == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        PrincipalContext who = identity();
        String mainSessionId = queryParam(exchange, "actorSessionId");
        if (mainSessionId == null || mainSessionId.isBlank()) {
            error(exchange, 403, "E_NOT_MAIN_SESSION");
            return;
        }
        if (!requireMainSession(mainSessionId, exchange)) {
            return;
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        ArrayNode nodes = response.putArray("nodes");
        for (NodeRegistryService.NodeView view : nodeRegistry.listNodes(
                who.tenant().tenantId(), who.principal().principalId())) {
            nodes.add(nodeViewJson(view));
        }
        NodePreferenceService.PreferenceView preference = nodePreferences.get(
                who.tenant().tenantId(), who.principal().principalId());
        ObjectNode prefNode = response.putObject("preference");
        if (preference == null) {
            prefNode.putNull("defaultNodeId");
            prefNode.putNull("unavailable");
        } else {
            if (preference.defaultNodeId() == null) {
                prefNode.putNull("defaultNodeId");
            } else {
                prefNode.put("defaultNodeId", preference.defaultNodeId());
            }
            if (preference.unavailable() == null) {
                prefNode.putNull("unavailable");
            } else {
                prefNode.set("unavailable", nodeViewJson(preference.unavailable()));
            }
        }
        json(exchange, 200, response);
    }

    private static ObjectNode nodeViewJson(NodeRegistryService.NodeView view) {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("nodeId", view.nodeId());
        n.put("name", view.name());
        n.put("status", view.status() == null ? "unknown" : view.status().wire());
        if (view.reason() == null) {
            n.putNull("reason");
        } else {
            n.put("reason", view.reason());
        }
        n.put("lastSeenAt", view.lastSeenAt() == null ? null : view.lastSeenAt().toString());
        n.put("version", view.version());
        n.put("agentVersion", view.agentVersion());
        n.put("dshVersion", view.dshVersion());
        n.put("protocolVersion", view.protocolVersion());
        n.put("mossHome", view.mossHome());
        n.put("builtin", view.builtin());
        n.put("revokedAt", view.revokedAt() == null ? null : view.revokedAt().toString());
        return n;
    }

    private void confirmationsCollection(HttpExchange exchange) throws IOException {
        if (confirmations == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        PrincipalContext who = identity();
        String tenantId = who.tenant().tenantId();
        String principalId = who.principal().principalId();
        if ("GET".equals(exchange.getRequestMethod())) {
            String mainSessionId = queryParam(exchange, "mainSessionId");
            if (mainSessionId == null || mainSessionId.isBlank()) {
                error(exchange, 400, "E_CONFIRMATION_INVALID");
                return;
            }
            int limit = parseLimit(queryParam(exchange, "limit"));
            String statusFilter = queryParam(exchange, "status");
            ArrayNode list = JsonNodeFactory.instance.objectNode().putArray("proposals");
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            ArrayNode proposals = response.putArray("proposals");
            for (ConfirmationService.ProposalView view : confirmations.listForMain(
                    tenantId, principalId, mainSessionId, limit)) {
                if (statusFilter != null && !statusFilter.isBlank()
                        && !statusFilter.equalsIgnoreCase(view.status())) {
                    continue;
                }
                ObjectNode viewJson = proposalViewJson(view);
                if (view.anchorTurn() == null) {
                    String legacyAnchor = legacyAnchorTurn(mainSessionId, view.createdAt());
                    if (legacyAnchor != null) {
                        viewJson.put("anchorTurn", legacyAnchor);
                    }
                }
                proposals.add(viewJson);
            }
            json(exchange, 200, response);
            return;
        }
        if ("POST".equals(exchange.getRequestMethod())) {
            JsonNode request = body(exchange);
            String mainSessionId = optionalText(request, "mainSessionId");
            if (mainSessionId == null) {
                error(exchange, 400, "E_CONFIRMATION_INVALID");
                return;
            }
            if (!requireMainSession(mainSessionId, exchange)) {
                return;
            }
            String kindValue = optionalText(request, "kind");
            ConfirmationKind kind;
            try {
                kind = ConfirmationKind.fromWire(kindValue);
            } catch (RuntimeException invalid) {
                error(exchange, 400, "E_CONFIRMATION_INVALID");
                return;
            }
            JsonNode targetNode = request.get("target");
            if (targetNode == null || !targetNode.isObject()) {
                targetNode = request;
            }
            ConfirmationTarget draft = new ConfirmationTarget(
                    optionalText(targetNode, "title"),
                    optionalText(targetNode, "description"),
                    optionalText(targetNode, "label"),
                    optionalText(targetNode, "brief"),
                    optionalText(targetNode, "taskId"),
                    optionalText(targetNode, "taskRef"),
                    optionalText(targetNode, "nodeId"),
                    null,
                    optionalText(targetNode, "proposedTaskId"),
                    optionalText(targetNode, "proposedSessionId"),
                    null,
                    null,
                    optionalText(targetNode, "anchorMessageId"),
                    currentTurnNumber(mainSessionId));
            String planId = optionalText(request, "planId");
            String batchId = optionalText(request, "batchId");
            int targetIndex = request.path("targetIndex").asInt(0);
            ConfirmationProposal proposal = confirmations.createProposal(
                    who.principal(), who.workspace(), mainSessionId, kind, draft,
                    planId, batchId, targetIndex);
            ConfirmationService.ProposalView view = confirmations.view(proposal);
            ObjectNode payload = proposalViewJson(view);
            recordEvent("evt_proposal_" + proposal.proposalId(), mainSessionId,
                    documentTaskIdForMain(mainSessionId),
                    kind == ConfirmationKind.CREATE_PROJECT
                            ? SessionEventType.DISPATCH_PROPOSED
                            : SessionEventType.SPAWN_PROPOSED,
                    payload);
            json(exchange, 200, payload);
            return;
        }
        error(exchange, 405, "E_METHOD");
    }

    private String documentTaskIdForMain(String mainSessionId) {
        Session main = sessions == null ? null : sessions.find(mainSessionId).orElse(null);
        return main == null ? null : main.taskId();
    }

    private static ObjectNode proposalViewJson(ConfirmationService.ProposalView view) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("proposalId", view.proposalId());
        node.put("planId", view.planId());
        node.put("batchId", view.batchId());
        node.put("targetIndex", view.targetIndex());
        node.put("kind", view.kind());
        node.put("status", view.status());
        node.put("title", view.title());
        node.put("description", view.description());
        node.put("label", view.label());
        node.put("brief", view.brief());
        node.put("taskId", view.taskId());
        node.put("taskTitle", view.taskTitle());
        node.put("nodeId", view.nodeId());
        node.put("nodeName", view.nodeName());
        node.put("nodeStatus", view.nodeStatus());
        node.put("nodeReason", view.nodeReason());
        node.put("mossHome", view.mossHome());
        node.put("projectDir", view.projectDir());
        node.put("proposedTaskId", view.proposedTaskId());
        node.put("proposedSessionId", view.proposedSessionId());
        node.put("anchorMessageId", view.anchorMessageId());
        node.put("anchorTurn", view.anchorTurn());
        node.put("createdAt", view.createdAt() == null ? null : view.createdAt().toString());
        node.put("expiresAt", view.expiresAt() == null ? null : view.expiresAt().toString());
        node.put("confirmedAt", view.confirmedAt() == null ? null : view.confirmedAt().toString());
        node.put("completedAt", view.completedAt() == null ? null : view.completedAt().toString());
        node.put("errorCode", view.errorCode());
        node.put("errorMessage", view.errorMessage());
        if (view.result() == null) {
            node.putNull("result");
        } else {
            ObjectNode result = node.putObject("result");
            result.put("taskId", view.result().taskId());
            result.put("sessionId", view.result().sessionId());
            result.put("assignmentId", view.result().assignmentId());
            result.put("projectDir", view.result().projectDir());
            result.put("nodeId", view.result().nodeId());
            result.put("message", view.result().message());
        }
        return node;
    }

    private static ObjectNode targetJson(ConfirmationTarget target) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("title", target.title());
        node.put("description", target.description());
        node.put("label", target.label());
        node.put("brief", target.brief());
        node.put("taskId", target.taskId());
        node.put("taskRef", target.taskRef());
        node.put("nodeId", target.nodeId());
        node.put("projectDir", target.projectDir());
        node.put("proposedTaskId", target.proposedTaskId());
        node.put("proposedSessionId", target.proposedSessionId());
        node.put("requestId", target.requestId());
        node.put("messageId", target.messageId());
        node.put("anchorMessageId", target.anchorMessageId());
        node.put("anchorTurn", target.anchorTurn());
        return node;
    }

    private void confirmationExecutionNext(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        if (confirmations == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        PrincipalContext who = identity();
        String mainSessionId = queryParam(exchange, "mainSessionId");
        if (mainSessionId == null || mainSessionId.isBlank()) {
            error(exchange, 400, "E_CONFIRMATION_INVALID");
            return;
        }
        if (!requireMainSession(mainSessionId, exchange)) {
            return;
        }
        String runtimeId = queryParam(exchange, "runtimeId");
        if (runtimeId == null || runtimeId.isBlank()) {
            runtimeId = "runtime";
        }
        long waitMs = parseWaitMs(queryParam(exchange, "waitMs"), 25000);
        long deadline = System.nanoTime() + Duration.ofMillis(waitMs).toNanos();
        while (true) {
            var claimed = confirmations.claimNextExecutable(
                    who.tenant().tenantId(), who.principal().principalId(),
                    mainSessionId, runtimeId);
            if (claimed.isPresent()) {
                ConfirmationProposal proposal = claimed.get().proposal();
                ConfirmationTarget target = confirmations.target(proposal);
                ObjectNode response = JsonNodeFactory.instance.objectNode();
                response.put("claimId", claimed.get().claimId());
                response.put("claimToken", claimed.get().claimId());
                response.set("proposal", proposalViewJson(confirmations.view(proposal)));
                response.set("target", targetJson(target));
                json(exchange, 200, response);
                return;
            }
            if (System.nanoTime() >= deadline) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                exchange.sendResponseHeaders(204, -1);
                return;
            }
        }
    }

    private void confirmationExecutionRenew(HttpExchange exchange, String proposalId)
            throws IOException {
        requireMethod(exchange, "POST");
        if (confirmations == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        JsonNode request = body(exchange);
        String claimToken = optionalText(request, "claimToken");
        if (claimToken == null) {
            claimToken = optionalText(request, "claimId");
        }
        PrincipalContext who = identity();
        ConfirmationProposal updated = confirmations.renewLease(
                who.tenant().tenantId(), who.principal().principalId(),
                proposalId, claimToken);
        ObjectNode response = proposalViewJson(confirmations.view(updated));
        response.put("leaseUntil", updated.leaseUntil() == null
                ? null : updated.leaseUntil().toString());
        json(exchange, 200, response);
    }

    private void confirmationExecutionResult(HttpExchange exchange, String proposalId)
            throws IOException {
        requireMethod(exchange, "POST");
        if (confirmations == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        JsonNode request = body(exchange);
        String claimToken = optionalText(request, "claimToken");
        if (claimToken == null) {
            claimToken = optionalText(request, "claimId");
        }
        String status = optionalText(request, "status");
        if (status == null) {
            status = optionalText(request, "outcome");
        }
        PrincipalContext who = identity();
        String tenantId = who.tenant().tenantId();
        String principalId = who.principal().principalId();
        ConfirmationProposal current = confirmations.requireExecutionClaim(
                tenantId, principalId, proposalId, claimToken);
        if ("CONFIRMED".equalsIgnoreCase(status) || "success".equalsIgnoreCase(status)) {
            ConfirmationResult result = null;
            JsonNode resultNode = request.get("result");
            if (resultNode != null && resultNode.isObject()) {
                result = new ConfirmationResult(
                        optionalText(resultNode, "taskId"),
                        optionalText(resultNode, "sessionId"),
                        optionalText(resultNode, "assignmentId"),
                        optionalText(resultNode, "projectDir"),
                        optionalText(resultNode, "nodeId"),
                        optionalText(resultNode, "message"));
            }
            ConfirmationProposal updated = confirmations.completeExecution(
                    tenantId, principalId, proposalId, claimToken, result);
            recordEvent("evt_proposal_done_" + proposalId,
                    current.mainSessionId(), documentTaskIdForMain(current.mainSessionId()),
                    current.kind() == ConfirmationKind.CREATE_PROJECT
                            ? SessionEventType.DISPATCH_EXECUTED
                            : SessionEventType.SPAWN_APPROVED,
                    proposalViewJson(confirmations.view(updated)));
            json(exchange, 200, proposalViewJson(confirmations.view(updated)));
            return;
        }
        if ("FAILED".equalsIgnoreCase(status) || "failed".equalsIgnoreCase(status)) {
            String errorCode = optionalText(request, "errorCode");
            String errorMessage = optionalText(request, "errorMessage");
            ConfirmationResult partial = null;
            JsonNode resultNode = request.get("result");
            if (resultNode != null && resultNode.isObject()) {
                partial = new ConfirmationResult(
                        optionalText(resultNode, "taskId"),
                        optionalText(resultNode, "sessionId"),
                        optionalText(resultNode, "assignmentId"),
                        optionalText(resultNode, "projectDir"),
                        optionalText(resultNode, "nodeId"),
                        optionalText(resultNode, "message"));
            }
            ConfirmationProposal updated = confirmations.failExecution(
                    tenantId, principalId, proposalId, claimToken,
                    errorCode, errorMessage, partial);
            recordEvent("evt_proposal_failed_" + proposalId,
                    current.mainSessionId(), documentTaskIdForMain(current.mainSessionId()),
                    current.kind() == ConfirmationKind.CREATE_PROJECT
                            ? SessionEventType.DISPATCH_EXECUTED
                            : SessionEventType.SPAWN_REJECTED,
                    proposalViewJson(confirmations.view(updated)));
            json(exchange, 200, proposalViewJson(confirmations.view(updated)));
            return;
        }
        error(exchange, 400, "E_CONFIRMATION_INVALID");
    }

    private void mainWakeupNext(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        if (mainWakeups == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        PrincipalContext who = identity();
        String mainSessionId = queryParam(exchange, "mainSessionId");
        if (mainSessionId == null || mainSessionId.isBlank()) {
            error(exchange, 400, "E_CONFIRMATION_INVALID");
            return;
        }
        if (!requireMainSession(mainSessionId, exchange)) {
            return;
        }
        String runtimeId = queryParam(exchange, "runtimeId");
        if (runtimeId == null || runtimeId.isBlank()) {
            runtimeId = "runtime";
        }
        long waitMs = parseWaitMs(queryParam(exchange, "waitMs"), 25000);
        long deadline = System.nanoTime() + Duration.ofMillis(waitMs).toNanos();
        String tenantId = who.tenant().tenantId();
        String principalId = who.principal().principalId();
        while (true) {
            var claimed = mainWakeups.claimNext(tenantId, principalId, mainSessionId, runtimeId);
            if (claimed.isPresent()) {
                MainWakeup wakeup = claimed.get().wakeup();
                ObjectNode response = JsonNodeFactory.instance.objectNode();
                response.put("wakeupId", wakeup.wakeupId());
                response.put("claimToken", claimed.get().claimId());
                response.put("claimId", claimed.get().claimId());
                response.put("mainSessionId", wakeup.mainSessionId());
                response.put("assignmentId", wakeup.assignmentId());
                response.put("reportId", wakeup.reportId());
                response.put("attempts", wakeup.attempts());
                response.put("createdAt", wakeup.createdAt() == null
                        ? null : wakeup.createdAt().toString());
                if (assignments != null) {
                    Assignment assignment = assignments.find(
                            tenantId, principalId, wakeup.assignmentId()).orElse(null);
                    if (assignment != null) {
                        response.put("targetSessionId", assignment.targetSessionId());
                        if (sessions != null) {
                            var targetSession = sessions.find(assignment.targetSessionId())
                                    .orElse(null);
                            if (targetSession != null) {
                                response.put("taskId", targetSession.taskId());
                                if (tasks != null) {
                                    Task task = tasks.find(targetSession.taskId()).orElse(null);
                                    if (task != null) {
                                        response.put("taskTitle", task.title());
                                    }
                                }
                                response.put("label", targetSession.displayLabel());
                            } else {
                                response.putNull("taskId");
                            }
                        } else {
                            response.putNull("taskId");
                        }
                        response.put("title", assignment.title());
                        response.put("nodeId", assignment.nodeId());
                        response.put("mode", assignment.mode().dbValue());
                    }
                    AssignmentReport report = assignments.latestReport(
                            wakeup.assignmentId()).orElse(null);
                    if (report != null) {
                        response.put("reportKind", report.kind().dbValue());
                        response.put("summary", report.summary());
                        response.put("sourceSessionId", report.sourceSessionId());
                        response.put("messageId", report.messageId());
                        ObjectNode refs = response.putObject("report");
                        refs.put("reportId", report.reportId());
                        refs.put("kind", report.kind().dbValue());
                        refs.put("summary", report.summary());
                        refs.put("sourceSessionId", report.sourceSessionId());
                        refs.put("messageId", report.messageId());
                        refs.put("reportedAt", report.reportedAt() == null
                                ? null : report.reportedAt().toString());
                    }
                }
                json(exchange, 200, response);
                return;
            }
            if (System.nanoTime() >= deadline) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                exchange.sendResponseHeaders(204, -1);
                return;
            }
        }
    }

    private void mainWakeupAck(HttpExchange exchange, String wakeupId) throws IOException {
        requireMethod(exchange, "POST");
        if (mainWakeups == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        JsonNode request = body(exchange);
        String claimToken = optionalText(request, "claimToken");
        if (claimToken == null) {
            claimToken = optionalText(request, "claimId");
        }
        boolean delivered = request.path("delivered").asBoolean(false);
        PrincipalContext who = identity();
        MainWakeup updated = mainWakeups.ack(who.tenant().tenantId(),
                who.principal().principalId(), wakeupId, claimToken, delivered,
                optionalText(request, "error"));
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("wakeupId", updated.wakeupId());
        response.put("status", updated.status().name().toLowerCase());
        response.put("attempts", updated.attempts());
        response.put("deliveredAt", updated.deliveredAt() == null
                ? null : updated.deliveredAt().toString());
        json(exchange, 200, response);
    }

    private void localDispatch(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        if (nodeAssignments == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        JsonNode request = body(exchange);
        String actorSessionId = optionalText(request, "actorSessionId");
        if (actorSessionId == null) {
            error(exchange, 400, "E_ASSIGNMENT_INVALID");
            return;
        }
        if (!requireMainSession(actorSessionId, exchange)) {
            return;
        }
        String targetSessionId = optionalText(request, "targetSessionId");
        String requestId = optionalText(request, "requestId");
        String messageId = optionalText(request, "messageId");
        String mode = optionalText(request, "mode");
        String title = optionalText(request, "title");
        String brief = optionalText(request, "brief");
        String basis = optionalText(request, "basis");
        String reason = optionalText(request, "reason");
        boolean queued = request.path("queued").asBoolean(false);
        String messagePreview = optionalText(request, "messagePreview");
        String planId = optionalText(request, "planId");
        String batchId = optionalText(request, "batchId");
        Integer targetIndex = request.has("index") && request.path("index").isNumber()
                ? request.path("index").asInt() : null;
        boolean createSession = request.path("createSession").asBoolean(false);
        Map<String, Object> envelope = null;
        JsonNode envelopeNode = request.get("envelope");
        if (envelopeNode != null && envelopeNode.isObject()) {
            Object converted = jsonValue(envelopeNode);
            if (converted instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) map;
                envelope = typed;
            }
        }
        PrincipalContext who = identity();
        NodeAssignmentService.LocalDispatchResult result = nodeAssignments.dispatchLocal(
                who.principal(), who.workspace(), actorSessionId, targetSessionId,
                requestId, messageId, mode, title, brief, envelope, createSession,
                basis, reason, queued, messagePreview, planId, batchId, targetIndex);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.set("assignment", assignmentView(result.assignment(), Instant.now()));
        if (result.delivery() == null) {
            response.putNull("delivery");
        } else {
            response.set("delivery", deliveryView(result.delivery()));
        }
        if (result.stage() == null) {
            response.putNull("stage");
        } else {
            response.put("stage", result.stage().name());
        }
        response.put("accepted", result.accepted());
        response.put("nodeError", result.nodeError());
        json(exchange, 200, response);
    }

    private void taskLocalSession(HttpExchange exchange, String taskId) throws IOException {
        requireMethod(exchange, "POST");
        if (nodeAssignments == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        JsonNode request = body(exchange);
        String sessionIdHint = optionalText(request, "sessionId");
        String title = optionalText(request, "title");
        PrincipalContext who = identity();
        Session worker = nodeAssignments.createLocalSession(
                who.principal(), who.workspace(), taskId, sessionIdHint, title);
        json(exchange, 201, sessionView(worker));
    }

    private void createTaskFromConfirmation(HttpExchange exchange, JsonNode claimNode)
            throws IOException {
        if (confirmations == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        String proposalId = optionalText(claimNode, "proposalId");
        String claimToken = optionalText(claimNode, "claimToken");
        if (claimToken == null) {
            claimToken = optionalText(claimNode, "claimId");
        }
        PrincipalContext who = identity();
        String tenantId = who.tenant().tenantId();
        String principalId = who.principal().principalId();
        ConfirmationProposal proposal = confirmations.requireExecutionClaim(
                tenantId, principalId, proposalId, claimToken);
        if (proposal.kind() != ConfirmationKind.CREATE_PROJECT) {
            throw new ConfirmationException(ConfirmationException.INVALID,
                    "该确认方案不是新建项目");
        }
        ConfirmationTarget target = confirmations.target(proposal);
        String title = target.title();
        if (title == null || title.isBlank()) {
            throw new ConfirmationException(ConfirmationException.INVALID,
                    "项目名称不能为空", "title");
        }
        String description = target.description();
        String nodeId = target.nodeId();
        String proposedTaskId = target.proposedTaskId() == null || target.proposedTaskId().isBlank()
                ? "t_" + UUID.randomUUID() : target.proposedTaskId();
        Task existing = tasks.find(proposedTaskId).orElse(null);
        if (existing != null) {
            if (!existing.tenantId().equals(tenantId)
                    || !existing.principalId().equals(principalId)
                    || !existing.workspaceId().equals(who.workspace().workspaceId())) {
                throw new ConfirmationException(ConfirmationException.INVALID,
                        "确认方案预分配的项目 id 已被占用");
            }
            if (!existing.nodeId().equals(nodeId == null || nodeId.isBlank()
                    ? Task.DEFAULT_NODE : nodeId)) {
                throw new ConfirmationException(ConfirmationException.INVALID,
                        "确认方案预分配的项目与节点不一致");
            }
            ObjectNode payload = taskView(existing);
            payload.put("proposalId", proposal.proposalId());
            payload.put("planId", proposal.planId());
            payload.put("batchId", proposal.batchId());
            payload.put("targetIndex", proposal.targetIndex());
            json(exchange, 200, payload);
            return;
        }
        Task task;
        if (Task.DEFAULT_NODE.equals(nodeId)) {
            task = tasks.createWithId(who.principal(), who.workspace(), proposedTaskId,
                    title, description, null);
        } else {
            if (nodeDirectories == null || nodeRegistry == null) {
                error(exchange, 503, "E_UNAVAILABLE");
                return;
            }
            nodeRegistry.requireUsable(tenantId, principalId, nodeId);
            NodeDirectoryService.PreparedDir prepared = nodeDirectories.prepare(
                    tenantId, principalId, nodeId, proposedTaskId, title, null);
            task = tasks.createLocal(who.principal(), who.workspace(), proposedTaskId, title,
                    description, null, nodeId, prepared.projectDir());
        }
        ObjectNode payload = taskView(task);
        payload.put("proposalId", proposal.proposalId());
        payload.put("planId", proposal.planId());
        payload.put("batchId", proposal.batchId());
        payload.put("targetIndex", proposal.targetIndex());
        recordEvent("task-" + task.taskId(), task.taskId(),
                SessionEventType.TASK_CREATED, payload);
        json(exchange, 201, payload);
    }

    private boolean claimantInvalid(HttpExchange exchange, JsonNode claimNode)
            throws IOException {
        if (!claimNode.isObject()) {
            error(exchange, 400, "E_CONFIRMATION_INVALID");
            return true;
        }
        String proposalId = optionalText(claimNode, "proposalId");
        String token = optionalText(claimNode, "claimToken");
        if (token == null) {
            token = optionalText(claimNode, "claimId");
        }
        if (proposalId == null || token == null) {
            error(exchange, 400, "E_CONFIRMATION_INVALID");
            return true;
        }
        return false;
    }

    private static long parseWaitMs(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            if (parsed < 0) {
                return 0;
            }
            return Math.min(parsed, 30000);
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private static Object jsonValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            Map<String, Object> map = new java.util.LinkedHashMap<>();
            node.properties().forEach(entry ->
                    map.put(entry.getKey(), jsonValue(entry.getValue())));
            return map;
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonNode item : node) {
                list.add(jsonValue(item));
            }
            return list;
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isFloatingPointNumber()) {
            return node.asDouble();
        }
        return node.asText();
    }

    private static int confirmationStatus(String code) {
        return switch (code) {
            case ConfirmationException.NOT_FOUND -> 404;
            case ConfirmationException.ACCESS_DENIED -> 403;
            case ConfirmationException.BUSY, ConfirmationException.EXPIRED,
                    ConfirmationException.USED, ConfirmationException.TOKEN_INVALID,
                    ConfirmationException.NODE_FIXED -> 409;
            default -> 400;
        };
    }

    private static int nodeStatus(String code) {
        return switch (code) {
            case NodeException.NOT_FOUND -> 404;
            case NodeException.ACCESS_DENIED -> 403;
            case NodeException.OFFLINE, NodeException.INCOMPATIBLE, NodeException.REVOKED,
                    NodeException.UNAVAILABLE, NodeException.DEFAULT_UNAVAILABLE,
                    NodeException.BINDING_CONFLICT, NodeException.SESSION_NODE_MISMATCH,
                    NodeException.NOT_READY, NodeException.DIR_IN_USE,
                    NodeException.DIR_CONFLICT -> 409;
            default -> 400;
        };
    }

    private static String nodeStatusWire(String code) {
        return switch (code) {
            case NodeException.OFFLINE -> "offline";
            case NodeException.INCOMPATIBLE -> "incompatible";
            case NodeException.REVOKED -> "revoked";
            default -> "unknown";
        };
    }

    private void overview(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "GET");
        if (!requireMainSession(queryParam(exchange, "actorSessionId"), exchange)) {
            return;
        }
        String archivedParam = queryParam(exchange, "archived");
        ArchivedFilter archived;
        try {
            // 摘要是路由读模型：默认隐藏已归档项目，避免把已收起的项目当成候选。
            archived = ArchivedFilter.parse(
                    archivedParam == null || archivedParam.isBlank() ? "hide" : archivedParam);
        } catch (IllegalArgumentException invalid) {
            error(exchange, 400, "E_ARCHIVED_FILTER");
            return;
        }
        String stateParam = queryParam(exchange, "state");
        SessionState stateFilter = null;
        if (stateParam != null && !stateParam.isBlank()) {
            try {
                stateFilter = SessionState.valueOf(stateParam.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException invalid) {
                error(exchange, 400, "E_OVERVIEW_STATE");
                return;
            }
        }
        String taskFilter = queryParam(exchange, "taskId");
        if (taskFilter != null && taskFilter.isBlank()) {
            taskFilter = null;
        }
        int limit = 3;
        String sessionsParam = queryParam(exchange, "sessions");
        if (sessionsParam != null && !sessionsParam.isBlank()) {
            try {
                limit = Integer.parseInt(sessionsParam);
            } catch (NumberFormatException invalid) {
                error(exchange, 400, "E_OVERVIEW_LIMIT");
                return;
            }
            if (limit < 1 || limit > 10) {
                error(exchange, 400, "E_OVERVIEW_LIMIT");
                return;
            }
        }
        PrincipalContext who = identity();
        Set<String> openAttentionSessions = openAttentionSessionIds(who);
        ArrayNode array = mapper.createArrayNode();
        List<SessionState> allStates = new ArrayList<>();
        for (Task task : tasks.list(who.tenant().tenantId(),
                who.principal().principalId(), archived)) {
            if (taskFilter != null && !taskFilter.equals(task.taskId())) {
                continue;
            }
            List<Session> taskSessions = new ArrayList<>(sessions.listByTask(
                    who.tenant().tenantId(), who.principal().principalId(), task.taskId()));
            taskSessions.sort(Comparator
                    .comparing((Session session) -> !sessionRunning(session.sessionId()))
                    .thenComparing(Session::lastActiveAt, Comparator.reverseOrder()));
            Map<String, SessionState> states = new java.util.HashMap<>();
            List<Session> matching = new ArrayList<>();
            for (Session session : taskSessions) {
                SessionState state = sessionState(session, openAttentionSessions);
                states.put(session.sessionId(), state);
                allStates.add(state);
                if (stateFilter == null || state == stateFilter) {
                    matching.add(session);
                }
            }
            if (stateFilter != null && matching.isEmpty()) {
                continue;
            }
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            node.put("taskId", task.taskId());
            node.put("title", task.title());
            node.put("descriptionPreview", preview(task.description(), 200));
            node.put("archived", task.archived());
            node.put("updatedAt", task.updatedAt().toString());
            ArrayNode sessionNodes = mapper.createArrayNode();
            for (int index = 0; index < matching.size() && index < limit; index++) {
                Session session = matching.get(index);
                sessionNodes.add(overviewSession(session, states.get(session.sessionId())));
            }
            node.set("sessions", sessionNodes);
            array.add(node);
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.set("tasks", array);
        ObjectNode counts = JsonNodeFactory.instance.objectNode();
        Map<SessionState, Integer> aggregated = SessionStateProjector.counts(allStates);
        for (SessionState state : SessionState.values()) {
            counts.put(state.name(), aggregated.getOrDefault(state, 0));
        }
        response.set("counts", counts);
        json(exchange, 200, response);
    }

    private Set<String> openAttentionSessionIds(PrincipalContext who) {
        Set<String> ids = new HashSet<>();
        if (attention == null) {
            return ids;
        }
        for (AttentionItem item : attention.list(who.principal(),
                new AttentionQuery(AttentionState.OPEN, null, null, null, null, 500))) {
            if (item.sessionId() != null) {
                ids.add(item.sessionId());
            }
        }
        return ids;
    }

    private SessionState sessionState(Session session, Set<String> openAttentionSessions) {
        boolean running = sessionRunning(session.sessionId());
        ResultPack pack = results.findBySession(session.sessionId()).orElse(null);
        boolean hasOpenQuestions = pack != null && hasItems(pack.openQuestions());
        boolean hasOpenAttention = openAttentionSessions.contains(session.sessionId())
                || localPending(session.sessionId());
        ObjectNode lastTurn = lastTurnView(session.sessionId());
        boolean lastTurnCompleted = lastTurn != null
                && "COMPLETED".equals(lastTurn.path("status").asText(""));
        return SessionStateProjector.state(session.status(), running, hasOpenAttention,
                hasOpenQuestions, lastTurnCompleted);
    }

    private ObjectNode overviewSession(Session session) {
        return overviewSession(session, sessionState(session, openAttentionSessionIds(identity())));
    }

    private ObjectNode overviewSession(Session session, SessionState state) {
        ObjectNode node = sessionView(session);
        boolean running = sessionRunning(session.sessionId());
        node.put("running", running);
        node.put("label", session.displayLabel());
        node.put("state", state == null ? SessionState.IDLE.name() : state.name());
        ResultPack pack = results.findBySession(session.sessionId()).orElse(null);
        if (pack == null) {
            node.set("latestResult", JsonNodeFactory.instance.nullNode());
        } else {
            ObjectNode result = JsonNodeFactory.instance.objectNode();
            result.put("summary", preview(pack.summary(), 200));
            result.set("openQuestions", limitedArray(pack.openQuestions(), 3));
            result.set("nextSteps", limitedArray(pack.nextSteps(), 2));
            result.put("submittedAt", pack.createdAt().toString());
            node.set("latestResult", result);
        }
        String assistant = events.latestOfType(
                        session.sessionId(), SessionEventType.TURN_ENDED)
                .map(event -> payloadText(event.payload(), "lastAssistantMessage"))
                .orElse(null);
        node.put("lastAssistantMessage", preview(assistant, 200));
        node.put("routingState", routingState(session, running, pack));
        return node;
    }

    private String routingState(Session session, boolean running, ResultPack pack) {
        if (session.status() == SessionStatus.ENDED) {
            return "ENDED";
        }
        if (running) {
            return "RUNNING";
        }
        if (session.status() == SessionStatus.DORMANT) {
            return "DORMANT";
        }
        if (pack != null && hasItems(pack.openQuestions())) {
            return "WAITING_INPUT";
        }
        if (pack != null) {
            return "COMPLETED";
        }
        return "IDLE";
    }

    private boolean hasItems(String text) {
        JsonNode value = jsonValue(text);
        return value != null && value.isArray() && value.size() > 0;
    }

    private JsonNode limitedArray(String text, int limit) {
        JsonNode value = jsonValue(text);
        if (value == null || !value.isArray()) {
            return value;
        }
        ArrayNode out = mapper.createArrayNode();
        int count = 0;
        for (JsonNode item : value) {
            if (count++ >= limit) {
                break;
            }
            out.add(item);
        }
        return out;
    }

    private String payloadText(String payload, String field) {
        if (payload == null) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(payload);
            JsonNode value = node.get(field);
            return value != null && value.isTextual() ? value.asText() : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private void promptPreferences(HttpExchange exchange) throws IOException {
        requireWorkbench();
        if (promptPreferences == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        PrincipalContext who = identity();
        if ("GET".equals(exchange.getRequestMethod())) {
            json(exchange, 200, preferenceView(promptPreferences.get(who.principal())));
            return;
        }
        if ("PUT".equals(exchange.getRequestMethod())) {
            JsonNode request = body(exchange);
            ResponseStyle responseStyle;
            PromptLanguage language;
            FormattingStyle formatting;
            String instructions;
            String commonPrompt;
            String mainPrompt;
            String workerPrompt;
            String subagentPrompt;
            try {
                responseStyle = enumField(request, "responseStyle",
                        ResponseStyle.class, ResponseStyle.CONCISE);
                language = enumField(request, "language",
                        PromptLanguage.class, PromptLanguage.FOLLOW);
                formatting = enumField(request, "formatting",
                        FormattingStyle.class, FormattingStyle.MINIMAL);
                instructions = strictOptionalText(request, "instructions");
                commonPrompt = strictOptionalText(request, "commonPrompt");
                mainPrompt = strictOptionalText(request, "mainPrompt");
                workerPrompt = strictOptionalText(request, "workerPrompt");
                subagentPrompt = strictOptionalText(request, "subagentPrompt");
            } catch (IllegalArgumentException invalid) {
                error(exchange, 400, "E_PREFERENCE_FIELD");
                return;
            }
            if (!withinPromptLimit(instructions, commonPrompt, mainPrompt,
                    workerPrompt, subagentPrompt)) {
                error(exchange, 400, "E_PREFERENCE_TOO_LONG");
                return;
            }
            PromptPreferences saved = promptPreferences.save(who.principal(),
                    new PromptPreferencesDraft(responseStyle, language, formatting,
                            instructions, commonPrompt, mainPrompt,
                            workerPrompt, subagentPrompt));
            json(exchange, 200, preferenceView(saved));
            return;
        }
        error(exchange, 405, "E_METHOD");
    }

    private void promptContext(HttpExchange exchange) throws IOException {
        requireWorkbench();
        if (!"GET".equals(exchange.getRequestMethod())) {
            error(exchange, 405, "E_METHOD");
            return;
        }
        if (promptPreferences == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        PrincipalContext who = identity();
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.set("preferences", preferenceView(promptPreferences.get(who.principal())));
        ArrayNode tasksNode = mapper.createArrayNode();
        tasks.list(who.tenant().tenantId(), who.principal().principalId(), ArchivedFilter.ALL)
                .forEach(task -> {
                    ObjectNode node = JsonNodeFactory.instance.objectNode();
                    node.put("taskId", task.taskId());
                    node.put("title", task.title());
                    node.put("description", task.description());
                    node.put("instructions", task.instructions());
                    tasksNode.add(node);
                });
        response.set("tasks", tasksNode);
        json(exchange, 200, response);
    }

    private ObjectNode preferenceView(PromptPreferences preferences) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("responseStyle", preferences.responseStyle().name());
        node.put("language", preferences.language().name());
        node.put("formatting", preferences.formatting().name());
        node.put("instructions", preferences.instructions());
        node.put("commonPrompt", preferences.commonPrompt());
        node.put("mainPrompt", preferences.mainPrompt());
        node.put("workerPrompt", preferences.workerPrompt());
        node.put("subagentPrompt", preferences.subagentPrompt());
        node.put("updatedAt", preferences.updatedAt() == null
                ? null : preferences.updatedAt().toString());
        return node;
    }

    private static <E extends Enum<E>> E enumField(JsonNode node, String field,
                                                   Class<E> type, E fallback) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException(field);
        }
        return Enum.valueOf(type, value.asText());
    }

    private static String pathId(String path, String suffix) {
        String prefix = "/moss/web/session/";
        int end = path.length() - suffix.length();
        if (end <= prefix.length()) {
            return null;
        }
        return path.substring(prefix.length(), end);
    }

    private static boolean withinPromptLimit(String... values) {
        for (String value : values) {
            if (value != null && value.codePointCount(0, value.length())
                    > PromptPreferences.MAX_PROMPT_LENGTH) {
                return false;
            }
        }
        return true;
    }

    private static boolean withinTaskFieldLimit(String value) {
        return value == null || value.codePointCount(0, value.length())
                <= PromptPreferences.MAX_PROMPT_LENGTH;
    }

    /** Tool Guard 关闭时服务端没有在途台账；本地会话由节点上报的运行态决定。 */
    private boolean sessionRunning(String sessionId) {
        if (turnLedger != null && turnLedger.current(sessionId).isPresent()) {
            return true;
        }
        return nodeAssignments != null && nodeAssignments.localSessionRunning(sessionId);
    }

    private boolean hasRunningSession(String taskId) {
        PrincipalContext who = identity();
        return sessions.listByTask(who.tenant().tenantId(), who.principal().principalId(), taskId)
                .stream()
                .anyMatch(session -> sessionRunning(session.sessionId()));
    }

    private void taskItem(HttpExchange exchange, String taskId) throws IOException {
        requireWorkbench();
        if (taskId.isBlank() || taskId.contains("/")) {
            error(exchange, 404, "E_NOT_FOUND");
            return;
        }
        PrincipalContext who = identity();
        Task task = tasks.find(taskId).orElse(null);
        if (task == null || !task.tenantId().equals(who.tenant().tenantId())
                || !task.principalId().equals(who.principal().principalId())) {
            error(exchange, 404, "E_TASK_NOT_FOUND");
            return;
        }
        if ("GET".equals(exchange.getRequestMethod())) {
            if (!requireMainSession(queryParam(exchange, "actorSessionId"), exchange)) {
                return;
            }
            ObjectNode response = taskView(task);
            ArrayNode sessionsNode = mapper.createArrayNode();
            sessions.listByTask(who.tenant().tenantId(), who.principal().principalId(), taskId)
                    .stream()
                    .filter(session -> Assignment.DEFAULT_NODE.equals(session.nodeId())
                            || session.status() != SessionStatus.ENDED)
                    .forEach(session -> sessionsNode.add(sessionView(session)));
            ArrayNode resultsNode = mapper.createArrayNode();
            results.listByTask(taskId).forEach(result -> resultsNode.add(resultView(result)));
            response.set("sessions", sessionsNode);
            response.set("results", resultsNode);
            json(exchange, 200, response);
            return;
        }
        if ("PATCH".equals(exchange.getRequestMethod())) {
            JsonNode request = body(exchange);
            String actorSessionId = optionalText(request, "actorSessionId");
            if (!requireMainSession(actorSessionId, exchange)) {
                return;
            }
            if (request.has("status") || request.has("goal") || request.has("acceptance")
                    || request.has("nodeId") || request.has("projectDir")) {
                error(exchange, 400, "E_TASK_FIELD");
                return;
            }
            boolean hasTitle = request.has("title");
            boolean hasDescription = request.has("description");
            boolean hasInstructions = request.has("instructions");
            boolean hasArchived = request.has("archived");
            String title = optionalText(request, "title");
            String description;
            String instructions;
            try {
                description = strictOptionalText(request, "description");
                instructions = strictOptionalText(request, "instructions");
            } catch (IllegalArgumentException invalid) {
                error(exchange, 400, "E_TASK_FIELD");
                return;
            }
            if (!withinTaskFieldLimit(description)) {
                error(exchange, 400, "E_TASK_DESCRIPTION");
                return;
            }
            if (!withinTaskFieldLimit(instructions)) {
                error(exchange, 400, "E_TASK_INSTRUCTIONS");
                return;
            }
            if (hasTitle && title == null) {
                error(exchange, 400, "E_TITLE_REQUIRED");
                return;
            }
            Boolean archived = null;
            if (hasArchived) {
                JsonNode node = request.get("archived");
                if (node == null || !node.isBoolean()) {
                    error(exchange, 400, "E_TASK_FIELD");
                    return;
                }
                archived = node.asBoolean();
            }
            boolean contentChanged = hasTitle || hasDescription || hasInstructions;
            if (task.archived() && contentChanged) {
                error(exchange, 409, "E_TASK_ARCHIVED");
                return;
            }
            boolean archivedChanged = archived != null && archived != task.archived();
            if (archivedChanged && archived && hasRunningSession(taskId)) {
                error(exchange, 409, "E_TASK_BUSY");
                return;
            }
            Task updated = task;
            if (contentChanged) {
                updated = tasks.update(taskId,
                        hasTitle ? title : task.title(),
                        hasDescription ? description : task.description(),
                        hasInstructions ? instructions : task.instructions());
            }
            if (archivedChanged) {
                updated = tasks.setArchived(taskId, archived);
                if (archived) {
                    attention.cancelForTask(identity().principal(), taskId,
                            "system:archive", "task archived");
                }
            }
            if (contentChanged || archivedChanged) {
                recordEvent("task-" + taskId, taskId, SessionEventType.TASK_UPDATED,
                        taskView(updated));
            }
            json(exchange, 200, taskView(updated));
            return;
        }
        error(exchange, 405, "E_METHOD");
    }

    private void attentionCollection(HttpExchange exchange) throws IOException {
        requireWorkbench();
        PrincipalContext who = identity();
        if ("GET".equals(exchange.getRequestMethod())) {
            if (!requireMainSession(queryParam(exchange, "actorSessionId"), exchange)) {
                return;
            }
            AttentionQuery query;
            try {
                query = attentionQuery(exchange);
            } catch (IllegalArgumentException invalid) {
                error(exchange, 400, "E_ATTENTION_FILTER");
                return;
            }
            ArrayNode array = mapper.createArrayNode();
            attention.list(who.principal(), query)
                    .forEach(item -> array.add(attentionView(item)));
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.set("attention", array);
            json(exchange, 200, response);
            return;
        }
        if ("POST".equals(exchange.getRequestMethod())) {
            JsonNode request = body(exchange);
            AttentionEnvelope envelope;
            try {
                envelope = envelope(request);
            } catch (IllegalArgumentException invalid) {
                error(exchange, 400, "E_ATTENTION_ENVELOPE");
                return;
            }
            if (envelope.actions() != null && !validActions(envelope.actions())) {
                error(exchange, 400, "E_ATTENTION_ACTION");
                return;
            }
            String resolvedAssignment = attentionAssignmentId(
                    who, envelope, exchange);
            if (resolvedAssignment == INVALID_ATTENTION_ASSIGNMENT) {
                return;
            }
            if (!java.util.Objects.equals(resolvedAssignment, envelope.assignmentId())) {
                envelope = new AttentionEnvelope(
                        envelope.schemaVersion(), envelope.producer(), envelope.kind(),
                        envelope.title(), envelope.body(), envelope.taskId(),
                        envelope.sessionId(), envelope.actions(), envelope.dismissible(),
                        envelope.dedupeKey(), envelope.expiresAt(), envelope.payload(),
                        resolvedAssignment);
            }
            if (AttentionKinds.APPROVAL.equals(envelope.kind())
                    && (AttentionPolicyService.DEFAULT_APPROVAL_PRODUCER.equals(
                            envelope.producer())
                        || "moss.task-tools".equals(envelope.producer()))) {
                // 创建同意只属于 MainSession 的 session_spawn；Worker 不能开审批项。
                if (envelope.sessionId() == null) {
                    error(exchange, 403, "E_NOT_MAIN_SESSION");
                    return;
                }
                if (!requireMainSession(envelope.sessionId(), exchange)) {
                    return;
                }
            }
            AttentionService.EmitResult result =
                    attention.emitResult(who.principal(), envelope);
            json(exchange, result.deduped() ? 200 : 201,
                    attentionView(result.item()));
            return;
        }
        error(exchange, 405, "E_METHOD");
    }

    private AttentionQuery attentionQuery(HttpExchange exchange) {
        String stateText = queryParam(exchange, "state");
        AttentionState state;
        if (stateText == null || stateText.isBlank()) {
            state = AttentionState.OPEN;
        } else if ("all".equalsIgnoreCase(stateText)) {
            state = null;
        } else {
            state = AttentionState.valueOf(stateText.trim().toUpperCase(Locale.ROOT));
        }
        String limitText = queryParam(exchange, "limit");
        int limit = 100;
        if (limitText != null && !limitText.isBlank()) {
            limit = Integer.parseInt(limitText.trim());
        }
        return new AttentionQuery(state,
                blankToNull(queryParam(exchange, "producer")),
                blankToNull(queryParam(exchange, "kind")),
                blankToNull(queryParam(exchange, "taskId")),
                blankToNull(queryParam(exchange, "sessionId")),
                limit);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private AttentionEnvelope envelope(JsonNode request) {
        int schemaVersion = 1;
        JsonNode versionNode = request.get("schemaVersion");
        if (versionNode != null && !versionNode.isNull()) {
            if (!versionNode.isIntegralNumber()) {
                throw new IllegalArgumentException("schemaVersion 必须是整数");
            }
            schemaVersion = versionNode.asInt();
        }
        if (!request.path("producer").isTextual()) {
            throw new IllegalArgumentException("producer 必须是字符串");
        }
        if (!request.path("kind").isTextual()) {
            throw new IllegalArgumentException("kind 必须是字符串");
        }
        if (!request.path("title").isTextual()) {
            throw new IllegalArgumentException("title 必须是字符串");
        }
        String body = strictOptionalText(request, "body");
        JsonNode refs = request.get("refs");
        String taskId = null;
        String sessionId = null;
        if (refs != null && !refs.isNull()) {
            if (!refs.isObject()) {
                throw new IllegalArgumentException("refs 必须是对象");
            }
            taskId = strictOptionalText(refs, "taskId");
            sessionId = strictOptionalText(refs, "sessionId");
        }
        if (taskId == null) {
            taskId = strictOptionalText(request, "taskId");
        }
        if (sessionId == null) {
            sessionId = strictOptionalText(request, "sessionId");
        }
        JsonNode actionsNode = request.get("actions");
        if (actionsNode != null && !actionsNode.isNull() && !actionsNode.isArray()) {
            throw new IllegalArgumentException("actions 必须是数组");
        }
        JsonNode payloadNode = request.get("payload");
        if (payloadNode != null && !payloadNode.isNull()) {
            if (!payloadNode.isObject()) {
                throw new IllegalArgumentException("payload 必须是对象");
            }
            if (payloadNode.size() > 64) {
                throw new IllegalArgumentException("payload 最多 64 个键");
            }
            if (payloadNode.toString().getBytes(StandardCharsets.UTF_8).length > 16 * 1024) {
                throw new IllegalArgumentException("payload 超过 16 KiB");
            }
        }
        Instant expiresAt = null;
        String expires = strictOptionalText(request, "expiresAt");
        if (expires != null) {
            try {
                expiresAt = Instant.parse(expires);
            } catch (java.time.DateTimeException invalid) {
                throw new IllegalArgumentException("expiresAt 不是合法时间", invalid);
            }
        }
        JsonNode dismissibleNode = request.get("dismissible");
        boolean dismissible = true;
        if (dismissibleNode != null && !dismissibleNode.isNull()) {
            if (!dismissibleNode.isBoolean()) {
                throw new IllegalArgumentException("dismissible 必须是布尔值");
            }
            dismissible = dismissibleNode.asBoolean();
        }
        String dedupeKey = strictOptionalText(request, "dedupeKey");
        if (dedupeKey != null && dedupeKey.length() > 200) {
            throw new IllegalArgumentException("dedupeKey 超过 200 字符");
        }
        String assignmentId = strictOptionalText(request, "assignmentId");
        if (assignmentId == null && refs != null && refs.isObject()) {
            assignmentId = strictOptionalText(refs, "assignmentId");
        }
        return new AttentionEnvelope(
                schemaVersion,
                request.path("producer").asText(),
                request.path("kind").asText(),
                request.path("title").asText(),
                body,
                taskId,
                sessionId,
                actionsNode == null || actionsNode.isNull() ? null : actionsNode.toString(),
                dismissible,
                dedupeKey,
                expiresAt,
                payloadNode == null || payloadNode.isNull() ? null : payloadNode.toString(),
                assignmentId);
    }

    private static final String INVALID_ATTENTION_ASSIGNMENT = "\u0000invalid";

    /**
     * 主会话当前未结束 DSH 轮次号，作为确认卡片的历史锚点；没有打开的轮次时返回 null。
     * TURN_STARTED payload 由 runtime plugin 透传 DSH event.data.turn。
     */
    private String currentTurnNumber(String sessionId) {
        if (events == null) {
            return null;
        }
        var start = events.latestOfType(sessionId, SessionEventType.TURN_STARTED);
        if (start.isEmpty()) {
            return null;
        }
        var end = events.latestOfType(sessionId, SessionEventType.TURN_ENDED);
        if (end.isPresent() && end.get().seq() > start.get().seq()) {
            return null;
        }
        return turnNumberFromPayload(jsonValue(start.get().payload()));
    }

    private static String turnNumberFromPayload(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            return null;
        }
        JsonNode turn = payload.path("turn");
        if (turn.isIntegralNumber()) {
            return turn.asText();
        }
        if (turn.isTextual() && !turn.asText().isBlank()) {
            return turn.asText().trim();
        }
        return null;
    }

    /**
     * 旧提案没有持久 anchorTurn 时，按 createdAt 落入的 TURN_STARTED/TURN_ENDED 区间回填，
     * 保证历史已确认/已取消卡片在新浏览器也能回到原轮次。
     */
    private String legacyAnchorTurn(String sessionId, Instant createdAt) {
        if (events == null || createdAt == null) {
            return null;
        }
        List<SessionEvent> all = events.listAfter(sessionId, 0, 5000);
        Map<String, Instant> starts = new java.util.HashMap<>();
        Map<String, Instant> ends = new java.util.HashMap<>();
        for (SessionEvent event : all) {
            if (event.occurredAt() == null) {
                continue;
            }
            if (event.type() == SessionEventType.TURN_STARTED) {
                String turn = turnNumberFromPayload(jsonValue(event.payload()));
                if (turn != null) {
                    starts.put(turn, event.occurredAt());
                }
            } else if (event.type() == SessionEventType.TURN_ENDED) {
                String turn = turnNumberFromPayload(jsonValue(event.payload()));
                if (turn != null) {
                    ends.put(turn, event.occurredAt());
                }
            }
        }
        String bestTurn = null;
        Instant bestStart = null;
        String fallbackTurn = null;
        Instant fallbackStart = null;
        for (Map.Entry<String, Instant> entry : starts.entrySet()) {
            Instant startAt = entry.getValue();
            if (startAt.isAfter(createdAt)) {
                continue;
            }
            String turn = entry.getKey();
            Instant endAt = ends.get(turn);
            boolean active = endAt == null || !createdAt.isAfter(endAt);
            if (active && (bestStart == null || startAt.isAfter(bestStart))) {
                bestTurn = turn;
                bestStart = startAt;
            }
            if (fallbackStart == null || startAt.isAfter(fallbackStart)) {
                fallbackTurn = turn;
                fallbackStart = startAt;
            }
        }
        // 区间匹配优先；没有匹配时退回 createdAt 之前最近一次 TURN_STARTED。
        return bestTurn != null ? bestTurn : fallbackTurn;
    }

    private boolean hasTurnStartEvent(String sessionId) {
        return events != null && events.latestOfType(
                sessionId, SessionEventType.TURN_STARTED).isPresent();
    }

    private String currentTurnAssignmentId(String sessionId) {
        if (events == null) {
            return null;
        }
        java.util.Optional<SessionEvent> start = events.latestOfType(
                sessionId, SessionEventType.TURN_STARTED);
        if (start.isEmpty()) {
            return null;
        }
        java.util.Optional<SessionEvent> end = events.latestOfType(
                sessionId, SessionEventType.TURN_ENDED);
        if (end.isPresent() && end.get().seq() > start.get().seq()) {
            return null;
        }
        String assignmentId = start.get().assignmentId();
        return assignmentId == null || assignmentId.isBlank() ? null : assignmentId;
    }

    private String newestActiveAssignmentId(String tenantId, String principalId,
                                            String sessionId) {
        Instant now = Instant.now();
        for (Assignment candidate : assignments.listByTarget(
                tenantId, principalId, sessionId, 20)) {
            if (candidate.cancelled()) {
                continue;
            }
            if (assignments.stage(candidate, now) == AssignmentStage.REPORTED) {
                continue;
            }
            return candidate.assignmentId();
        }
        return null;
    }

    private static java.util.List<String> clearedRequestIds(JsonNode request) {
        JsonNode node = request == null ? null : request.get("clearedRequestIds");
        if (node == null || !node.isArray()) {
            return java.util.List.of();
        }
        java.util.List<String> result = new java.util.ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual() && !item.asText().isBlank()) {
                result.add(item.asText().trim());
            }
        }
        return result;
    }

    /**
     * 显式 assignmentId 必须属于当前 Principal 且指向同一 target Session；
     * 未显式携带时优先按当前未结束 TURN_STARTED 的归因，只有完全没有轮次事件
     * 时才按 Session 当前未终态的最新 Assignment best-effort 关联。
     */
    private String attentionAssignmentId(PrincipalContext who, AttentionEnvelope envelope,
                                         HttpExchange exchange) throws IOException {
        if (assignments == null) {
            return envelope.assignmentId();
        }
        String tenantId = who.tenant().tenantId();
        String principalId = who.principal().principalId();
        if (envelope.assignmentId() != null) {
            Assignment found = assignments.find(tenantId, principalId, envelope.assignmentId())
                    .orElse(null);
            if (found == null || (envelope.sessionId() != null
                    && !found.targetSessionId().equals(envelope.sessionId()))) {
                error(exchange, 400, "E_ASSIGNMENT_INVALID");
                return INVALID_ATTENTION_ASSIGNMENT;
            }
            return found.assignmentId();
        }
        if (envelope.sessionId() == null || envelope.sessionId().isBlank()) {
            return null;
        }
        // 有轮次事件时以当前轮归因为准：人类直接轮或子会话报告轮没有 Assignment，
        // 不能因为 Session 上还有历史 active Assignment 就伪造关联。
        if (events != null) {
            java.util.Optional<SessionEvent> latestStart = events.latestOfType(
                    envelope.sessionId(), SessionEventType.TURN_STARTED);
            if (latestStart.isPresent()) {
                java.util.Optional<SessionEvent> latestEnd = events.latestOfType(
                        envelope.sessionId(), SessionEventType.TURN_ENDED);
                if (latestEnd.isPresent() && latestEnd.get().seq() > latestStart.get().seq()) {
                    return null;
                }
                String active = latestStart.get().assignmentId();
                if (active == null || active.isBlank()) {
                    return null;
                }
                Assignment found = assignments.find(tenantId, principalId, active).orElse(null);
                return found != null && found.targetSessionId().equals(envelope.sessionId())
                        ? found.assignmentId() : null;
            }
        }
        Instant now = Instant.now();
        for (Assignment candidate : assignments.listByTarget(
                tenantId, principalId, envelope.sessionId(), 20)) {
            if (candidate.cancelled()) {
                continue;
            }
            if (assignments.stage(candidate, now) == AssignmentStage.REPORTED) {
                continue;
            }
            return candidate.assignmentId();
        }
        return null;
    }

    private static String strictOptionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException(field + " 必须是字符串");
        }
        return value.asText().isBlank() ? null : value.asText();
    }

    private boolean validActions(String actions) {
        try {
            JsonNode node = mapper.readTree(actions);
            if (node == null || !node.isArray() || node.size() > 3) {
                return false;
            }
            for (JsonNode action : node) {
                if (!action.isObject()) {
                    return false;
                }
                String id = text(action, "id");
                String label = text(action, "label");
                String target = text(action, "target");
                if (id == null || id.isBlank() || id.length() > 32
                        || label == null || label.isBlank() || label.length() > 40
                        || !("main".equals(target) || "session".equals(target)
                        || "task".equals(target))) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private void attentionItem(HttpExchange exchange, String attentionId) throws IOException {
        requireWorkbench();
        if (attentionId.isBlank() || attentionId.contains("/")) {
            error(exchange, 404, "E_ATTENTION_NOT_FOUND");
            return;
        }
        requireMethod(exchange, "GET");
        String actorSessionId = queryParam(exchange, "actorSessionId");
        if (actorSessionId != null && !actorSessionId.isBlank()) {
            if (!requireMainSession(actorSessionId, exchange)) {
                return;
            }
        }
        AttentionItem item = attention.get(identity().principal(), attentionId);
        json(exchange, 200, attentionView(item));
    }

    private void attentionTransition(HttpExchange exchange, String attentionId)
            throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        if (attentionId.isBlank() || attentionId.contains("/")) {
            error(exchange, 404, "E_ATTENTION_NOT_FOUND");
            return;
        }
        JsonNode request = body(exchange);
        String target = optionalText(request, "to");
        if (target == null) {
            target = optionalText(request, "state");
        }
        if (target == null) {
            target = "RESOLVED";
        }
        AttentionState to;
        try {
            to = AttentionState.valueOf(target.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            error(exchange, 400, "E_ATTENTION_STATE");
            return;
        }
        if (to != AttentionState.RESOLVED && to != AttentionState.CANCELLED) {
            error(exchange, 400, "E_ATTENTION_STATE");
            return;
        }
        String by = optionalText(request, "by");
        if (by == null) {
            by = optionalText(request, "resolvedBy");
        }
        AttentionItem item = attention.transition(
                identity().principal(), attentionId, to, by,
                optionalText(request, "reason"));
        json(exchange, 200, attentionView(item));
    }

    private void attentionProducers(HttpExchange exchange) throws IOException {
        requireWorkbench();
        if (attentionPolicies == null) {
            error(exchange, 503, "E_ATTENTION_POLICY_UNAVAILABLE");
            return;
        }
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String producer = text(request, "producer");
        JsonNode kindsNode = request.get("kinds");
        if (producer == null || kindsNode == null || !kindsNode.isArray()
                || kindsNode.isEmpty()) {
            error(exchange, 400, "E_ATTENTION_PRODUCER");
            return;
        }
        List<AttentionPolicy> kinds = new java.util.ArrayList<>();
        try {
            for (JsonNode kindNode : kindsNode) {
                String kind = text(kindNode, "kind");
                if (kind == null) {
                    error(exchange, 400, "E_ATTENTION_PRODUCER");
                    return;
                }
                JsonNode enabledNode = kindNode.get("defaultEnabled");
                boolean enabled = enabledNode != null && enabledNode.isBoolean()
                        && enabledNode.asBoolean();
                Integer ttl = kindNode.path("ttlSeconds").isNumber()
                        ? kindNode.path("ttlSeconds").asInt() : null;
                kinds.add(new AttentionPolicy(producer, kind, enabled, ttl, null));
            }
            attentionPolicies.register(identity().principal(), producer, kinds);
        } catch (IllegalArgumentException invalid) {
            error(exchange, 400, "E_ATTENTION_PRODUCER");
            return;
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("registered", true);
        response.put("producer", producer);
        json(exchange, 200, response);
    }

    private void attentionPoliciesCollection(HttpExchange exchange) throws IOException {
        requireWorkbench();
        if (attentionPolicies == null) {
            error(exchange, 503, "E_ATTENTION_POLICY_UNAVAILABLE");
            return;
        }
        PrincipalContext who = identity();
        if ("GET".equals(exchange.getRequestMethod())) {
            json(exchange, 200, policiesView(attentionPolicies.effective(who.principal())));
            return;
        }
        if ("PUT".equals(exchange.getRequestMethod())) {
            JsonNode request = body(exchange);
            JsonNode policiesNode = request.get("policies");
            if (policiesNode == null || !policiesNode.isArray() || policiesNode.isEmpty()) {
                error(exchange, 400, "E_ATTENTION_POLICY");
                return;
            }
            List<AttentionPolicy> updates = new java.util.ArrayList<>();
            List<AttentionPolicy> current = attentionPolicies.effective(who.principal());
            try {
                for (JsonNode node : policiesNode) {
                    String producer = text(node, "producer");
                    String kind = text(node, "kind");
                    JsonNode enabledNode = node.get("enabled");
                    if (producer == null || kind == null || enabledNode == null
                            || !enabledNode.isBoolean()) {
                        error(exchange, 400, "E_ATTENTION_POLICY");
                        return;
                    }
                    JsonNode ttlNode = node.get("ttlSeconds");
                    Integer ttl;
                    if (ttlNode == null || ttlNode.isNull()) {
                        // 只改 enabled 时保留已有 TTL，避免顺手清空。
                        ttl = current.stream()
                                .filter(rule -> rule.producer().equals(producer)
                                        && rule.kind().equals(kind))
                                .findFirst()
                                .map(AttentionPolicy::ttlSeconds)
                                .orElse(null);
                    } else if (ttlNode.isNumber()) {
                        ttl = ttlNode.asInt();
                    } else {
                        error(exchange, 400, "E_ATTENTION_POLICY");
                        return;
                    }
                    updates.add(new AttentionPolicy(producer, kind,
                            enabledNode.asBoolean(), ttl, null));
                }
                json(exchange, 200, policiesView(
                        attentionPolicies.update(who.principal(), updates)));
            } catch (IllegalArgumentException invalid) {
                error(exchange, 400, "E_ATTENTION_POLICY");
            }
            return;
        }
        error(exchange, 405, "E_METHOD");
    }

    private ObjectNode policiesView(List<AttentionPolicy> policies) {
        ArrayNode array = mapper.createArrayNode();
        for (AttentionPolicy policy : policies) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            node.put("producer", policy.producer());
            node.put("kind", policy.kind());
            node.put("enabled", policy.enabled());
            if (policy.ttlSeconds() == null) {
                node.putNull("ttlSeconds");
            } else {
                node.put("ttlSeconds", policy.ttlSeconds());
            }
            array.add(node);
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.set("policies", array);
        return response;
    }

    private void resultSubmit(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String taskId = text(request, "taskId");
        String sessionId = text(request, "sessionId");
        String summary = text(request, "summary");
        String actorSessionId = text(request, "actorSessionId");
        if (taskId == null || sessionId == null || summary == null || summary.isBlank()) {
            error(exchange, 400, "E_RESULT_INCOMPLETE");
            return;
        }
        // 结果包是项目会话自己的收口动作：主会话、兄弟会话不能代交。
        // 错误码统一，不区分「不是 worker」与「不是你自己」。
        if (actorSessionId == null || !actorSessionId.equals(sessionId)) {
            error(exchange, 403, "E_NOT_WORKER_SESSION");
            return;
        }
        PrincipalContext who = identity();
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null || !session.scope().equals(currentScope())) {
            error(exchange, 404, "E_RESULT_TARGET");
            return;
        }
        // 先判角色：主会话即使拿自己的 id 也不能走结果包提交。
        if (session.role() != SessionRole.WORKER) {
            error(exchange, 403, "E_NOT_WORKER_SESSION");
            return;
        }
        Task task = tasks.find(taskId).orElse(null);
        if (task == null
                || !task.tenantId().equals(who.tenant().tenantId())
                || !task.principalId().equals(who.principal().principalId())
                || !taskId.equals(task.taskId())
                || !taskId.equals(session.taskId())) {
            error(exchange, 404, "E_RESULT_TARGET");
            return;
        }
        try {
            JsonNode openQuestionsNode = request.get("openQuestions");
            String openQuestionsJson = jsonArrayText(openQuestionsNode);
            ResultPack pack = results.record(who.principal(), task, session, summary,
                    jsonArrayText(request.get("artifacts")),
                    jsonArrayText(request.get("evidence")),
                    openQuestionsJson,
                    jsonArrayText(request.get("nextSteps")));
            turnWaitingInput.put(sessionId,
                    openQuestionsNode != null && openQuestionsNode.isArray()
                            && openQuestionsNode.size() > 0);
            recordEvent(sessionId, taskId, SessionEventType.RESULT_READY,
                    JsonNodeFactory.instance.objectNode()
                            .put("resultId", pack.resultId())
                            .put("taskId", taskId));
            json(exchange, 200, resultView(pack));
        } catch (IllegalArgumentException invalid) {
            error(exchange, 400, "E_RESULT_FIELDS");
        }
    }

    private String jsonArrayText(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("结果字段必须是数组");
        }
        return node.toString();
    }

    private void resultItem(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "GET");
        ResultPack pack = results.findBySession(sessionId).orElse(null);
        if (pack == null || !pack.principalId().equals(identity().principal().principalId())) {
            error(exchange, 404, "E_RESULT_NOT_FOUND");
            return;
        }
        json(exchange, 200, resultView(pack));
    }

    /** session_spawn 在 DSH 原生审批通过后预留 Worker：把子会话挂到该 Task。 */
    private void taskReserve(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String taskId = text(request, "taskId");
        String sessionId = text(request, "sessionId");
        String parentSessionId = text(request, "parentSessionId");
        String label = text(request, "label");
        if (taskId == null || sessionId == null || parentSessionId == null || label == null) {
            error(exchange, 400, "E_SPAWN_INCOMPLETE");
            return;
        }
        PrincipalContext who = identity();
        Task task = tasks.find(taskId).orElse(null);
        if (task == null || !task.tenantId().equals(who.tenant().tenantId())
                || !task.principalId().equals(who.principal().principalId())) {
            error(exchange, 404, "E_TASK_NOT_FOUND");
            return;
        }
        // 归档是只读边界；不能再往已归档的项目里启 Worker。
        if (task.archived()) {
            error(exchange, 409, "E_TASK_ARCHIVED");
            return;
        }
        WorkerFlow flow = workerFlow();
        Session session = flow == null
                ? sessions.adoptWorker(currentScope(), sessionId, taskId,
                        parentSessionId, label, Instant.now())
                : flow.createWorker(currentScope(), sessionId, taskId, parentSessionId,
                        label, "MAIN", null, Instant.now());
        json(exchange, 200, sessionView(session));
    }

    /**
     * 人在项目里直接新建 Worker：浏览器先让 DSH 建好空白会话，再把它登记到 Task。
     *
     * <p>与 {@link #taskReserve} 的区别：人点击就是确认，不经过 DSH 审批；parent 固定为
     * 当前 Principal 的 MAIN，cwd 必须是 Task 的私有目录。审计记 {@code actor=HUMAN}。
     */
    private void taskSessionLink(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String taskId = text(request, "taskId");
        String sessionId = text(request, "sessionId");
        String cwd = text(request, "cwd");
        if (taskId == null || taskId.isBlank()) {
            error(exchange, 400, "E_TASK_NOT_FOUND");
            return;
        }
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        // discard 之后的迟到 link 不能把已放弃的会话重新挂回项目。
        if (discardedSessions.containsKey(sessionId)) {
            error(exchange, 409, "E_SESSION_DISCARDED");
            return;
        }
        PrincipalContext who = identity();
        Task task = tasks.find(taskId).orElse(null);
        if (task == null || !task.tenantId().equals(who.tenant().tenantId())
                || !task.principalId().equals(who.principal().principalId())) {
            error(exchange, 404, "E_TASK_NOT_FOUND");
            return;
        }
        Session existing = sessions.find(sessionId).orElse(null);
        // 会话 id 来自浏览器；共享 PG 下不能碰别的 Principal 的会话。
        if (existing != null && !existing.scope().equals(currentScope())) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        // DSH 的 session/created 可能已抢先采纳：没有 MAIN 时它会把这条例会话升成 MAIN。
        // 这条创建流程已经失败，把刚升格、尚未归属 Task 的会话收掉，原 MAIN 之后仍可恢复。
        if (existing != null && existing.role() == SessionRole.MAIN) {
            abandonUnlinked(sessionId);
            error(exchange, 409, "E_SESSION_BECAME_MAIN");
            return;
        }
        if (task.archived()) {
            error(exchange, 409, "E_TASK_ARCHIVED");
            return;
        }
        Path root = workspaceRoot.get();
        if (root == null) {
            error(exchange, 503, "E_WORKSPACE_UNAVAILABLE");
            return;
        }
        if (!taskCwdMatches(root, task, cwd)) {
            error(exchange, 400, "E_TASK_CWD");
            return;
        }
        Session main = sessions.findMain(who.tenant().tenantId(),
                who.principal().principalId()).filter(Session::resumable).orElse(null);
        if (main == null) {
            // 客户端不会清理这个分支；这里自己记墓碑并结束还没归属的会话，
            // 避免迟到的 session/created 把它升成新的 MAIN。
            abandonUnlinked(sessionId);
            error(exchange, 409, "E_NO_MAIN_SESSION");
            return;
        }
        if (main.sessionId().equals(sessionId)) {
            abandonUnlinked(sessionId);
            error(exchange, 409, "E_SESSION_BECAME_MAIN");
            return;
        }
        boolean alreadyLinked = existing != null && taskId.equals(existing.taskId());
        // 并发归档可能发生在入口检查之后；落库前再确认一次可写状态。
        Task latest = tasks.find(taskId).orElse(null);
        if (latest == null || latest.archived()) {
            error(exchange, 409, "E_TASK_ARCHIVED");
            return;
        }
        // 入口检查之后仍可能被 discard；落库前再看一次墓碑。
        if (discardedSessions.containsKey(sessionId)) {
            error(exchange, 409, "E_SESSION_DISCARDED");
            return;
        }
        Session worker;
        WorkerFlow flow = workerFlow();
        try {
            worker = flow != null && !alreadyLinked
                    ? flow.createWorker(currentScope(), sessionId, taskId,
                            main.sessionId(), null, "HUMAN", cwd, Instant.now())
                    : sessions.adoptWorker(currentScope(), sessionId, taskId,
                            main.sessionId(), null, Instant.now());
        } catch (TenancyAccessException failure) {
            // findMain 之后、adoptWorker 之前被并发采纳成 MAIN：收掉这条新会话再报错。
            Session current = sessions.find(sessionId).orElse(null);
            if (current != null && current.role() == SessionRole.MAIN
                    && current.taskId() == null) {
                abandonUnlinked(sessionId);
                error(exchange, 409, "E_SESSION_BECAME_MAIN");
                return;
            }
            throw failure;
        }
        if (!alreadyLinked && flow == null) {
            ObjectNode payload = JsonNodeFactory.instance.objectNode();
            payload.put("actor", "HUMAN");
            payload.put("taskId", taskId);
            payload.put("sessionId", sessionId);
            payload.put("cwd", cwd);
            // 确定性 eventId：并发重复链接由 session_events 的唯一约束去重。
            recordEvent("evt-worker-created-" + taskId + "-" + sessionId,
                    sessionId, taskId, SessionEventType.WORKER_CREATED, payload);
        }
        json(exchange, 200, sessionView(worker));
    }

    /** 放弃一次未完成的创建：记墓碑；重读当前行，未归属 Task 的会话直接结束（MAIN 也一样）。 */
    private void abandonUnlinked(String sessionId) {
        purgeDiscarded();
        discardedSessions.put(sessionId, Instant.now());
        Session current = sessions.find(sessionId).orElse(null);
        // 重读时可能冒出别的 Principal 的行；只结束本 Control 归属链下的会话。
        if (current == null || !current.scope().equals(currentScope())
                || current.taskId() != null) {
            return;
        }
        sessions.end(sessionId);
        ObjectNode payload = JsonNodeFactory.instance.objectNode();
        payload.put("actor", "HUMAN");
        payload.put("reason", "create-failed");
        recordEvent(sessionId, null, SessionEventType.SESSION_ENDED, payload);
    }

    /** 链接失败时结束刚创建、尚未归属 Task 的会话；已归属/MAIN 一律拒绝。 */
    private void taskSessionDiscard(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        String sessionId = text(body(exchange), "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        PrincipalContext who = identity();
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null) {
            // DSH 的 session/created 采纳可能还在路上。先记墓碑；采纳到达时直接结束，
            // 避免留下无法归属的半成品会话。
            abandonUnlinked(sessionId);
            ObjectNode pending = JsonNodeFactory.instance.objectNode();
            pending.put("discarded", true);
            pending.put("pending", true);
            json(exchange, 200, pending);
            return;
        }
        if (!session.scope().tenantId().equals(who.tenant().tenantId())
                || !session.scope().principalId().equals(who.principal().principalId())) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        if (session.role() == SessionRole.MAIN) {
            error(exchange, 409, "E_SESSION_IS_MAIN");
            return;
        }
        if (session.taskId() != null) {
            error(exchange, 409, "E_SESSION_LINKED");
            return;
        }
        // 墓碑保留到 TTL：discard 之后迟到的 link 必须被拒绝，不能 revive 已放弃的会话。
        abandoned(sessionId);
        sessions.end(sessionId);
        ObjectNode payload = JsonNodeFactory.instance.objectNode();
        payload.put("actor", "HUMAN");
        payload.put("reason", "create-failed");
        recordEvent(sessionId, null, SessionEventType.SESSION_ENDED, payload);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("discarded", true);
        json(exchange, 200, response);
    }

    private void abandoned(String sessionId) {
        purgeDiscarded();
        discardedSessions.put(sessionId, Instant.now());
    }

    private void purgeDiscarded() {
        Instant cutoff = Instant.now().minus(DISCARD_TTL);
        discardedSessions.entrySet().removeIf(entry -> entry.getValue().isBefore(cutoff));
    }

    /** 浏览器把 getTask 返回的 cwd 原样传回；允许挂载点符号链接，但不接受越界路径。 */
    private boolean taskCwdMatches(Path root, Task task, String cwd) {
        if (cwd == null || cwd.isBlank()) {
            return false;
        }
        Path expected;
        Path provided;
        try {
            expected = root.resolve(task.relativePath()).normalize();
            provided = Path.of(cwd).normalize();
        } catch (java.nio.file.InvalidPathException invalid) {
            return false;
        }
        if (provided.equals(expected)) {
            return true;
        }
        try {
            return Files.exists(expected) && Files.exists(provided)
                    && Files.isSameFile(expected, provided);
        } catch (IOException failure) {
            return false;
        }
    }

    private void taskSpawned(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        String sessionId = text(body(exchange), "sessionId");
        if (sessionId == null || !server.ownsSession(identity(), sessionId)) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        json(exchange, 200, response);
    }

    private void taskSpawnFailed(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        String sessionId = text(body(exchange), "sessionId");
        if (sessionId != null && server.ownsSession(identity(), sessionId)) {
            sessions.end(sessionId);
            ObjectNode payload = JsonNodeFactory.instance.objectNode();
            payload.put("actor", "HUMAN");
            payload.put("reason", "create-failed");
            recordEvent(sessionId, null, SessionEventType.SESSION_ENDED, payload);
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        json(exchange, 200, response);
    }

    private void workbenchEvents(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        String type = text(request, "type");
        if (sessionId == null || type == null) {
            error(exchange, 400, "E_EVENT_INCOMPLETE");
            return;
        }
        if (!server.ownsSession(identity(), sessionId)) {
            error(exchange, 403, "E_ACCESS_DENIED");
            return;
        }
        PrincipalContext who = identity();
        String eventId = optionalText(request, "eventId");
        if (eventId == null) {
            eventId = "evt_" + UUID.randomUUID();
        }
        String occurred = optionalText(request, "occurredAt");
        Instant at;
        try {
            at = occurred == null ? Instant.now() : Instant.parse(occurred);
        } catch (java.time.DateTimeException invalid) {
            error(exchange, 400, "E_EVENT_TIME");
            return;
        }
        SessionEventType eventType = sessionEventType(type);
        JsonNode payload = request.get("payload");
        String taskId = optionalText(request, "taskId");
        if (taskId == null) {
            taskId = sessions.find(sessionId).map(Session::taskId).orElse(null);
        }
        String assignmentId = optionalText(request, "assignmentId");
        String messageId = optionalText(request, "messageId");
        if (assignmentId != null) {
            if (assignments == null) {
                error(exchange, 503, "E_UNAVAILABLE");
                return;
            }
            Assignment linked = assignments.find(
                    who.tenant().tenantId(), who.principal().principalId(), assignmentId)
                    .orElse(null);
            if (linked == null
                    || (!sessionId.equals(linked.targetSessionId())
                    && !sessionId.equals(linked.dispatcherSessionId()))) {
                error(exchange, 400, "E_EVENT_ASSIGNMENT");
                return;
            }
        }
        String sourceText = optionalText(request, "source");
        SessionEventSource source = SessionEventSource.SYSTEM;
        if (sourceText != null && !sourceText.isBlank()) {
            try {
                source = SessionEventSource.valueOf(sourceText.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException invalid) {
                error(exchange, 400, "E_EVENT_SOURCE");
                return;
            }
        }
        try {
            WorkerFlow flow = workerFlow();
            Session eventSession = sessions == null ? null
                    : sessions.find(sessionId).orElse(null);
            if (flow != null && eventSession != null
                    && (eventType == SessionEventType.TURN_STARTED
                    || eventType == SessionEventType.TURN_ENDED)) {
                String turn = payload == null ? "" : payload.path("turn").asText("");
                String reasonKind = payload == null ? null
                        : blankToNull(payload.path("reason").path("kind").asText(""));
                String reasonCause = payload == null ? null
                        : blankToNull(payload.path("reason").path("reason").path("kind").asText(""));
                String errorCode = payload == null ? null
                        : blankToNull(payload.path("reason").path("error").path("code").asText(""));
                String errorMessage = payload == null ? null
                        : blankToNull(payload.path("reason").path("error").path("message").asText(""));
                if (errorMessage == null && payload != null) {
                    errorMessage = blankToNull(payload.path("reason").path("message").asText(""));
                }
                String lastAssistantMessage = payload == null ? null
                        : blankToNull(payload.path("lastAssistantMessage").asText(""));
                String trigger = payload == null ? null
                        : blankToNull(payload.path("trigger").asText(""));
                flow.recordTurn(new WorkerFlow.TurnCommand(
                        new WorkerFlow.SessionSession(sessionId, eventSession.scope(),
                                taskId, eventSession.nodeId()),
                        eventId, eventType, turn, reasonKind, reasonCause, errorCode,
                        errorMessage, lastAssistantMessage, trigger, eventSession.nodeId(),
                        assignmentId, messageId, source, at));
            } else {
                events.append(new SessionEvent(0, eventId, who.tenant().tenantId(),
                        who.principal().principalId(), taskId,
                        sessionId, eventType,
                        jsonText(payload), at, assignmentId, source, messageId));
            }
        } catch (IllegalArgumentException invalid) {
            error(exchange, 400, "E_EVENT_INVALID");
            return;
        }
        deriveWorkerOutcome(eventType, sessionId, payload);
        notifyTurnCompletion(who, sessionId, eventId, eventType, payload);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        json(exchange, 200, response);
    }

    /**
     * 正常完成的 TURN_ENDED 生成手机通知；任何失败只记日志，不影响事件已接受。
     * 被 deliverTurnReport 唤醒的主会话轮次（trigger=CHILD_REPORT）不重复通知。
     */
    private void notifyTurnCompletion(PrincipalContext who, String sessionId,
                                      String eventId, SessionEventType eventType,
                                      JsonNode payload) {
        if (notifications == null || eventType != SessionEventType.TURN_ENDED
                || payload == null || !payload.isObject()) {
            return;
        }
        try {
            Boolean submittedWaitingInput = turnWaitingInput.remove(sessionId);
            if ("CHILD_REPORT".equals(payload.path("trigger").asText(""))) {
                return;
            }
            JsonNode reasonNode = payload.path("reason");
            String reason = reasonNode.path("kind").asText("completed").trim();
            if (!reason.isEmpty() && !"completed".equals(reason)) {
                return;
            }
            Session session = sessions.find(sessionId).orElse(null);
            if (session == null) {
                return;
            }
            Task task = null;
            if (session.role() != SessionRole.MAIN) {
                if (session.taskId() == null) {
                    return;
                }
                task = tasks.find(session.taskId()).orElse(null);
                if (task == null || task.archived()) {
                    return;
                }
            }
            // 等待输入（ResultPack 待决问题）或等待处理（未关闭 Attention）不算完成。
            if (attention != null && !attention.list(who.principal(),
                    new AttentionQuery(AttentionState.OPEN, null, null, null,
                            sessionId, 1)).isEmpty()) {
                return;
            }
            boolean waitingInput = session.role() == SessionRole.WORKER
                    ? Boolean.TRUE.equals(submittedWaitingInput)
                    : results.findBySession(sessionId)
                            .map(pack -> hasItems(pack.openQuestions()))
                            .orElse(false);
            if (waitingInput) {
                return;
            }
            String summary = optionalText(payload, "lastAssistantMessage");
            notifications.recordCompletion(who.principal(), session, task,
                    summary, eventId);
        } catch (RuntimeException failure) {
            log.warn("moss web notify turn completion failed: session={}", sessionId, failure);
        }
    }

    private static SessionEventType sessionEventType(String type) {
        return SessionEventType.valueOf(type.trim().toUpperCase(Locale.ROOT)
                .replace('/', '_').replace('-', '_'));
    }

    /**
     * Worker 的 turn/end 是结果收口点：正常完成且有最终文本时写 ResultPack。
     *
     * <p>待处理不产生“会话完成”：完成只留蓝 / 绿点与 ResultPack。只有
     * {@code moss.core.events/TURN_ERROR} 策略被当前 Principal 打开时，异常轮次
     * 才投递一条 TURN_ERROR；默认关闭。只处理已归属项目的 Worker。
     * 事件本身已经落库，派生失败不能让 Host 以为事件没送到。
     */
    private void deriveWorkerOutcome(SessionEventType eventType, String sessionId,
                                     JsonNode payload) {
        if (eventType != SessionEventType.TURN_ENDED
                || payload == null || !payload.isObject()) {
            return;
        }
        try {
            Session session = sessions.find(sessionId).orElse(null);
            if (session == null || session.role() != SessionRole.WORKER
                    || session.taskId() == null) {
                return;
            }
            Task task = tasks.find(session.taskId()).orElse(null);
            if (task == null) {
                return;
            }
            String summary = optionalText(payload, "lastAssistantMessage");
            JsonNode reasonNode = payload.path("reason");
            String reason = reasonNode.path("kind").asText("completed").trim();
            String errorCode = trimToNull(optionalText(reasonNode.path("error"), "code"));
            // 真实 DSH 0.2.3 把原因放在 reason.error.message；兼容旧的 reason.message。
            String errorMessage = trimToNull(optionalText(reasonNode.path("error"), "message"));
            if (errorMessage == null) {
                errorMessage = trimToNull(optionalText(reasonNode, "message"));
            }
            String turn = payload.path("turn").asText("").trim();
            boolean completed = reason.isEmpty() || "completed".equals(reason);
            if (completed && summary != null) {
                ResultPack pack = results.record(identity().principal(), task, session,
                        truncate(summary, RESULT_SUMMARY_MAX_CHARS),
                        artifactsJson(task), null, null, null);
                recordEvent(sessionId, task.taskId(), SessionEventType.RESULT_READY,
                        JsonNodeFactory.instance.objectNode()
                                .put("resultId", pack.resultId())
                                .put("taskId", task.taskId())
                                .put("turn", turn));
            }
            if (!completed) {
                emitTurnAttention(task, session, summary, reason, errorCode, errorMessage, turn);
            }
        } catch (RuntimeException failure) {
            // 事件已持久化；派生失败记日志，不把已接受的事件变成 500。
            log.warn("moss web derive worker outcome failed: session={}", sessionId, failure);
        }
    }

    private void emitTurnAttention(Task task, Session session, String summary,
                                   String reason, String errorCode,
                                   String errorMessage, String turn) {
        String kind = AttentionKinds.TURN_ERROR;
        if (!attention.isEnabled(identity().principal(),
                AttentionPolicyService.DEFAULT_EVENT_PRODUCER, kind)) {
            log.debug("moss web attention policy off: session={} kind={}",
                    session.sessionId(), kind);
            return;
        }
        String title = "会话异常结束";
        String body;
        if (errorMessage != null) {
            body = truncate(errorMessage, ATTENTION_BODY_MAX_CHARS);
        } else if (errorCode != null) {
            body = "运行时错误：" + truncate(errorCode, ATTENTION_BODY_MAX_CHARS);
        } else if (summary != null) {
            body = truncate(summary, ATTENTION_BODY_MAX_CHARS);
        } else {
            body = "子会话未能完成本轮（" + reason + "）";
        }
        ObjectNode payload = JsonNodeFactory.instance.objectNode();
        payload.put("turn", turn);
        payload.put("reason", reason);
        String actions = "[{\"id\":\"open\",\"label\":\"打开会话\",\"target\":\"session\"}]";
        String dedupe = "turn:" + session.sessionId() + ":" + turn;
        try {
            attention.emitResult(identity().principal(), new AttentionEnvelope(
                    1, AttentionPolicyService.DEFAULT_EVENT_PRODUCER, kind,
                    title, body, task.taskId(), session.sessionId(),
                    actions, true, dedupe, null, payload.toString()));
        } catch (RuntimeException failure) {
            log.warn("moss web attention emit failed: session={} kind={}",
                    session.sessionId(), kind, failure);
        }
    }

    private static String truncate(String value, int max) {
        if (value.length() <= max) {
            return value;
        }
        int end = max;
        // 不要从代理对中间截断。
        if (Character.isHighSurrogate(value.charAt(end - 1)) && end < value.length()) {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * 结果包只收项目 files/ 下的文件，按相对路径列出；不读内容，也不越过 workspace。
     * 没有可扫描文件时返回 null：自动派生不覆盖 Worker 通过 result_submit 声明的产物。
     */
    private String artifactsJson(Task task) {
        if (!Assignment.DEFAULT_NODE.equals(task.nodeId())) {
            // 本地项目的文件在节点上，Portal 工作区里没有对应目录，不能误扫到服务端文件。
            return null;
        }
        Path root = workspaceRoot.get();
        if (root == null) {
            return null;
        }
        Path dir = root.resolve(task.relativePath()).resolve("files").normalize();
        if (!dir.startsWith(root) || !Files.isDirectory(dir)) {
            return null;
        }
        ArrayNode artifacts = JsonNodeFactory.instance.arrayNode();
        try {
            // files/ 可能是符号链接；按真实路径确认仍在 workspace 内。
            Path realRoot = root.toRealPath();
            Path realDir = dir.toRealPath();
            if (!realDir.startsWith(realRoot)) {
                return null;
            }
            try (var paths = Files.list(realDir)) {
                paths.filter(Files::isRegularFile).sorted().limit(RESULT_ARTIFACT_MAX).forEach(path ->
                        artifacts.add(realDir.relativize(path).toString().replace('\\', '/')));
            }
        } catch (IOException failure) {
            log.warn("moss web artifact scan failed: task={}", task.taskId(), failure);
            return null;
        }
        return artifacts.isEmpty() ? null : artifacts.toString();
    }

    /**
     * 工具调用若带上发起会话，管理与全局只读工具只允许 MainSession 使用。
     * UI / Remote 不传 actorSessionId，仍由 Principal 归属约束。
     */
    private boolean requireMainSession(String sessionId, HttpExchange exchange) throws IOException {
        // 空串与缺省同义：UI/Remote 不传 actor；模型工具传非空 id。
        if (sessionId == null || sessionId.isBlank()) {
            return true;
        }
        PrincipalContext who = identity();
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null
                || session.role() != SessionRole.MAIN
                || !session.scope().tenantId().equals(who.tenant().tenantId())
                || !session.scope().principalId().equals(who.principal().principalId())
                || !server.ownsSession(who, sessionId)) {
            error(exchange, 403, "E_NOT_MAIN_SESSION");
            return false;
        }
        return true;
    }

    private void requireWorkbench() {
        if (tasks == null || attention == null
                || results == null || events == null || sessions == null) {
            throw new IllegalStateException("workbench services are not configured");
        }
    }

    private SessionScope currentScope() {
        PrincipalContext who = identity();
        return new SessionScope(who.tenant().tenantId(), who.principal().principalId(),
                who.workspace().workspaceId(), who.agent().agentId());
    }

    /**
     * 列表只带摘要字段；项目提示词可能很长，详情与 prompt-context 再给。
     * 主要收益在 task_list 等直接读列表的模型工具；工作台详情仍按需拉完整详情。
     */
    private ObjectNode taskListView(Task task) {
        ObjectNode node = taskView(task);
        node.remove("instructions");
        String description = task.description();
        node.remove("description");
        node.put("descriptionPreview", preview(description, 200));
        return node;
    }

    private static String preview(String value, int limit) {
        if (value == null) {
            return null;
        }
        // 按 code point 截断，避免把代理对切成半个字符。
        if (value.codePointCount(0, value.length()) <= limit) {
            return value;
        }
        int end = value.offsetByCodePoints(0, limit - 1);
        return value.substring(0, end) + "…";
    }

    private ObjectNode taskView(Task task) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("taskId", task.taskId());
        node.put("title", task.title());
        node.put("description", task.description());
        node.put("instructions", task.instructions());
        node.put("archived", task.archived());
        node.put("nodeId", task.nodeId());
        if (task.projectDir() == null) {
            node.putNull("projectDir");
        } else {
            node.put("projectDir", task.projectDir());
        }
        node.put("relativePath", task.relativePath());
        Path root = workspaceRoot.get();
        if (Task.DEFAULT_NODE.equals(task.nodeId())) {
            node.put("cwd", root == null ? null
                    : root.resolve(task.relativePath()).toString());
        } else {
            node.putNull("cwd");
        }
        node.put("createdAt", task.createdAt().toString());
        node.put("updatedAt", task.updatedAt().toString());
        node.put("archivedAt", task.archivedAt() == null ? null : task.archivedAt().toString());
        setNodeInfo(node, task.nodeId());
        return node;
    }

    private void setNodeInfo(ObjectNode target, String nodeId) {
        if (nodeRegistry == null || nodeId == null) {
            return;
        }
        PrincipalContext who = identity();
        try {
            if (NodeRegistryService.SERVER_NODE_ID.equals(nodeId)) {
                ObjectNode n = target.putObject("node");
                n.put("nodeId", nodeId);
                n.put("name", NodeRegistryService.SERVER_NODE_NAME);
                n.put("status", "online");
                n.put("builtin", true);
                return;
            }
            var node = nodeRegistry.requireOwnedNode(who.tenant().tenantId(),
                    who.principal().principalId(), nodeId);
            var view = nodeRegistry.view(node);
            ObjectNode n = target.putObject("node");
            n.put("nodeId", view.nodeId());
            n.put("name", view.name());
            n.put("status", view.status().wire());
            if (view.reason() == null) {
                n.putNull("reason");
            } else {
                n.put("reason", view.reason());
            }
            n.put("lastSeenAt", view.lastSeenAt() == null ? null : view.lastSeenAt().toString());
            n.put("version", view.version());
            n.put("agentVersion", view.agentVersion());
            n.put("dshVersion", view.dshVersion());
            n.put("mossHome", view.mossHome());
        } catch (RuntimeException unavailable) {
            ObjectNode n = target.putObject("node");
            n.put("nodeId", nodeId);
            n.put("name", nodeId);
            n.put("status", "unknown");
            n.put("reason", "暂时无法确认节点状态，请稍后重试。");
        }
    }

    private void sessionRead(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        Session target = sessions.find(sessionId).orElse(null);
        if (target == null || !target.scope().equals(currentScope())
                || Assignment.DEFAULT_NODE.equals(target.nodeId())) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        events.append(new SessionEvent(0, "evt_read_" + UUID.randomUUID(),
                target.scope().tenantId(), target.scope().principalId(), target.taskId(),
                target.sessionId(), SessionEventType.SESSION_READ, "{}", Instant.now(),
                null, SessionEventSource.HUMAN, null));
        json(exchange, 200, JsonNodeFactory.instance.objectNode().put("ok", true));
    }

    private void sessionTitle(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        if (nodeAssignments == null) {
            error(exchange, 503, "E_UNAVAILABLE");
            return;
        }
        Session target = sessions.find(sessionId).orElse(null);
        if (target == null || !target.scope().equals(currentScope())
                || Assignment.DEFAULT_NODE.equals(target.nodeId())) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        JsonNode request = body(exchange);
        Session updated = nodeAssignments.renameLocalSession(target,
                optionalText(request, "title"));
        json(exchange, 200, sessionView(updated));
    }

    /** 节点上报的本地人类轮次结束后，复用服务端会话的结果/通知派生。 */
    public void acceptLocalTurnEnded(Session session, String eventId, String turn,
                                     String reasonKind, String errorCode, String errorMessage,
                                     String lastAssistantMessage) {
        if (session == null || session.taskId() == null || events == null) {
            return;
        }
        ObjectNode payload = mapper.createObjectNode();
        payload.put("turn", turn);
        ObjectNode reason = payload.putObject("reason");
        reason.put("kind", reasonKind == null || reasonKind.isBlank() ? "completed" : reasonKind);
        if (errorCode != null || errorMessage != null) {
            ObjectNode errorNode = reason.putObject("error");
            if (errorCode != null) {
                errorNode.put("code", errorCode);
            }
            if (errorMessage != null) {
                errorNode.put("message", errorMessage);
            }
        }
        if (lastAssistantMessage != null) {
            payload.put("lastAssistantMessage", lastAssistantMessage);
        }
        try {
            deriveWorkerOutcome(SessionEventType.TURN_ENDED, session.sessionId(), payload);
        } catch (RuntimeException failure) {
            log.warn("moss web local turn outcome failed: session={}", session.sessionId(), failure);
        }
        try {
            notifyTurnCompletion(identity(), session.sessionId(), eventId,
                    SessionEventType.TURN_ENDED, payload);
        } catch (RuntimeException failure) {
            log.warn("moss web local turn notify failed: session={}", session.sessionId(), failure);
        }
    }

    private ObjectNode sessionView(Session session) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("sessionId", session.sessionId());
        node.put("role", session.role().name());
        node.put("taskId", session.taskId());
        node.put("parentSessionId", session.parentSessionId());
        node.put("status", session.status().name());
        node.put("nodeId", session.nodeId());
        node.put("archived", session.archivedAt() != null);
        if (session.title() == null) {
            node.putNull("title");
        } else {
            node.put("title", session.title());
        }
        node.put("resumable", session.resumable());
        node.put("dormant", session.status() == SessionStatus.DORMANT);
        node.put("running", sessionRunning(session.sessionId()));
        node.put("pendingInteraction", localPending(session.sessionId()));
        node.put("completionUnread", localCompletionUnread(session));
        node.put("lastActiveAt", session.lastActiveAt().toString());
        ObjectNode lastTurn = lastTurnView(session.sessionId());
        if (lastTurn == null) {
            node.set("lastTurn", JsonNodeFactory.instance.nullNode());
        } else {
            node.set("lastTurn", lastTurn);
        }
        node.set("latestAssignment", latestAssignmentView(session.sessionId()));
        return node;
    }

    private boolean localPending(String sessionId) {
        return nodeAssignments != null && nodeAssignments.localSessionPending(sessionId);
    }

    /** 仅本地会话由 Portal 计算完成未读；服务端会话继续由 DSH sessionStatus 决定。 */
    private boolean localCompletionUnread(Session session) {
        if (nodeAssignments == null || events == null
                || Assignment.DEFAULT_NODE.equals(session.nodeId())) {
            return false;
        }
        Optional<SessionEvent> ended = events.latestOfType(
                session.sessionId(), SessionEventType.TURN_ENDED);
        if (ended.isEmpty()) {
            return false;
        }
        ObjectNode lastTurn = lastTurnView(ended.get());
        if (lastTurn == null || !"COMPLETED".equals(lastTurn.path("status").asText(""))) {
            return false;
        }
        Optional<SessionEvent> read = events.latestOfType(
                session.sessionId(), SessionEventType.SESSION_READ);
        return read.isEmpty() || read.get().seq() < ended.get().seq();
    }

    /** 由最近一次 TURN_ENDED 派生最近一轮终态；没有事件时返回 null。 */
    private ObjectNode lastTurnView(String sessionId) {
        if (events == null) {
            return null;
        }
        return lastTurnView(events.latestOfType(sessionId, SessionEventType.TURN_ENDED)
                .orElse(null));
    }

    private ObjectNode lastTurnView(SessionEvent event) {
        if (event == null) {
            return null;
        }
        JsonNode payload = jsonValue(event.payload());
        if (payload == null || !payload.isObject()) {
            return null;
        }
        JsonNode reasonNode = payload.path("reason");
        String kind = reasonNode.path("kind").asText("").trim();
        boolean completed = kind.isEmpty() || "completed".equals(kind);
        String status;
        String reason;
        if (completed) {
            status = "COMPLETED";
            reason = "completed";
        } else if ("aborted".equals(kind)) {
            String cause = reasonNode.path("reason").path("kind").asText("").trim();
            if ("user".equals(cause)) {
                status = "STOPPED";
                reason = "aborted/user";
            } else {
                status = "CANCELLED";
                reason = cause.isEmpty() ? "aborted" : "aborted/" + cause;
            }
        } else if ("forked".equals(kind)) {
            status = "CANCELLED";
            reason = "forked";
        } else {
            status = "FAILED";
            reason = kind;
        }
        String errorCode = trimToNull(reasonNode.path("error").path("code").asText(""));
        String errorMessage = trimToNull(reasonNode.path("error").path("message").asText(""));
        if (errorMessage == null) {
            errorMessage = trimToNull(reasonNode.path("message").asText(""));
        }
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("status", status);
        node.put("reason", reason);
        if (errorCode == null) {
            node.putNull("errorCode");
        } else {
            node.put("errorCode", errorCode);
        }
        if (errorMessage == null) {
            node.putNull("errorMessage");
        } else {
            node.put("errorMessage", errorMessage);
        }
        JsonNode turnNode = payload.path("turn");
        if (turnNode.isNumber()) {
            node.put("turn", turnNode.asInt());
        } else {
            node.putNull("turn");
        }
        return node;
    }

    private void recordEvent(String sessionId, String taskId, SessionEventType type,
                             ObjectNode payload) {
        recordEvent("evt_" + UUID.randomUUID(), sessionId, taskId, type, payload);
    }

    private void recordEvent(String eventId, String sessionId, String taskId,
                             SessionEventType type, ObjectNode payload) {
        if (events == null) {
            return;
        }
        try {
            PrincipalContext who = identity();
            events.append(new SessionEvent(0, eventId,
                    who.tenant().tenantId(), who.principal().principalId(),
                    taskId, sessionId, type, payload == null ? "{}" : payload.toString(),
                    Instant.now()));
        } catch (RuntimeException failure) {
            // 事件是审计面，失败不能把已经成功的产品操作变成 500。
            log.warn("moss web event append failed: type={} session={}", type, sessionId, failure);
        }
    }

    private void requireAssignments() {
        if (assignments == null) {
            throw new IllegalStateException("assignment service is not configured");
        }
    }

    private static int assignmentStatus(String code) {
        return switch (code) {
            case AssignmentException.NOT_FOUND, AssignmentException.SESSION_NOT_FOUND,
                    AssignmentException.DELIVERY_NOT_FOUND -> 404;
            case AssignmentException.ACCESS_DENIED -> 403;
            case AssignmentException.CONFLICT, AssignmentException.REPORT_SESSION_MISMATCH -> 409;
            default -> 400;
        };
    }

    private void assignmentCollection(HttpExchange exchange) throws IOException {
        requireAssignments();
        PrincipalContext who = identity();
        String tenantId = who.tenant().tenantId();
        String principalId = who.principal().principalId();
        if ("GET".equals(exchange.getRequestMethod())) {
            String requestId = queryParam(exchange, "requestId");
            String dispatcher = queryParam(exchange, "dispatcherSessionId");
            String target = queryParam(exchange, "targetSessionId");
            String taskId = queryParam(exchange, "taskId");
            int limit = parseLimit(queryParam(exchange, "limit"));
            List<Assignment> list;
            if (requestId != null && !requestId.isBlank()) {
                list = assignments.findByRequestId(tenantId, principalId, requestId)
                        .map(List::of).orElse(List.of());
            } else if (dispatcher != null && !dispatcher.isBlank()) {
                list = assignments.listByDispatcher(tenantId, principalId, dispatcher, limit);
            } else if (target != null && !target.isBlank()) {
                list = assignments.listByTarget(tenantId, principalId, target, limit);
            } else if (taskId != null && !taskId.isBlank()) {
                list = assignments.listByTask(tenantId, principalId, taskId, limit);
            } else {
                error(exchange, 400, "E_ASSIGNMENT_FILTER_REQUIRED");
                return;
            }
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            ArrayNode nodes = response.putArray("assignments");
            Instant now = Instant.now();
            for (Assignment assignment : list) {
                nodes.add(assignmentView(assignment, now));
            }
            json(exchange, 200, response);
            return;
        }
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String actor = optionalText(request, "dispatcherSessionId");
        if (actor == null) {
            actor = optionalText(request, "actorSessionId");
        }
        String target = text(request, "targetSessionId");
        String requestId = text(request, "requestId");
        String modeText = text(request, "mode");
        if (actor == null || target == null || target.isBlank()
                || requestId == null || requestId.isBlank()
                || modeText == null || modeText.isBlank()) {
            error(exchange, 400, "E_ASSIGNMENT_INCOMPLETE");
            return;
        }
        AssignmentMode mode;
        try {
            mode = AssignmentMode.fromDb(modeText.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            error(exchange, 400, "E_ASSIGNMENT_MODE");
            return;
        }
        AssignmentService.CreateResult result;
        WorkerFlow flow = workerFlow();
        if (flow == null) {
            result = assignments.create(
                    tenantId, principalId, who.workspace().workspaceId(), actor, target,
                    requestId, mode, optionalText(request, "title"),
                    optionalText(request, "briefMessageId"), optionalText(request, "nodeId"));
        } else {
            Integer targetIndex = request.has("index") && request.path("index").isNumber()
                    ? request.path("index").asInt() : null;
            result = flow.createAssignment(new WorkerFlow.AssignmentCommand(
                    tenantId, principalId, who.workspace().workspaceId(), actor, target,
                    requestId, mode, optionalText(request, "title"),
                    optionalText(request, "briefMessageId"), optionalText(request, "nodeId"),
                    optionalText(request, "basis"), optionalText(request, "reason"),
                    request.path("queued").asBoolean(false),
                    optionalText(request, "messagePreview"),
                    optionalText(request, "planId"), optionalText(request, "batchId"),
                    targetIndex));
        }
        log.info("moss assignment create id={} dispatcher={} target={} created={}",
                result.assignment().assignmentId(), actor, target, result.created());
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.set("assignment", assignmentView(result.assignment(), Instant.now()));
        response.put("created", result.created());
        json(exchange, 200, response);
    }

    private void assignmentReconcile(HttpExchange exchange) throws IOException {
        requireAssignments();
        requireMethod(exchange, "POST");
        int count = assignments.reconcile();
        log.info("moss assignment reconcile reconciled={}", count);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("reconciled", count);
        json(exchange, 200, response);
    }

    private void assignmentPath(HttpExchange exchange, String rest) throws IOException {
        requireAssignments();
        if (rest == null || rest.isBlank()) {
            error(exchange, 404, "E_ASSIGNMENT_NOT_FOUND");
            return;
        }
        String[] parts = rest.split("/");
        if (parts.length == 1) {
            if (!"GET".equals(exchange.getRequestMethod())) {
                error(exchange, 405, "E_METHOD");
                return;
            }
            assignmentItem(exchange, parts[0]);
            return;
        }
        if (parts.length != 2 || parts[0].isBlank()) {
            error(exchange, 404, "E_ASSIGNMENT_NOT_FOUND");
            return;
        }
        requireMethod(exchange, "POST");
        String assignmentId = parts[0];
        switch (parts[1]) {
            case "delivery" -> assignmentDelivery(exchange, assignmentId);
            case "reports" -> assignmentReport(exchange, assignmentId);
            case "cancel" -> assignmentCancel(exchange, assignmentId);
            default -> error(exchange, 404, "E_NOT_FOUND");
        }
    }

    private void assignmentItem(HttpExchange exchange, String assignmentId) throws IOException {
        PrincipalContext who = identity();
        Assignment assignment = assignments.find(who.tenant().tenantId(),
                who.principal().principalId(), assignmentId)
                .orElse(null);
        if (assignment == null) {
            error(exchange, 404, "E_ASSIGNMENT_NOT_FOUND");
            return;
        }
        Instant now = Instant.now();
        ObjectNode response = assignmentView(assignment, now);
        ArrayNode deliveryNodes = JsonNodeFactory.instance.arrayNode();
        for (AssignmentDelivery delivery : assignments.deliveries(assignmentId)) {
            deliveryNodes.add(deliveryView(delivery));
        }
        response.set("deliveries", deliveryNodes);
        ArrayNode reportNodes = JsonNodeFactory.instance.arrayNode();
        for (AssignmentReport report : assignments.reports(assignmentId)) {
            reportNodes.add(reportView(report));
        }
        response.set("reports", reportNodes);
        AssignmentReport latest = assignments.latestReport(assignmentId).orElse(null);
        if (latest == null) {
            response.putNull("latestReport");
        } else {
            response.set("latestReport", reportView(latest));
        }
        json(exchange, 200, response);
    }

    private void assignmentDelivery(HttpExchange exchange, String assignmentId)
            throws IOException {
        JsonNode request = body(exchange);
        String action = text(request, "action");
        if (action == null || action.isBlank()) {
            error(exchange, 400, "E_DELIVERY_ACTION_REQUIRED");
            return;
        }
        PrincipalContext who = identity();
        String tenantId = who.tenant().tenantId();
        String principalId = who.principal().principalId();
        AssignmentDelivery delivery = switch (action) {
            case "dispatched" -> assignments.markDispatched(tenantId, principalId,
                    assignmentId, optionalText(request, "nodeId"),
                    instantField(request, "leaseExpiresAt"));
            case "acked" -> assignments.markAcked(tenantId, principalId, assignmentId);
            case "failed" -> {
                String failureCode = optionalText(request, "failureCode") == null
                        ? "delivery-failed" : optionalText(request, "failureCode");
                if (failureCode.codePointCount(0, failureCode.length()) > 100) {
                    throw new AssignmentException(AssignmentException.INVALID,
                            "failureCode 超过 100 字符");
                }
                // markFailed 同时写 cancel reason=failureCode；客户端后续 /cancel 幂等。
                yield assignments.markFailed(tenantId, principalId, assignmentId, failureCode);
            }
            default -> throw new AssignmentException(AssignmentException.INVALID,
                    "未知 delivery action: " + action);
        };
        json(exchange, 200, deliveryView(delivery));
    }

    private void assignmentReport(HttpExchange exchange, String assignmentId)
            throws IOException {
        JsonNode request = body(exchange);
        String messageId = text(request, "messageId");
        String kindText = text(request, "kind");
        String summary = text(request, "summary");
        String sourceSessionId = text(request, "sourceSessionId");
        if (messageId == null || messageId.isBlank()
                || kindText == null || kindText.isBlank()
                || summary == null || summary.isBlank()
                || sourceSessionId == null || sourceSessionId.isBlank()) {
            error(exchange, 400, "E_REPORT_INCOMPLETE");
            return;
        }
        AssignmentReportKind kind;
        try {
            kind = AssignmentReportKind.fromDb(kindText.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            error(exchange, 400, "E_REPORT_KIND");
            return;
        }
        String artifacts = null;
        JsonNode artifactNode = request.get("artifactRefs");
        if (artifactNode == null || artifactNode.isNull()) {
            artifactNode = request.get("artifacts");
        }
        if (artifactNode != null && !artifactNode.isNull()) {
            if (artifactNode.isArray()) {
                artifacts = artifactNode.toString();
            } else if (artifactNode.isTextual()) {
                artifacts = artifactNode.asText();
            } else {
                error(exchange, 400, "E_REPORT_ARTIFACTS");
                return;
            }
        }
        if (artifacts != null) {
            try {
                JsonNode parsed = mapper.readTree(artifacts);
                if (parsed == null || !parsed.isArray()) {
                    error(exchange, 400, "E_REPORT_ARTIFACTS");
                    return;
                }
                artifacts = parsed.toString();
            } catch (java.io.IOException | RuntimeException invalid) {
                error(exchange, 400, "E_REPORT_ARTIFACTS");
                return;
            }
        }
        PrincipalContext who = identity();
        String sourceTurnId = optionalText(request, "sourceTurnId");
        AssignmentReport report;
        WorkerFlow flow = workerFlow();
        if (flow == null) {
            report = assignments.appendReport(
                    who.tenant().tenantId(), who.principal().principalId(), assignmentId,
                    messageId, kind, summary, artifacts, sourceSessionId, sourceTurnId);
        } else {
            Boolean delivered = request.path("delivered").isBoolean()
                    ? request.path("delivered").asBoolean() : null;
            report = flow.recordReport(new WorkerFlow.ReportCommand(
                    who.tenant().tenantId(), who.principal().principalId(), assignmentId,
                    messageId, kind, summary, artifacts, sourceSessionId, sourceTurnId,
                    optionalText(request, "status"), optionalText(request, "reason"),
                    optionalText(request, "triggerTool"),
                    optionalText(request, "dispatchRequestId"),
                    optionalText(request, "reportRequestId"), delivered));
        }
        log.info("moss assignment report id={} kind={} source={} turn={}",
                report.reportId(), report.kind().dbValue(), sourceSessionId,
                report.sourceTurnId());
        json(exchange, 200, reportView(report));
    }

    private void assignmentCancel(HttpExchange exchange, String assignmentId) throws IOException {
        JsonNode request = body(exchange);
        String reason = text(request, "reason");
        if (reason == null || reason.isBlank()) {
            error(exchange, 400, "E_CANCEL_REASON_REQUIRED");
            return;
        }
        PrincipalContext who = identity();
        Assignment assignment = assignments.cancel(who.tenant().tenantId(),
                who.principal().principalId(), assignmentId, reason);
        log.info("moss assignment cancel id={} reason={} cancelled={}",
                assignment.assignmentId(), reason, assignment.cancelled());
        json(exchange, 200, assignmentView(assignment, Instant.now()));
    }

    private JsonNode latestAssignmentView(String sessionId) {
        if (assignments == null || sessionId == null || sessionId.isBlank()) {
            return JsonNodeFactory.instance.nullNode();
        }
        PrincipalContext who = identity();
        List<Assignment> list = assignments.listByTarget(who.tenant().tenantId(),
                who.principal().principalId(), sessionId, 1);
        if (list.isEmpty()) {
            return JsonNodeFactory.instance.nullNode();
        }
        Assignment latest = list.get(0);
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("assignmentId", latest.assignmentId());
        node.put("title", latest.title());
        node.put("nodeId", latest.nodeId());
        node.put("stage", assignments.stage(latest, Instant.now()).name());
        AssignmentReport report = assignments.latestReport(latest.assignmentId()).orElse(null);
        if (report == null) {
            node.putNull("latestReport");
        } else {
            ObjectNode summary = JsonNodeFactory.instance.objectNode();
            summary.put("reportId", report.reportId());
            summary.put("kind", report.kind().dbValue());
            summary.put("summary", report.summary());
            summary.put("reportedAt", report.reportedAt().toString());
            node.set("latestReport", summary);
        }
        return node;
    }

    private ObjectNode assignmentView(Assignment assignment, Instant now) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("assignmentId", assignment.assignmentId());
        node.put("requestId", assignment.requestId());
        node.put("dispatcherSessionId", assignment.dispatcherSessionId());
        node.put("targetSessionId", assignment.targetSessionId());
        node.put("workspaceId", assignment.workspaceId());
        node.put("nodeId", assignment.nodeId());
        node.put("mode", assignment.mode().dbValue());
        node.put("title", assignment.title());
        node.put("briefMessageId", assignment.briefMessageId());
        node.put("createdAt", assignment.createdAt().toString());
        node.put("cancelRequestedAt", assignment.cancelRequestedAt() == null
                ? null : assignment.cancelRequestedAt().toString());
        node.put("cancelledAt", assignment.cancelledAt() == null
                ? null : assignment.cancelledAt().toString());
        node.put("cancelReason", assignment.cancelReason());
        node.put("stage", assignments.stage(assignment, now).name());
        AssignmentReport latest = assignments.latestReport(assignment.assignmentId()).orElse(null);
        if (latest == null) {
            node.putNull("latestReport");
        } else {
            node.set("latestReport", reportView(latest));
        }
        return node;
    }

    private static ObjectNode deliveryView(AssignmentDelivery delivery) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("deliveryId", delivery.deliveryId());
        node.put("assignmentId", delivery.assignmentId());
        node.put("nodeId", delivery.nodeId());
        node.put("attemptNo", delivery.attemptNo());
        node.put("leaseId", delivery.leaseId());
        node.put("dispatchedAt", delivery.dispatchedAt() == null
                ? null : delivery.dispatchedAt().toString());
        node.put("ackedAt", delivery.ackedAt() == null
                ? null : delivery.ackedAt().toString());
        node.put("leaseExpiresAt", delivery.leaseExpiresAt() == null
                ? null : delivery.leaseExpiresAt().toString());
        node.put("failedAt", delivery.failedAt() == null
                ? null : delivery.failedAt().toString());
        node.put("failureCode", delivery.failureCode());
        node.put("reconciledAt", delivery.reconciledAt() == null
                ? null : delivery.reconciledAt().toString());
        return node;
    }

    private ObjectNode reportView(AssignmentReport report) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("reportId", report.reportId());
        node.put("assignmentId", report.assignmentId());
        node.put("kind", report.kind().dbValue());
        node.put("summary", report.summary());
        node.set("artifactRefs", jsonValue(report.artifactRefs()));
        node.put("reportedAt", report.reportedAt().toString());
        node.put("sourceSessionId", report.sourceSessionId());
        node.put("sourceTurnId", report.sourceTurnId());
        node.put("messageId", report.messageId());
        return node;
    }

    private static int parseLimit(String value) {
        if (value == null || value.isBlank()) {
            return 50;
        }
        try {
            return Math.max(1, Math.min(200, Integer.parseInt(value)));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("limit");
        }
    }

    private static Instant instantField(JsonNode request, String field) {
        String value = optionalText(request, field);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (java.time.DateTimeException invalid) {
            throw new IllegalArgumentException(field);
        }
    }

    private ObjectNode attentionView(AttentionItem item) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("schemaVersion", 1);
        node.put("attentionId", item.attentionId());
        node.put("producer", item.producer());
        node.put("kind", item.kind());
        node.put("state", item.state().name());
        node.put("assignmentId", item.assignmentId());
        node.put("title", item.title());
        node.put("body", item.body());
        ObjectNode refs = JsonNodeFactory.instance.objectNode();
        refs.put("taskId", item.taskId());
        refs.put("sessionId", item.sessionId());
        node.set("refs", refs);
        node.set("actions", jsonValue(item.actions()));
        node.put("dismissible", item.dismissible());
        node.put("dedupeKey", item.dedupeKey());
        node.put("expiresAt", item.expiresAt() == null
                ? null : item.expiresAt().toString());
        node.set("payload", jsonValue(item.payload()));
        node.put("createdAt", item.createdAt().toString());
        node.put("updatedAt", item.updatedAt().toString());
        node.put("resolvedAt", item.resolvedAt() == null ? null : item.resolvedAt().toString());
        node.put("resolvedBy", item.resolvedBy());
        return node;
    }

    private ObjectNode resultView(ResultPack pack) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("resultId", pack.resultId());
        node.put("taskId", pack.taskId());
        node.put("sessionId", pack.sessionId());
        node.put("summary", pack.summary());
        node.set("artifacts", jsonValue(pack.artifacts()));
        node.set("evidence", jsonValue(pack.evidence()));
        node.set("openQuestions", jsonValue(pack.openQuestions()));
        node.set("nextSteps", jsonValue(pack.nextSteps()));
        node.put("createdAt", pack.createdAt().toString());
        return node;
    }

    private JsonNode jsonValue(String text) {
        if (text == null) {
            return JsonNodeFactory.instance.nullNode();
        }
        try {
            return mapper.readTree(text);
        } catch (RuntimeException invalid) {
            return JsonNodeFactory.instance.textNode(text);
        }
    }

    private static String jsonText(JsonNode node) {
        if (node == null || node.isNull()) {
            return "null";
        }
        return node.isTextual()
                ? JsonNodeFactory.instance.textNode(node.asText()).toString()
                : node.toString();
    }

    private static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getQuery();
        if (query == null) {
            return null;
        }
        for (String part : query.split("&")) {
            int equals = part.indexOf('=');
            String key = equals < 0 ? part : part.substring(0, equals);
            if (key.equals(name)) {
                return equals < 0 ? "" : URLDecoder.decode(
                        part.substring(equals + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private void sessionCreated(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        // 纵深防御：插件已经过滤 subagent，但 Control 不能依赖单个调用方。
        if ("subagent".equals(text(request, "origin"))) {
            ObjectNode ignored = JsonNodeFactory.instance.objectNode();
            ignored.put("accepted", false);
            ignored.put("reason", "subagent");
            json(exchange, 200, ignored);
            return;
        }
        io.github.grandtheory.moss.domain.Session adopted =
                server.adoptSession(identity(), sessionId);
        log.info("moss web session adopted id={} principal={} workspace={}",
                adopted.sessionId(), adopted.scope().principalId(), adopted.scope().workspaceId());
        // 只有主会话由 session/created 采纳。项目会话先经项目行 `+` / session_spawn / 分支
        // 显式 link 落库，各自已有 WORKER_CREATED / SESSION_ADOPTED(BRANCH)；插件迟到补报
        // 不能把它再记成 ROOT。
        if (adopted.taskId() == null) {
            ObjectNode adoptedPayload = JsonNodeFactory.instance.objectNode();
            adoptedPayload.put("sessionId", adopted.sessionId());
            adoptedPayload.put("role", adopted.role().name());
            adoptedPayload.put("taskId", adopted.taskId());
            adoptedPayload.put("source", "ROOT");
            adoptedPayload.put("parentSessionId", text(request, "parentSessionId"));
            recordEvent("evt_session_adopted_" + adopted.sessionId(), adopted.sessionId(),
                    adopted.taskId(), SessionEventType.SESSION_ADOPTED, adoptedPayload);
        }
        // 链接失败后客户端可能已经请求过 discard；采纳迟到时把未归属的会话直接收掉。
        // 重读当前行：采纳与 link 可能并发，已经挂到 Task 的 Worker 不能误结束。
        Instant discardedAt = discardedSessions.get(adopted.sessionId());
        if (discardedAt != null) {
            Session current = sessions.find(adopted.sessionId()).orElse(adopted);
            if (current.taskId() == null) {
                sessions.end(adopted.sessionId());
                ObjectNode ended = JsonNodeFactory.instance.objectNode();
                ended.put("actor", "HUMAN");
                ended.put("reason", "create-failed");
                recordEvent(adopted.sessionId(), null,
                        SessionEventType.SESSION_ENDED, ended);
            }
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        response.put("sessionId", adopted.sessionId());
        response.put("role", adopted.role().name());
        response.put("taskId", adopted.taskId());
        response.put("workspaceId", adopted.scope().workspaceId());
        response.put("agentId", adopted.scope().agentId());
        json(exchange, 200, response);
    }

    /** 工作台左栏的固定首行：当前 Principal 的 MainSession，尚未采纳时返回 null。 */
    private void mainSession(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "GET");
        PrincipalContext who = identity();
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        Session main = sessions.findMain(who.tenant().tenantId(),
                who.principal().principalId()).orElse(null);
        response.put("sessionId", main == null ? null : main.sessionId());
        if (main != null) {
            response.set("session", sessionView(main));
        }
        json(exchange, 200, response);
    }

    /** 工作台分支门禁：只读源会话在 Session 表里的项目归属。 */
    private void sessionProject(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "GET");
        if (sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        SessionProject project = server.sourceProject(identity(), sessionId);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("sessionId", project.sessionId());
        response.put("taskId", project.taskId());
        response.put("taskTitle", project.taskTitle());
        response.put("archived", project.archived());
        json(exchange, 200, response);
    }

    /**
     * Host 侧工具可见性读取会话角色：MAIN / WORKER 是 Session ledger 的事实。
     * Host 插件的第一帧用 origin/cwd 做可见性预分类（ADR 0023），这个端点只给
     * 未分类会话兜底。会话尚未采纳/链接时返回 404，由调用方重试。
     */
    private void sessionRole(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        if (!"GET".equals(exchange.getRequestMethod())) {
            error(exchange, 405, "E_METHOD");
            return;
        }
        if (sessionId.isBlank() || sessionId.contains("/")) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null || !session.scope().equals(currentScope())) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("sessionId", session.sessionId());
        response.put("role", session.role().name());
        if (session.taskId() == null) {
            response.putNull("taskId");
        } else {
            response.put("taskId", session.taskId());
        }
        json(exchange, 200, response);
    }

    /**
     * 列出某个会话在 Moss ledger 里的直接子级（parent_session_id = 该会话）。
     *
     * <p>只读、只覆盖直接下一级；v20 的子代理不写 ledger，由 Host 侧合并
     * DSH catalog。遍历该 Principal 的全部项目再按父会话过滤，不新增端口。
     */
    private void sessionChildren(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "GET");
        if (sessionId.isBlank() || sessionId.contains("/")) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        Session caller = sessions.find(sessionId).orElse(null);
        if (caller == null || !caller.scope().equals(currentScope())) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        PrincipalContext who = identity();
        ArrayNode children = mapper.createArrayNode();
        for (Task task : tasks.list(who.tenant().tenantId(), who.principal().principalId(),
                ArchivedFilter.ALL)) {
            for (Session child : sessions.listByTask(who.tenant().tenantId(),
                    who.principal().principalId(), task.taskId())) {
                if (!sessionId.equals(child.parentSessionId())) {
                    continue;
                }
                ObjectNode node = sessionView(child);
                node.put("taskTitle", task.title());
                node.put("archived", task.archived());
                children.add(node);
            }
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.set("children", children);
        json(exchange, 200, response);
    }

    private void dispatchContext(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "GET");
        String actorSessionId = queryParam(exchange, "actorSessionId");
        if (!requireMainSession(actorSessionId, exchange)) {
            return;
        }
        Session target = requireDispatchTarget(exchange, sessionId,
                queryParam(exchange, "taskId"), actorSessionId);
        if (target == null) {
            return;
        }
        Task task = tasks.find(target.taskId()).orElse(null);
        if (task == null) {
            error(exchange, 404, "E_TASK_NOT_FOUND");
            return;
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("taskId", task.taskId());
        response.put("taskTitle", task.title());
        response.put("sessionId", target.sessionId());
        response.put("label", target.displayLabel());
        response.put("status", target.status().name());
        response.put("lifecycle", target.status().name());
        response.put("resumable", target.resumable());
        response.put("dormant", target.status() == SessionStatus.DORMANT);
        response.put("running", sessionRunning(sessionId));
        response.put("archived", task.archived());
        response.put("nodeId", target.nodeId());
        if (task.projectDir() == null) {
            response.putNull("projectDir");
        } else {
            response.put("projectDir", task.projectDir());
        }
        boolean local = !Task.DEFAULT_NODE.equals(target.nodeId());
        if (!local) {
            response.put("nodeStatus", "online");
            response.putNull("nodeName");
            response.put("canDispatch", true);
            response.putNull("nodeError");
        } else if (nodeRegistry == null) {
            response.put("nodeStatus", "unknown");
            response.putNull("nodeName");
            response.put("canDispatch", false);
            response.put("nodeError", "暂时无法确认节点状态，请稍后重试。");
        } else {
            try {
                PrincipalContext who = identity();
                var ref = nodeRegistry.requireUsable(who.tenant().tenantId(),
                        who.principal().principalId(), target.nodeId());
                response.put("nodeStatus", ref.status().wire());
                response.put("nodeName", ref.name());
                response.put("canDispatch", true);
                response.putNull("nodeError");
            } catch (NodeException failure) {
                PrincipalContext owner = identity();
                response.put("nodeStatus", nodeStatusWire(failure.code()));
                response.put("nodeName", nodeRegistry.nodeName(
                        owner.tenant().tenantId(), owner.principal().principalId(),
                        target.nodeId()));
                response.put("canDispatch", false);
                response.put("nodeError", failure.getMessage());
            }
        }
        json(exchange, 200, response);
    }

    private void reportContext(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "GET");
        String actorSessionId = queryParam(exchange, "actorSessionId");
        if (!requireMainSession(actorSessionId, exchange)) {
            return;
        }
        Session target = requireDispatchTarget(exchange, sessionId, null, actorSessionId);
        if (target == null) {
            return;
        }
        Task task = tasks.find(target.taskId()).orElse(null);
        if (task == null) {
            error(exchange, 404, "E_TASK_NOT_FOUND");
            return;
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("taskId", task.taskId());
        response.put("taskTitle", task.title());
        response.put("sessionId", target.sessionId());
        response.put("label", target.displayLabel());
        response.put("status", target.status().name());
        response.put("resumable", target.resumable());
        response.put("dormant", target.status() == SessionStatus.DORMANT);
        response.put("running", sessionRunning(sessionId));
        response.put("archived", task.archived());
        SessionEvent endEvent = events == null ? null
                : events.latestOfType(sessionId, SessionEventType.TURN_ENDED).orElse(null);
        ObjectNode lastTurn = lastTurnView(endEvent);
        if (lastTurn == null) {
            response.set("lastTurn", JsonNodeFactory.instance.nullNode());
        } else {
            response.set("lastTurn", lastTurn);
        }
        String assistant = endEvent == null ? null
                : payloadText(endEvent.payload(), "lastAssistantMessage");
        if (assistant == null) {
            response.putNull("lastAssistantMessage");
        } else {
            response.put("lastAssistantMessage",
                    truncate(assistant, RESULT_SUMMARY_MAX_CHARS));
        }
        ResultPack pack = results.findBySession(sessionId).orElse(null);
        boolean currentResult = false;
        if (pack != null && endEvent != null && events != null) {
            SessionEvent readyEvent = events.latestOfType(
                    sessionId, SessionEventType.RESULT_READY).orElse(null);
            if (readyEvent != null) {
                JsonNode readyPayload = jsonValue(readyEvent.payload());
                String readyResultId = readyPayload == null ? ""
                        : readyPayload.path("resultId").asText("");
                String readyTurn = readyPayload == null ? ""
                        : readyPayload.path("turn").asText("");
                JsonNode endPayload = jsonValue(endEvent.payload());
                String currentTurn = endPayload == null ? ""
                        : endPayload.path("turn").asText("");
                currentResult = !currentTurn.isEmpty()
                        && currentTurn.equals(readyTurn)
                        && pack.resultId().equals(readyResultId);
            }
        }
        if (!currentResult) {
            response.set("latestResult", JsonNodeFactory.instance.nullNode());
        } else {
            response.set("latestResult", resultView(pack));
        }
        json(exchange, 200, response);
    }

    private void stopSession(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String actorSessionId = optionalText(request, "actorSessionId");
        if (!requireMainSession(actorSessionId, exchange)) {
            return;
        }
        Session target = requireDispatchTarget(exchange, sessionId,
                optionalText(request, "taskId"), actorSessionId);
        if (target == null) {
            return;
        }
        Task task = tasks.find(target.taskId()).orElse(null);
        if (task != null && task.archived()) {
            error(exchange, 409, "E_TASK_ARCHIVED");
            return;
        }
        // Host 拓扑里真正的取消发生在 DSH 进程内，插件把结果带回；CLI/测试没有
        // 这个字段时才回退到 Moss 自己的 Runtime 台账。
        JsonNode reported = request.get("stopped");
        boolean stopped = reported != null && reported.isBoolean()
                ? reported.asBoolean()
                : server.stopSession(sessionId);
        JsonNode clearNode = request.get("clearQueue");
        boolean clearQueue = clearNode != null && clearNode.asBoolean(false);
        int clearedQueue = request.path("clearedQueue").isIntegralNumber()
                ? Math.max(0, request.path("clearedQueue").asInt()) : 0;
        // 停止成功即不再有在途轮次；即使 DSH 的 turn/ended 丢失，也不让会话
        // 永久停在 RUNNING 并卡住归档。
        if (stopped && turnLedger != null) {
            turnLedger.current(sessionId)
                    .ifPresent(active -> turnLedger.end(sessionId, active.turnId()));
        }
        if (assignments != null
                && (stopped || (clearQueue && clearedQueue > 0))) {
            PrincipalContext stopWho = identity();
            String tenantId = stopWho.tenant().tenantId();
            String principalId = stopWho.principal().principalId();
            try {
                String activeAssignmentId = currentTurnAssignmentId(sessionId);
                if (stopped && activeAssignmentId == null && !hasTurnStartEvent(sessionId)) {
                    // 旧路径/测试没有 TURN_STARTED 归因：只取最新一笔未终态 Assignment。
                    activeAssignmentId = newestActiveAssignmentId(
                            tenantId, principalId, sessionId);
                }
                if (stopped && activeAssignmentId != null) {
                    assignments.cancel(tenantId, principalId, activeAssignmentId, "stopped");
                }
                java.util.List<String> clearedRequestIds = clearedRequestIds(request);
                if (clearQueue && !clearedRequestIds.isEmpty()) {
                    for (String clearedRequestId : clearedRequestIds) {
                        Assignment queued = assignments.findByRequestId(
                                tenantId, principalId, clearedRequestId).orElse(null);
                        if (queued == null || !queued.targetSessionId().equals(sessionId)
                                || queued.assignmentId().equals(activeAssignmentId)) {
                            continue;
                        }
                        assignments.cancel(tenantId, principalId,
                                queued.assignmentId(), "queue-cleared");
                    }
                } else if (clearQueue && clearedQueue > 0 && activeAssignmentId == null) {
                    // 兼容未传 clearedRequestIds 的旧客户端：有当前轮归因时不扩散兜底。
                    for (Assignment active : assignments.listByTarget(
                            tenantId, principalId, sessionId, 200)) {
                        if (active.cancelled()) {
                            continue;
                        }
                        assignments.cancel(tenantId, principalId,
                                active.assignmentId(), "queue-cleared");
                    }
                }
            } catch (RuntimeException failure) {
                log.warn("moss web cancel assignments for stop {} failed: {}", sessionId,
                        failure.getMessage());
            }
        }
        ObjectNode payload = JsonNodeFactory.instance.objectNode();
        payload.put("source", "MAIN");
        payload.put("actorSessionId", actorSessionId);
        payload.put("targetTaskId", target.taskId());
        payload.put("targetSessionId", sessionId);
        payload.put("reason", "user-correction");
        payload.put("stopped", stopped);
        payload.put("clearQueue", clearQueue);
        payload.put("clearedQueue", clearedQueue);
        recordEvent(sessionId, target.taskId(),
                SessionEventType.SESSION_CONTINUE_REJECTED, payload);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("stopped", stopped);
        if (clearQueue) {
            response.put("clearedQueue", clearedQueue);
        }
        json(exchange, 200, response);
    }

    private Session requireDispatchTarget(HttpExchange exchange, String sessionId,
                                          String taskId, String actorSessionId)
            throws IOException {
        if (sessionId == null || sessionId.isBlank() || sessionId.contains("/")) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return null;
        }
        Session target = sessions.find(sessionId).orElse(null);
        if (target == null || !target.scope().equals(currentScope())) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return null;
        }
        if (target.taskId() == null) {
            error(exchange, 409, "E_SESSION_UNASSIGNED");
            return null;
        }
        if (taskId != null && !taskId.isBlank() && !taskId.equals(target.taskId())) {
            error(exchange, 409, "E_TASK_SESSION_MISMATCH");
            return null;
        }
        PrincipalContext who = identity();
        Task task = tasks.find(target.taskId()).orElse(null);
        if (task == null || !task.tenantId().equals(who.tenant().tenantId())
                || !task.principalId().equals(who.principal().principalId())) {
            error(exchange, 404, "E_TASK_NOT_FOUND");
            return null;
        }
        if (actorSessionId == null || !actorSessionId.equals(target.parentSessionId())) {
            error(exchange, 403, "E_ACCESS_DENIED");
            return null;
        }
        return target;
    }

    /** 分支创建后把 child 挂回源会话的项目；权限与归属全部在服务端复核。 */
    private void sessionBranch(HttpExchange exchange) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sourceSessionId = text(request, "sourceSessionId");
        String childSessionId = text(request, "childSessionId");
        if (sourceSessionId == null || sourceSessionId.isBlank()
                || childSessionId == null || childSessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        Session linked = server.linkBranch(identity(), sourceSessionId, childSessionId);
        log.info("moss web session branch linked child={} task={}",
                linked.sessionId(), linked.taskId());
        ObjectNode payload = JsonNodeFactory.instance.objectNode();
        payload.put("sessionId", linked.sessionId());
        payload.put("role", linked.role().name());
        payload.put("taskId", linked.taskId());
        payload.put("parentSessionId", linked.parentSessionId());
        payload.put("source", "BRANCH");
        payload.put("sourceSessionId", sourceSessionId);
        recordEvent("evt_session_adopted_" + linked.sessionId(), linked.sessionId(),
                linked.taskId(), SessionEventType.SESSION_ADOPTED, payload);
        json(exchange, 200, sessionView(linked));
    }

    private void sessionDisposed(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        java.util.Optional<Session> dormant = server.disposeAdoptedSession(identity(), sessionId);
        turnIds.forEach((key, turnId) -> {
            if (key.startsWith(sessionId + ":") && turnIds.remove(key, turnId)) {
                endTurn(sessionId, turnId, "DISPOSED");
            }
        });
        log.info("moss web session disposed id={} dormant={}", sessionId,
                dormant.map(session -> session.status().name()).orElse("absent"));
        if (dormant.isPresent() && dormant.get().status() == SessionStatus.DORMANT) {
            ObjectNode disposedPayload = JsonNodeFactory.instance.objectNode();
            disposedPayload.put("sessionId", sessionId);
            disposedPayload.put("reason", "host-disposed");
            recordEvent(sessionId, dormant.get().taskId(),
                    SessionEventType.SESSION_DISPOSED, disposedPayload);
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        json(exchange, 200, response);
    }

    /** 主会话读取单个会话完整详情；只读，不返回 transcript。 */
    private void sessionDetail(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "GET");
        String actorSessionId = queryParam(exchange, "actorSessionId");
        if (actorSessionId == null || actorSessionId.isBlank()) {
            error(exchange, 400, "E_ACTOR_REQUIRED");
            return;
        }
        if (!requireMainSession(actorSessionId, exchange)) {
            return;
        }
        if (sessionId.isBlank() || sessionId.contains("/")) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        Session target = sessions.find(sessionId).orElse(null);
        if (target == null || !target.scope().equals(currentScope())) {
            error(exchange, 404, "E_SESSION_NOT_FOUND");
            return;
        }
        Task task = null;
        if (target.role() != SessionRole.MAIN) {
            if (target.taskId() == null) {
                error(exchange, 409, "E_SESSION_UNASSIGNED");
                return;
            }
            if (!actorSessionId.equals(target.parentSessionId())) {
                error(exchange, 403, "E_ACCESS_DENIED");
                return;
            }
            task = tasks.find(target.taskId()).orElse(null);
            PrincipalContext who = identity();
            if (task == null || !task.tenantId().equals(who.tenant().tenantId())
                    || !task.principalId().equals(who.principal().principalId())) {
                error(exchange, 404, "E_TASK_NOT_FOUND");
                return;
            }
        } else if (!actorSessionId.equals(target.sessionId())) {
            error(exchange, 403, "E_ACCESS_DENIED");
            return;
        }
        PrincipalContext who = identity();
        boolean running = sessionRunning(sessionId);
        ResultPack pack = results.findBySession(sessionId).orElse(null);
        SessionState state = sessionState(target, openAttentionSessionIds(who));
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        if (task == null) {
            response.putNull("taskId");
            response.putNull("taskTitle");
            response.put("archived", false);
        } else {
            response.put("taskId", task.taskId());
            response.put("taskTitle", task.title());
            response.put("archived", task.archived());
        }
        response.put("sessionId", target.sessionId());
        response.put("label", target.displayLabel());
        response.put("role", target.role().name());
        response.put("status", target.status().name());
        response.put("nodeId", target.nodeId());
        response.put("state", state.name());
        response.put("resumable", target.resumable());
        response.put("dormant", target.status() == SessionStatus.DORMANT);
        response.put("running", running);
        response.put("lastActiveAt", target.lastActiveAt().toString());
        ObjectNode lastTurn = lastTurnView(sessionId);
        if (lastTurn == null) {
            response.set("lastTurn", JsonNodeFactory.instance.nullNode());
        } else {
            response.set("lastTurn", lastTurn);
        }
        if (pack == null) {
            response.set("latestResult", JsonNodeFactory.instance.nullNode());
        } else {
            response.set("latestResult", resultView(pack));
        }
        String assistant = events == null ? null
                : events.latestOfType(sessionId, SessionEventType.TURN_ENDED)
                        .map(event -> payloadText(event.payload(), "lastAssistantMessage"))
                        .orElse(null);
        if (assistant == null) {
            response.putNull("lastAssistantMessage");
        } else {
            response.put("lastAssistantMessage", truncate(assistant, RESULT_SUMMARY_MAX_CHARS));
        }
        ArrayNode attentionNodes = mapper.createArrayNode();
        if (attention != null) {
            attention.list(who.principal(),
                            new AttentionQuery(AttentionState.OPEN, null, null, null, sessionId, 50))
                    .forEach(item -> attentionNodes.add(attentionView(item)));
        }
        response.set("attention", attentionNodes);
        response.set("latestAssignment", latestAssignmentView(sessionId));
        json(exchange, 200, response);
    }

    /** 目标会话历史不可恢复时，由主会话接续路径确认不可续并落 ENDED；MAIN 只能自结束。 */
    private void sessionUnresumable(HttpExchange exchange, String sessionId) throws IOException {
        requireWorkbench();
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String actorSessionId = optionalText(request, "actorSessionId");
        if (!requireMainSession(actorSessionId, exchange)) {
            return;
        }
        Session existing = sessionId == null || sessionId.isBlank() || sessionId.contains("/")
                ? null : sessions.find(sessionId).orElse(null);
        Session target;
        if (existing != null && existing.role() == SessionRole.MAIN) {
            if (!existing.scope().equals(currentScope())) {
                error(exchange, 404, "E_SESSION_NOT_FOUND");
                return;
            }
            if (!sessionId.equals(actorSessionId)) {
                error(exchange, 403, "E_ACCESS_DENIED");
                return;
            }
            String targetTask = optionalText(request, "taskId");
            if (targetTask != null && !targetTask.isBlank()) {
                error(exchange, 409, "E_TASK_SESSION_MISMATCH");
                return;
            }
            target = existing;
        } else {
            target = requireDispatchTarget(exchange, sessionId,
                    optionalText(request, "taskId"), actorSessionId);
            if (target == null) {
                return;
            }
        }
        if (target.status() != SessionStatus.ENDED) {
            sessions.end(sessionId);
            ObjectNode payload = JsonNodeFactory.instance.objectNode();
            payload.put("source", "MAIN");
            payload.put("actorSessionId", actorSessionId);
            String reason = optionalText(request, "reason");
            payload.put("reason", reason == null || reason.isBlank()
                    ? "history-unavailable" : reason);
            recordEvent(sessionId, target.taskId(), SessionEventType.SESSION_ENDED, payload);
        }
        Session latest = sessions.find(sessionId).orElse(target);
        json(exchange, 200, sessionView(latest));
    }

    /**
     * 每个 DSH step 都会触发 pre-step；同一个 (session, turn) 必须返回同一个 Moss turnId，
     * 避免重试/多 step 重复授权。
     */
    private void turnAuthorize(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        JsonNode turnNode = request.get("turn");
        if (turnNode == null || !turnNode.isIntegralNumber() || turnNode.asLong() < 1) {
            error(exchange, 400, "E_TURN_REQUIRED");
            return;
        }
        long turn = turnNode.asLong();
        try {
            server.requireAdoptedSession(identity(), sessionId);
        } catch (TenancyAccessException denied) {
            // 拒绝也要有审计：生成 turnId 并落一条 DENIED，后续 turn/end 统一收口。
            // 只有属于本 Principal 的 session 才写，避免跨 scope 的请求污染别人的审计。
            String deniedTurnId = turnIds.computeIfAbsent(
                    sessionId + ":" + turn, key -> turnIdFor(sessionId, turn));
            PrincipalContext who = identity();
            java.util.Optional<io.github.grandtheory.moss.domain.SessionStatus> owned =
                    server.ownedSessionStatus(who, sessionId);
            if (webTurns != null && owned.isPresent()) {
                webTurns.authorized(new WebTurn(
                        deniedTurnId, sessionId,
                        who.tenant().tenantId(), who.principal().principalId(),
                        who.workspace().workspaceId(), who.agent().agentId(),
                        turn, "DENIED", Instant.now(), null));
            }
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("allow", false);
            response.put("reason", denyReason(owned));
            response.put("turnId", deniedTurnId);
            json(exchange, 200, response);
            return;
        }
        String turnId = turnIds.computeIfAbsent(
                sessionId + ":" + turn, key -> turnIdFor(sessionId, turn));
        beginTurn(sessionId, turnId);
        if (webTurns != null) {
            PrincipalContext who = identity();
            webTurns.authorized(new WebTurn(
                    turnId, sessionId,
                    who.tenant().tenantId(), who.principal().principalId(),
                    who.workspace().workspaceId(), who.agent().agentId(),
                    turn, "AUTHORIZED", Instant.now(), null));
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("allow", true);
        response.put("sessionId", sessionId);
        response.put("turn", turn);
        response.put("turnId", turnId);
        json(exchange, 200, response);
    }

    private void turnEnded(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        JsonNode turnNode = request.get("turn");
        long turn = turnNode != null && turnNode.isIntegralNumber() ? turnNode.asLong() : -1L;
        String status = text(request, "status");
        if (turn >= 1) {
            String normalized = status == null ? "UNKNOWN" : status.toUpperCase(Locale.ROOT);
            String turnId = turnIds.remove(sessionId + ":" + turn);
            if (turnId != null) {
                endTurn(sessionId, turnId, normalized);
            } else if (server.ownsSession(identity(), sessionId)) {
                // Control/Host 重启后 turnIds 为空；DSH resume 会补发 interrupted
                // turn/end，按 (session_id, dsh_turn) 收口上一进程留下的审计行。
                activeTurns.remove(sessionId, turnIdFor(sessionId, turn));
                if (webTurns != null) {
                    webTurns.endedBySessionTurn(sessionId, turn, normalized, Instant.now());
                }
            }
        }
        log.info("moss web turn ended session={} turn={} status={}",
                sessionId, turn, status);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        json(exchange, 200, response);
    }

    private void toolAuthorize(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        if (toolGuard == null || turnLedger == null) {
            error(exchange, 503, "E_GUARD_DISABLED");
            return;
        }
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        String toolCallId = text(request, "toolCallId");
        String tool = text(request, "tool");
        if (sessionId == null || toolCallId == null || tool == null) {
            error(exchange, 400, "E_TOOL_REQUEST_INCOMPLETE");
            return;
        }
        try {
            server.requireAdoptedSession(identity(), sessionId);
        } catch (TenancyAccessException denied) {
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("decision", "deny");
            response.put("reason", denyReason(server.ownedSessionStatus(identity(), sessionId)));
            json(exchange, 200, response);
            return;
        }
        Path root = workspaceRoot.get();
        if (root == null) {
            error(exchange, 503, "E_WORKSPACE_UNAVAILABLE");
            return;
        }
        ToolRequest toolRequest = new ToolRequest(
                actor(), root, sessionId, toolCallId, tool,
                relativeToWorkspace(optionalText(request, "path"), root),
                optionalText(request, "argsDigest"), null);
        try {
            ToolDecision decision = toolGuard.authorize(toolRequest);
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("decision", decision.outcome().name().toLowerCase(Locale.ROOT));
            if (decision.reason() != null) {
                response.put("reason", decision.reason());
            }
            if (decision.authorizationId() != null) {
                response.put("authorizationId", decision.authorizationId());
            }
            if (decision.approvalId() != null) {
                response.put("approvalId", decision.approvalId());
            }
            log.info("moss web tool authorize session={} tool={} decision={} reason={}",
                    sessionId, tool, decision.outcome(), decision.reason());
            json(exchange, 200, response);
        } catch (ToolGuardException failure) {
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("decision", "deny");
            response.put("reason", failure.code());
            json(exchange, statusOfToolGuard(failure.code()), response);
        }
    }

    private void toolDispatched(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        if (toolGuard == null) {
            error(exchange, 503, "E_GUARD_DISABLED");
            return;
        }
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        String authorizationId = text(request, "authorizationId");
        String toolCallId = text(request, "toolCallId");
        if (sessionId == null || authorizationId == null || toolCallId == null) {
            error(exchange, 400, "E_DISPATCH_INCOMPLETE");
            return;
        }
        try {
            server.requireAdoptedSession(identity(), sessionId);
            ToolGuardService.DispatchResult result = toolGuard.dispatched(
                    actor(), sessionId, authorizationId, toolCallId);
            log.info("moss web tool dispatched session={} authorization={}",
                    sessionId, authorizationId);
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("dispatched", result.dispatched());
            json(exchange, 200, response);
        } catch (TenancyAccessException denied) {
            error(exchange, 403, "E_SESSION_ENDED");
        } catch (ToolGuardException failure) {
            error(exchange, statusOfToolGuard(failure.code()), failure.code());
        }
    }

    /**
     * DSH 工具通常上报绝对路径；Tool Guard 的边界策略要求 workspace 相对路径。
     *
     * <p>这里只做字面前缀裁剪，<b>不</b> normalize：`dir-link/../outside` 必须把
     * `..` 和符号链接原样留给 {@code WorkspacePathPolicy} 做物理 resolve，否则
     * 绝对路径会先被 lexical normalize 成“看起来在 workspace 内”。不在 workspace
     * 字面之下的绝对路径原样返回，由策略按绝对路径拒绝。
     */
    static String relativeToWorkspace(String path, Path workspaceRoot) {
        if (path == null) {
            return null;
        }
        try {
            Path candidate = Path.of(path);
            if (!candidate.isAbsolute()) {
                return path;
            }
            Path root = workspaceRoot.toAbsolutePath().normalize();
            Path absolute = candidate.toAbsolutePath();
            int rootCount = root.getNameCount();
            if (absolute.getNameCount() <= rootCount) {
                return path;
            }
            for (int i = 0; i < rootCount; i++) {
                if (!absolute.getName(i).equals(root.getName(i))) {
                    return path;
                }
            }
            // Path.relativize() normalizes and would erase `dir-link/..`; subpath()
            // keeps the components for WorkspacePathPolicy's physical resolve.
            return absolute.subpath(rootCount, absolute.getNameCount()).toString();
        } catch (RuntimeException invalid) {
            return path;
        }
    }

    private ToolActor actor() {
        PrincipalContext who = identity();
        return new ToolActor(
                who.tenant().tenantId(), who.principal().principalId(),
                who.workspace().workspaceId(), who.agent().agentId());
    }

    private synchronized void beginTurn(String sessionId, String turnId) {
        if (turnLedger == null) {
            return;
        }
        String active = activeTurns.get(sessionId);
        if (turnId.equals(active)) {
            return;
        }
        if (active != null) {
            turnLedger.end(sessionId, active);
        }
        turnLedger.begin(sessionId, turnId);
        activeTurns.put(sessionId, turnId);
    }

    private synchronized void endTurn(String sessionId, String turnId, String status) {
        if (turnLedger != null) {
            turnLedger.end(sessionId, turnId);
        }
        activeTurns.remove(sessionId, turnId);
        if (webTurns != null) {
            webTurns.ended(turnId, status, Instant.now());
        }
    }

    private static String denyReason(
            java.util.Optional<io.github.grandtheory.moss.domain.SessionStatus> owned) {
        return owned
                .map(status -> status == io.github.grandtheory.moss.domain.SessionStatus.ENDED
                        ? "E_SESSION_ENDED" : "E_IDENTITY_DISABLED")
                .orElse("E_ACCESS_DENIED");
    }

    /**
     * 从 {@code (sessionId, dshTurn)} 确定性派生 turnId：Control 重启或同轮重试时
     * 生成同一个 id，避免 {@code web_turns} 的 (session_id, dsh_turn) 唯一约束冲突。
     */
    private static String turnIdFor(String sessionId, long turn) {
        return "t_" + UUID.nameUUIDFromBytes(
                (sessionId + ":" + turn).getBytes(StandardCharsets.UTF_8));
    }

    private static int statusOfToolGuard(String code) {
        return switch (code) {
            case "E_NOT_FOUND" -> 404;
            case "E_CONFLICT", "E_DENIED", "E_ALREADY_DISPATCHED",
                    "E_NOT_APPROVED", "E_NOT_PENDING", "E_APPROVAL_EXPIRED" -> 409;
            case "E_AUDIT_UNAVAILABLE", "E_INTERNAL" -> 503;
            default -> 400;
        };
    }

    private void enter(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        TenancyContext current = ensureEntered();
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("tenantId", current.tenant().tenantId());
        body.put("principalId", current.principal().principalId());
        body.put("sessionId", current.session().sessionId());
        body.put("displayName", current.principal().displayName());
        json(exchange, 200, body);
    }

    private void session(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        TenancyContext current = ensureEntered();
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("sessionId", current.session().sessionId());
        body.put("title", "Moss 会话");
        body.put("updatedAt", current.session().lastActiveAt().toString());
        json(exchange, 200, body);
    }

    private void newSession(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        if (running.get()) {
            error(exchange, 409, "E_TURN_IN_PROGRESS");
            return;
        }
        String sessionId;
        synchronized (entering) {
            TenancyContext current = ensureEntered();
            server.endSession(current);
            context.set(null);
            sessionId = ensureEntered().session().sessionId();
        }
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("sessionId", sessionId);
        json(exchange, 200, body);
    }

    private void prompt(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String text = text(request, "text");
        if (text == null || text.isBlank()) {
            error(exchange, 400, "E_EMPTY_PROMPT");
            return;
        }
        TenancyContext current = ensureEntered();
        if (!running.compareAndSet(false, true)) {
            error(exchange, 409, "E_TURN_IN_PROGRESS");
            return;
        }
        Object writeLock = new Object();
        try {
            exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson");
            // 0 表示 chunked：事件边到边写，浏览器不必等整轮结束。
            exchange.sendResponseHeaders(200, 0);
            TurnResult result = server.submit(current, text,
                    event -> writeEvent(exchange, writeLock, event));
            writeResult(exchange, writeLock, result.status().name(),
                    result.finalText(), result.error(), result);
        } catch (TenancyAccessException failure) {
            // 会话被外部结束时 TurnGateway 抛这个；让 UI 显示“请新建会话”。
            writeResult(exchange, writeLock, "FAILED", null, "E_SESSION_ENDED", null);
        } catch (IllegalStateException failure) {
            writeResult(exchange, writeLock, "FAILED", null, "E_UNAVAILABLE", null);
        } catch (RuntimeException failure) {
            log.error("moss web prompt failed", failure);
            writeResult(exchange, writeLock, "FAILED", null, "E_INTERNAL", null);
        } finally {
            running.set(false);
        }
    }

    private void writeEvent(HttpExchange exchange, Object lock, TurnEvent event) {
        try {
            writeLine(exchange, lock, "{\"type\":\"event\",\"event\":" + event.json() + "}");
        } catch (IOException failure) {
            // 浏览器断开时不能把 Runtime 的读取线程带崩；TurnService 会记下这个失败。
            throw new UncheckedIOException(failure);
        }
    }

    private void writeResult(HttpExchange exchange, Object lock, String status,
                             String finalText, String error, TurnResult result) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("type", "result");
        body.put("status", status);
        if (finalText != null) {
            body.put("finalText", finalText);
        }
        if (error != null && !error.isBlank()) {
            body.put("error", error);
        }
        if (result != null) {
            ObjectNode usage = body.putObject("usage");
            usage.put("inputTokens", result.usage().inputTokens());
            usage.put("outputTokens", result.usage().outputTokens());
        }
        try {
            writeLine(exchange, lock, mapper.writeValueAsString(body));
        } catch (IOException failure) {
            log.debug("moss web prompt result write failed: {}", failure.getMessage());
        }
    }

    private static void writeLine(HttpExchange exchange, Object lock, String line)
            throws IOException {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (lock) {
            OutputStream out = exchange.getResponseBody();
            out.write(bytes);
            out.flush();
        }
    }

    private void cancel(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        boolean cancelled = running.get();
        if (cancelled) {
            TenancyContext current = context.get();
            if (current != null) {
                try {
                    server.stop(current);
                } catch (RuntimeException failure) {
                    log.warn("cancel failed session={}: {}", current.session().sessionId(),
                            failure.getMessage());
                }
            }
        }
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("cancelled", cancelled);
        json(exchange, 200, body);
    }

    private void health(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        MossServer.Health health = server.health();
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("ok", health.storesOk() && !health.closing());
        RuntimeInfo currentRuntime = runtime.get();
        body.put("runtimeReady", currentRuntime != null);
        if (currentRuntime != null) {
            body.put("runtimeId", currentRuntime.runtimeId());
        }
        TenancyContext current = context.get();
        if (current != null) {
            body.put("sessionId", current.session().sessionId());
        }
        body.put("inFlightTurns", health.inFlightTurns());
        json(exchange, 200, body);
    }

    private TenancyContext ensureEntered() {
        TenancyContext current = context.get();
        if (current != null) {
            return current;
        }
        synchronized (entering) {
            current = context.get();
            if (current == null) {
                current = server.enter(tenantId, provider, accountId, displayName);
                context.set(current);
                log.info("moss web entered tenant={} principal={} session={}",
                        current.tenant().tenantId(), current.principal().principalId(),
                        current.session().sessionId());
            }
            return current;
        }
    }

    private boolean authorized(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return false;
        }
        byte[] provided = header.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8);
        byte[] expected = serviceToken.getBytes(StandardCharsets.UTF_8);
        return java.security.MessageDigest.isEqual(provided, expected);
    }

    private void requireMethod(HttpExchange exchange, String method) {
        if (!method.equals(exchange.getRequestMethod())) {
            throw new IllegalArgumentException("method");
        }
    }

    private JsonNode body(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            byte[] bytes = input.readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) {
                throw new IllegalArgumentException("body too large");
            }
            if (bytes.length == 0) {
                return JsonNodeFactory.instance.objectNode();
            }
            JsonNode node = mapper.readTree(bytes);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("body must be a json object");
            }
            return node;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isTextual() ? null : value.asText();
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isTextual() || value.asText().isBlank()
                ? null : value.asText();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void json(HttpExchange exchange, int status, ObjectNode body) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void error(HttpExchange exchange, int status, String code) throws IOException {
        error(exchange, status, code, null, null);
    }

    private void error(HttpExchange exchange, int status, String code,
                       String message, String fieldError) throws IOException {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("error", code);
        if (message != null && !message.isBlank()) {
            body.put("message", message);
        }
        if (fieldError != null && !fieldError.isBlank()) {
            body.put("fieldError", fieldError);
        }
        json(exchange, status, body);
    }
}
