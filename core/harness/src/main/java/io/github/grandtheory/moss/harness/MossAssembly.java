package io.github.grandtheory.moss.harness;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.adapter.dsh.DshProcessLauncher;
import io.github.grandtheory.moss.adapter.dsh.DshRuntimeFactory;
import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.adapter.dsh.SameUserLauncher;
import io.github.grandtheory.moss.adapter.dsh.SetprivLauncher;
import io.github.grandtheory.moss.adapter.filesystem.PosixTaskFiles;
import io.github.grandtheory.moss.adapter.filesystem.PosixWorkspaceFiles;
import io.github.grandtheory.moss.adapter.postgres.JdbcAgentCatalog;
import io.github.grandtheory.moss.adapter.postgres.JdbcAssignmentStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcConfirmationStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcMainWakeupStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodeBindingStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodePairingStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodePreferenceStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodeStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcAttentionPolicyStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcAttentionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcAgentDefinitionCatalog;
import io.github.grandtheory.moss.adapter.postgres.JdbcNotificationStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcPortalEventStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcResultPackStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcPrincipalStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionEventStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionModelSelectionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcPromptPreferencesStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcTaskStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcTenantStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcToolGuardStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcToolPermissionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcWebTurnStore;
import io.github.grandtheory.moss.adapter.worker.LocalNodeWorkerFlow;
import io.github.grandtheory.moss.adapter.worker.ServerHostWorkerFlow;
import io.github.grandtheory.moss.adapter.postgres.JdbcUidAllocator;
import io.github.grandtheory.moss.adapter.postgres.JdbcWorkspaceStore;
import io.github.grandtheory.moss.adapter.postgres.PostgresDatabase;
import io.github.grandtheory.moss.application.AgentCatalogService;
import io.github.grandtheory.moss.application.AttentionPolicyService;
import io.github.grandtheory.moss.application.AssignmentService;
import io.github.grandtheory.moss.application.ConfirmationService;
import io.github.grandtheory.moss.application.LocalFileService;
import io.github.grandtheory.moss.application.LocalSessionService;
import io.github.grandtheory.moss.application.MainWakeupService;
import io.github.grandtheory.moss.application.NodeAssignmentService;
import io.github.grandtheory.moss.application.NodeDirectoryService;
import io.github.grandtheory.moss.application.NodePolicy;
import io.github.grandtheory.moss.application.NodePreferenceService;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.AttentionService;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.AgentDefaults;
import io.github.grandtheory.moss.application.NotificationService;
import io.github.grandtheory.moss.application.AgentDefinitionService;
import io.github.grandtheory.moss.application.PrincipalService;
import io.github.grandtheory.moss.application.ResultPackService;
import io.github.grandtheory.moss.application.SessionAgentRuntimeLookup;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.SessionRuntimeLocator;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.PromptPreferencesService;
import io.github.grandtheory.moss.application.TaskService;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.TenancyService;
import io.github.grandtheory.moss.application.TurnGateway;
import io.github.grandtheory.moss.application.TurnService;
import io.github.grandtheory.moss.application.WorkspaceService;
import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.application.port.AttentionPolicyStore;
import io.github.grandtheory.moss.application.port.ConfirmationStore;
import io.github.grandtheory.moss.application.port.MainWakeupStore;
import io.github.grandtheory.moss.application.port.NodeBindingStore;
import io.github.grandtheory.moss.application.port.NodePairingStore;
import io.github.grandtheory.moss.application.port.NodePreferenceStore;
import io.github.grandtheory.moss.application.port.NodeStore;
import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.application.port.AgentDefinitionCatalog;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.NotificationDeliveryPort;
import io.github.grandtheory.moss.application.port.NotificationStore;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.application.port.ResultPackStore;
import io.github.grandtheory.moss.application.port.PortalEventStore;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.port.SessionModelSelectionStore;
import io.github.grandtheory.moss.application.port.AssignmentStore;
import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskFiles;
import io.github.grandtheory.moss.application.port.PromptPreferencesStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.application.port.TransactionRunner;
import io.github.grandtheory.moss.application.port.UidAllocator;
import io.github.grandtheory.moss.application.port.WebTurnStore;
import io.github.grandtheory.moss.application.port.WorkspaceFiles;
import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.application.toolguard.ApprovalPort;
import io.github.grandtheory.moss.application.toolguard.ToolGuardCredentials;
import io.github.grandtheory.moss.application.toolguard.ToolGuardService;
import io.github.grandtheory.moss.application.toolguard.ToolGuardStore;
import io.github.grandtheory.moss.application.toolguard.ToolPermissionStore;
import io.github.grandtheory.moss.application.toolguard.ToolRisk;
import io.github.grandtheory.moss.application.toolguard.TurnLedger;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryAssignmentStore;
import io.github.grandtheory.moss.harness.memory.InMemoryConfirmationStore;
import io.github.grandtheory.moss.harness.memory.InMemoryMainWakeupStore;
import io.github.grandtheory.moss.harness.memory.InMemoryNodeBindingStore;
import io.github.grandtheory.moss.harness.memory.InMemoryNodePairingStore;
import io.github.grandtheory.moss.harness.memory.InMemoryNodePreferenceStore;
import io.github.grandtheory.moss.harness.memory.InMemoryNodeStore;
import io.github.grandtheory.moss.harness.memory.InMemoryAttentionPolicyStore;
import io.github.grandtheory.moss.harness.memory.InMemoryAttentionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentDefinitionCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryPortalEventStore;
import io.github.grandtheory.moss.harness.memory.InMemoryResultPackStore;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionModelSelectionStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTaskFiles;
import io.github.grandtheory.moss.harness.memory.InMemoryNotificationStore;
import io.github.grandtheory.moss.harness.memory.InMemoryPromptPreferencesStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTaskStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTenantStore;
import io.github.grandtheory.moss.harness.memory.InMemoryToolGuardStore;
import io.github.grandtheory.moss.harness.memory.InMemoryToolPermissionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryWebTurnStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTurnLedger;
import io.github.grandtheory.moss.harness.memory.InMemoryWorkspaceStore;
import io.github.grandtheory.moss.harness.memory.ImmediateTransactions;

/**
 * 唯一装配点：一次性 CLI 与长驻宿主共用同一套 stores、服务与 Runtime 注册表。
 *
 * <p>打开即确保租户存在；PG 模式由本类持有 {@link PostgresDatabase}，关闭顺序固定为
 * “先停 Runtime，再关连接池”。
 */
public final class MossAssembly implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MossAssembly.class);

    private final MossConfig config;
    private final MossServer server;
    private final SessionKernelRegistry registry;
    private final IdleRuntimeReaper reaper;
    private final AgentDefinitionCatalog definitions;
    private final SessionService sessionService;
    private final TaskService taskService;
    private final PromptPreferencesService promptPreferencesService;
    private final NotificationService notificationService;
    private final AttentionService attentionService;
    private final AssignmentService assignmentService;
    private final NodeConnectionHub nodeConnections;
    private final NodeRegistryService nodeRegistryService;
    private final NodePreferenceService nodePreferenceService;
    private final NodeDirectoryService nodeDirectoryService;
    private final ConfirmationService confirmationService;
    private final LocalFileService localFileService;
    private final MainWakeupService mainWakeupService;
    private final NodeAssignmentService nodeAssignmentService;
    private final LocalSessionService localSessionService;
    private final ServerHostWorkerFlow serverHostWorkerFlow;
    private final NodePolicy nodePolicy;
    private final AttentionPolicyService attentionPolicyService;
    private final ResultPackService resultPackService;
    private final WorkbenchEventService workbenchEventService;
    private final PostgresDatabase database;
    private final ToolGuardService toolGuardService;
    private final TurnLedger turnLedger;
    private final ToolPermissionStore toolPermissions;
    private final WebTurnStore webTurns;
    private final PortalAuditService portalAudit;
    private final WorkspaceFiles workspaceFiles;
    private final DshProcessLauncher launcher;
    private final Set<String> provisioned = ConcurrentHashMap.newKeySet();
    private final Object provisionLock = new Object();
    private boolean closed;

    private MossAssembly(MossConfig config, MossServer server,
                         SessionKernelRegistry registry, IdleRuntimeReaper reaper,
                         AgentDefinitionCatalog definitions, SessionService sessionService,
                         TaskService taskService,
                         PromptPreferencesService promptPreferencesService,
                         NotificationService notificationService,
                         AttentionService attentionService,
                         AssignmentService assignmentService,
                         NodeConnectionHub nodeConnections,
                         NodeRegistryService nodeRegistryService,
                         NodePreferenceService nodePreferenceService,
                         NodeDirectoryService nodeDirectoryService,
                         ConfirmationService confirmationService,
                         LocalFileService localFileService,
                         MainWakeupService mainWakeupService,
                         NodeAssignmentService nodeAssignmentService,
                         LocalSessionService localSessionService,
                         ServerHostWorkerFlow serverHostWorkerFlow,
                         NodePolicy nodePolicy,
                         AttentionPolicyService attentionPolicyService,
                         ResultPackService resultPackService,
                         WorkbenchEventService workbenchEventService,
                         PostgresDatabase database,
                         ToolGuardService toolGuardService, TurnLedger turnLedger,
                         ToolPermissionStore toolPermissions, WebTurnStore webTurns,
                         PortalAuditService portalAudit, WorkspaceFiles workspaceFiles,
                         DshProcessLauncher launcher) {
        this.config = config;
        this.server = server;
        this.registry = registry;
        this.reaper = reaper;
        this.definitions = definitions;
        this.sessionService = sessionService;
        this.taskService = taskService;
        this.promptPreferencesService = promptPreferencesService;
        this.notificationService = notificationService;
        this.attentionService = attentionService;
        this.assignmentService = assignmentService;
        this.nodeConnections = nodeConnections;
        this.nodeRegistryService = nodeRegistryService;
        this.nodePreferenceService = nodePreferenceService;
        this.nodeDirectoryService = nodeDirectoryService;
        this.confirmationService = confirmationService;
        this.localFileService = localFileService;
        this.mainWakeupService = mainWakeupService;
        this.nodeAssignmentService = nodeAssignmentService;
        this.localSessionService = localSessionService;
        this.serverHostWorkerFlow = serverHostWorkerFlow;
        this.nodePolicy = nodePolicy;
        this.attentionPolicyService = attentionPolicyService;
        this.resultPackService = resultPackService;
        this.workbenchEventService = workbenchEventService;
        this.database = database;
        this.toolGuardService = toolGuardService;
        this.turnLedger = turnLedger;
        this.toolPermissions = toolPermissions;
        this.webTurns = webTurns;
        this.portalAudit = portalAudit;
        this.workspaceFiles = workspaceFiles;
        this.launcher = launcher;
    }

    public static MossAssembly open(MossConfig config) {
        return open(config, NotificationDeliveryPort.NOOP);
    }

    public static MossAssembly open(MossConfig config, NotificationDeliveryPort deliveryPort) {
        PostgresDatabase openedDatabase = null;
        try {
            TenantStore tenantStore;
            PrincipalStore principalStore;
            WorkspaceStore workspaceStore;
            AgentCatalog agentStore;
            AgentDefinitionCatalog definitionStore;
            SessionStore sessionStore;
            SessionModelSelectionStore modelSelectionStore;
            TaskStore taskStore;
            PromptPreferencesStore promptPreferencesStore;
            NotificationStore notificationStore;
            AttentionStore attentionStore;
            AssignmentStore assignmentStore;
            NodeStore nodeStore;
            NodeBindingStore nodeBindingStore;
            NodePairingStore nodePairingStore;
            NodePreferenceStore nodePreferenceStore;
            ConfirmationStore confirmationStore;
            MainWakeupStore mainWakeupStore;
            AttentionPolicyStore attentionPolicyStore;
            ResultPackStore resultPackStore;
            SessionEventStore sessionEventStore;
            UidAllocator uidAllocator;
            TransactionRunner transactions;
            ToolPermissionStore toolPermissions;
            ToolGuardStore toolAudit;
            if (config.database() != null) {
                openedDatabase = PostgresDatabase.open(config.database());
                var connections = openedDatabase.connections();
                tenantStore = new JdbcTenantStore(connections);
                principalStore = new JdbcPrincipalStore(connections);
                workspaceStore = new JdbcWorkspaceStore(connections);
                agentStore = new JdbcAgentCatalog(connections);
                definitionStore = new JdbcAgentDefinitionCatalog(connections);
                sessionStore = new JdbcSessionStore(connections);
                modelSelectionStore = new JdbcSessionModelSelectionStore(connections);
                taskStore = new JdbcTaskStore(connections);
                promptPreferencesStore = new JdbcPromptPreferencesStore(connections);
                notificationStore = new JdbcNotificationStore(connections);
                attentionStore = new JdbcAttentionStore(connections);
                assignmentStore = new JdbcAssignmentStore(connections);
                nodeStore = new JdbcNodeStore(connections);
                nodeBindingStore = new JdbcNodeBindingStore(connections);
                nodePairingStore = new JdbcNodePairingStore(connections);
                nodePreferenceStore = new JdbcNodePreferenceStore(connections);
                confirmationStore = new JdbcConfirmationStore(connections);
                mainWakeupStore = new JdbcMainWakeupStore(connections);
                attentionPolicyStore = new JdbcAttentionPolicyStore(connections);
                resultPackStore = new JdbcResultPackStore(connections);
                sessionEventStore = new JdbcSessionEventStore(connections);
                uidAllocator = new JdbcUidAllocator(connections);
                transactions = openedDatabase.transactions();
                toolPermissions = new JdbcToolPermissionStore(connections);
                toolAudit = new JdbcToolGuardStore(connections);
            } else {
                tenantStore = new InMemoryTenantStore();
                principalStore = new InMemoryPrincipalStore();
                workspaceStore = new InMemoryWorkspaceStore();
                agentStore = new InMemoryAgentCatalog();
                definitionStore = new InMemoryAgentDefinitionCatalog(agentStore);
                sessionStore = new InMemorySessionStore();
                modelSelectionStore = new InMemorySessionModelSelectionStore(sessionStore);
                taskStore = new InMemoryTaskStore();
                promptPreferencesStore = new InMemoryPromptPreferencesStore();
                notificationStore = new InMemoryNotificationStore();
                attentionStore = new InMemoryAttentionStore();
                assignmentStore = new InMemoryAssignmentStore(sessionStore);
                nodeStore = new InMemoryNodeStore();
                nodeBindingStore = new InMemoryNodeBindingStore();
                nodePairingStore = new InMemoryNodePairingStore();
                nodePreferenceStore = new InMemoryNodePreferenceStore();
                confirmationStore = new InMemoryConfirmationStore();
                mainWakeupStore = new InMemoryMainWakeupStore();
                attentionPolicyStore = new InMemoryAttentionPolicyStore();
                resultPackStore = new InMemoryResultPackStore();
                sessionEventStore = new InMemorySessionEventStore();
                uidAllocator = new AtomicUidAllocator(30000);
                transactions = new ImmediateTransactions();
                toolPermissions = new InMemoryToolPermissionStore();
                toolAudit = new InMemoryToolGuardStore();
            }
            tenantStore.ensure(new Tenant(
                    config.tenantId(), config.tenantName(), TenantStatus.ACTIVE));
            UuidIdGenerator ids = new UuidIdGenerator();
            PortalEventStore portalEventStore = openedDatabase == null
                    ? new InMemoryPortalEventStore()
                    : new JdbcPortalEventStore(openedDatabase.connections());
            PortalAuditService portalAudit = new PortalAuditService(
                    portalEventStore, ids, Clock.system());

            PrincipalService principalService =
                    new PrincipalService(principalStore, ids, uidAllocator);
            WorkspaceService workspaceService = new WorkspaceService(workspaceStore);
            AgentCatalogService agentService = new AgentCatalogService(agentStore);
            SessionService sessionService = new SessionService(sessionStore, taskStore, ids, Clock.system());
            TaskFiles taskFiles = openedDatabase == null
                    ? new InMemoryTaskFiles()
                    : new PosixTaskFiles(config.storageRoot(), config.enforceIsolation());
            TaskService taskService = new TaskService(taskStore, taskFiles, ids, Clock.system());
            PromptPreferencesService promptPreferencesService =
                    new PromptPreferencesService(promptPreferencesStore, Clock.system());
            AttentionPolicyService attentionPolicyService = new AttentionPolicyService(
                    attentionPolicyStore, sessionEventStore, ids, Clock.system());
            AttentionService attentionService = new AttentionService(
                    attentionStore, attentionPolicyService, sessionEventStore,
                    taskStore, sessionStore, ids, Clock.system(), transactions);
            NodePolicy nodePolicy = NodePolicy.defaults();
            NodeConnectionHub nodeConnections = new NodeConnectionHub();
            NodeRegistryService nodeRegistryService = new NodeRegistryService(
                    nodeStore, nodeBindingStore, nodePairingStore, nodeConnections,
                    Clock.system(), ids, nodePolicy, portalAudit);
            NodePreferenceService nodePreferenceService = new NodePreferenceService(
                    nodePreferenceStore, nodeRegistryService, Clock.system());
            NodeDirectoryService nodeDirectoryService = new NodeDirectoryService(
                    nodeRegistryService, nodeConnections, ids, nodePolicy, Clock.system());
            ConfirmationService confirmationService = new ConfirmationService(
                    confirmationStore, new JacksonConfirmationCodec(), taskStore, sessionStore,
                    nodeRegistryService, nodePreferenceService, ids, Clock.system(), nodePolicy,
                    portalAudit);
            AssignmentService assignmentService = new AssignmentService(
                    assignmentStore, sessionStore, attentionStore, Clock.system(), ids,
                    nodeRegistryService);
            assignmentService.reconcile();
            ResultPackService resultPackService = new ResultPackService(
                    resultPackStore, ids, Clock.system());
            NotificationService notificationService = new NotificationService(
                    notificationStore, resultPackService, deliveryPort, ids, Clock.system());
            WorkbenchEventService workbenchEventService = new WorkbenchEventService(sessionEventStore);
            MainWakeupService mainWakeupService = new MainWakeupService(
                    mainWakeupStore, ids, Clock.system());
            LocalFileService localFileService = new LocalFileService(
                    sessionStore, taskStore, nodeRegistryService, nodeConnections, ids,
                    Clock.system(), nodePolicy, portalAudit);
            WebTurnStore webTurns = openedDatabase == null
                    ? new InMemoryWebTurnStore()
                    : new JdbcWebTurnStore(openedDatabase.connections());
            LocalNodeWorkerFlow localWorkerFlow = new LocalNodeWorkerFlow(
                    sessionService, taskStore, assignmentService, workbenchEventService,
                    webTurns, nodeDirectoryService, mainWakeupService, Clock.system());
            ServerHostWorkerFlow serverHostWorkerFlow = new ServerHostWorkerFlow(
                    sessionService, taskStore, assignmentService, workbenchEventService,
                    webTurns, Clock.system());
            NodeAssignmentService nodeAssignmentService = new NodeAssignmentService(
                    assignmentService, sessionService, sessionStore, taskStore,
                    nodeRegistryService, nodeConnections, nodeDirectoryService,
                    workbenchEventService, mainWakeupService, ids, Clock.system(),
                    nodePolicy, portalAudit);
            nodeAssignmentService.setWorkerFlow(localWorkerFlow);
            LocalSessionService localSessionService = new LocalSessionService(
                    sessionStore, taskStore, nodeRegistryService, nodeConnections,
                    sessionEventStore, nodeAssignmentService, ids, Clock.system(),
                    nodePolicy, portalAudit);
            TenancyService tenancy = new TenancyService(
                    tenantStore, principalService, workspaceService, agentService, sessionService,
                    transactions);

            SessionRuntimeLocator locator = new SessionRuntimeLocator(
                    sessionStore, tenantStore, principalStore, workspaceStore, agentStore,
                    config.storageRoot());
            DshSettings settings = config.dsh();
            ModelProviderCatalog providers = providerCatalog(settings);
            AgentDefaults agentDefaults = new AgentDefaults(
                    new ModelSelection(settings.provider(), settings.model(), null));
            AgentDefinitionService definitions = new AgentDefinitionService(
                    definitionStore, providers, agentDefaults);
            SessionAgentRuntimeLookup runtimeLookup = new SessionAgentRuntimeLookup(
                    sessionStore, definitions, modelSelectionStore, providers);
            WorkspaceFiles workspaceFiles = workspaceFiles(
                    config.storageRoot(), settings.baseHome(), config.enforceIsolation());
            DshProcessLauncher launcher = launcher(config.enforceIsolation());
            TurnLedger turnLedger = new InMemoryTurnLedger();
            ToolGuardSettings guardSettings = config.toolGuard();
            if (guardSettings.enabled() && openedDatabase == null) {
                log.warn("Tool Guard 使用内存 store：审计/审批重启即丢；生产请配置 --db-*");
            }
            ToolGuardService toolGuardService = new ToolGuardService(
                    StaticToolCatalog.baseline(), toolPermissions, toolAudit, turnLedger,
                    new StoreToolResourceLookup(sessionStore, workspaceStore, agentStore),
                    ApprovalPort.NOOP, Clock.system(), ids,
                    guardSettings.approvalTimeout(), guardSettings.tenantApproverPrincipalId(),
                    guardSettings.approvalsEnabled());
            ToolGuardTokenRegistry tokenRegistry = guardSettings.enabled()
                    ? new ToolGuardTokenRegistry() : null;
            ToolGuardHttpServer guardServer = tokenRegistry == null
                    ? null : new ToolGuardHttpServer(toolGuardService, tokenRegistry);
            ToolGuardCredentials credentials = tokenRegistry == null
                    ? ToolGuardCredentials.NOOP : tokenRegistry;

            SessionKernelRegistry registry = new SessionKernelRegistry(
                    new DshRuntimeFactory(settings, locator, runtimeLookup, providers,
                            workspaceFiles, launcher, credentials),
                    Clock.system(), turnLedger);
            TurnService turns = new TurnService(registry, ids, Duration.ofMinutes(10));
            TurnGateway gateway = new TurnGateway(tenancy, turns, sessionService, registry);
            IdleRuntimeReaper reaper = new IdleRuntimeReaper(
                    registry, config.idleTimeout(), config.reapInterval(), Clock.system());

            PostgresDatabase healthDatabase = openedDatabase;
            BooleanSupplier storesHealthy = healthDatabase == null
                    ? () -> true
                    : () -> probe(healthDatabase);
            MossServer server = new MossServer(
                    tenancy, gateway, registry, reaper, storesHealthy, config.shutdownGrace(),
                    guardServer);
            return new MossAssembly(
                    config, server, registry, reaper, definitionStore, sessionService,
                    taskService, promptPreferencesService, notificationService,
                    attentionService, assignmentService, nodeConnections,
                    nodeRegistryService, nodePreferenceService, nodeDirectoryService,
                    confirmationService, localFileService, mainWakeupService,
                    nodeAssignmentService, localSessionService, serverHostWorkerFlow,
                    nodePolicy, attentionPolicyService,
                    resultPackService, workbenchEventService,
                    openedDatabase, toolGuardService, turnLedger, toolPermissions, webTurns,
                    portalAudit, workspaceFiles, launcher);
        } catch (RuntimeException | Error failure) {
            if (openedDatabase != null) {
                openedDatabase.close();
            }
            throw failure;
        }
    }

    public ServerHostWorkerFlow serverHostWorkerFlow() {
        return serverHostWorkerFlow;
    }

    public NodePolicy nodePolicy() {
        return nodePolicy;
    }

    public NodeConnectionHub nodeConnections() {
        return nodeConnections;
    }

    public NodeRegistryService nodeRegistryService() {
        return nodeRegistryService;
    }

    public NodePreferenceService nodePreferenceService() {
        return nodePreferenceService;
    }

    public NodeDirectoryService nodeDirectoryService() {
        return nodeDirectoryService;
    }

    public ConfirmationService confirmationService() {
        return confirmationService;
    }

    public LocalFileService localFileService() {
        return localFileService;
    }

    public MainWakeupService mainWakeupService() {
        return mainWakeupService;
    }

    public NodeAssignmentService nodeAssignmentService() {
        return nodeAssignmentService;
    }

    public LocalSessionService localSessionService() {
        return localSessionService;
    }

    public MossServer server() {
        return server;
    }

    /**
     * Host 启动前 provision Principal 的 Workspace，并返回 Principal 的 RuntimeLocation。
     *
     * <p>目录边界仍由 {@link PosixWorkspaceFiles} 决定。进程内每个 Principal 只
     * provision 一次：隔离模式下 provision 含递归 {@code chown}，不能每次页面
     * 请求都跑一遍。目录一旦建好，其祖先由 root/portal 所有，其他 UID 无法替换。
     */
    public RuntimeLocation provisionWorkspace(PrincipalContext identity) {
        java.nio.file.Path storageRoot = config.storageRoot();
        java.nio.file.Path root = storageRoot
                .resolve(identity.workspace().relativePath()).normalize();
        if (!root.startsWith(storageRoot)) {
            throw new IllegalStateException(
                    "Workspace 路径越界: " + identity.workspace().relativePath());
        }
        RuntimeLocation location = new RuntimeLocation(
                identity.tenant().tenantId(),
                identity.principal().principalId(),
                identity.workspace().workspaceId(),
                identity.principal().osUid(),
                root,
                root.resolve(Workspace.RUNTIME_DIR),
                root.resolve("sessions"),
                root.resolve("tmp"),
                root.resolve("home"),
                root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
        String key = location.tenantId() + "/" + location.principalId()
                + "/" + location.osUid();
        if (!provisioned.contains(key)) {
            synchronized (provisionLock) {
                if (!provisioned.contains(key)) {
                    workspaceFiles.provision(location);
                    provisioned.add(key);
                }
            }
        }
        return location;
    }

    /** 与 {@code DshRuntime} 相同的 launcher 选择；portal 的 Host 启动也必须用它。 */
    public DshProcessLauncher dshProcessLauncher() {
        return launcher;
    }

    public MossConfig config() {
        return config;
    }

    public ToolGuardService toolGuardService() {
        return toolGuardService;
    }

    public TurnLedger turnLedger() {
        return turnLedger;
    }

    public WebTurnStore webTurns() {
        return webTurns;
    }

    public PortalAuditService portalAudit() {
        return portalAudit;
    }

    /**
     * 本地 UAT / 运维显式授权：给固定 Principal 一个角色和一组工具。
     * 生产权限管理走独立单元，不通过 Web 启动参数长期授权。
     *
     * <p>每个工具按目录声明的风险授予：工作台写工具是 INTERNAL，只读工具是 READ。
     * 一律授 READ 会让 Tool Guard 开启时把这些工具全部拒绝。
     */
    public void grantWebTools(String tenantId, String principalId, List<String> tools) {
        toolPermissions.grantRole(tenantId, principalId, "web-uat");
        StaticToolCatalog catalog = StaticToolCatalog.baseline();
        for (String tool : tools) {
            String name = tool.trim();
            if (!name.isEmpty()) {
                ToolRisk risk = catalog.find(name)
                        .map(io.github.grandtheory.moss.application.toolguard.ToolDefinition::risk)
                        .orElse(ToolRisk.READ);
                toolPermissions.grantTool(tenantId, principalId, name, risk);
            }
        }
    }

    SessionKernelRegistry registry() {
        return registry;
    }

    IdleRuntimeReaper reaper() {
        return reaper;
    }

    /** 测试用：在宿主装配下写入/读取 Agent 默认配置。 */
    AgentDefinitionCatalog definitions() {
        return definitions;
    }

    public SessionService sessionService() {
        return sessionService;
    }

    public TaskService taskService() {
        return taskService;
    }

    public PromptPreferencesService promptPreferencesService() {
        return promptPreferencesService;
    }

    public NotificationService notificationService() {
        return notificationService;
    }

    public AttentionPolicyService attentionPolicyService() {
        return attentionPolicyService;
    }

    public AssignmentService assignmentService() {
        return assignmentService;
    }

    public AttentionService attentionService() {
        return attentionService;
    }

    public ResultPackService resultPackService() {
        return resultPackService;
    }

    public WorkbenchEventService workbenchEventService() {
        return workbenchEventService;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            server.close();
        } finally {
            if (database != null) {
                database.close();
            }
        }
    }

    private static boolean probe(PostgresDatabase database) {
        try {
            return database.connections().with(connection -> connection.isValid(2));
        } catch (RuntimeException failure) {
            return false;
        }
    }

    /**
     * 内置 Provider 目录：xiaomi、deepseek 与 moss/auto。默认命令下只接受这三个
     * provider id；{@code --dsh-command} 是测试/自定义注入，不消费 patch，保留任意
     * provider 的旧行为。
     */
    static ModelProviderCatalog providerCatalog(DshSettings settings) {
        String providerId = settings.provider();
        boolean customCommand = !settings.usesDefaultCommand();
        if (customCommand
                && !StaticModelProviderCatalog.XIAOMI_PROVIDER_ID.equals(providerId)
                && !StaticModelProviderCatalog.DEEPSEEK_PROVIDER_ID.equals(providerId)
                && !StaticModelProviderCatalog.AUTO_PROVIDER_ID.equals(providerId)) {
            return new StaticModelProviderCatalog(List.of(
                    StaticModelProviderCatalog.xiaomi(
                            providerId, settings.model(),
                            settings.resolvedApiKeyEnvName())));
        }
        if (!StaticModelProviderCatalog.XIAOMI_PROVIDER_ID.equals(providerId)
                && !StaticModelProviderCatalog.DEEPSEEK_PROVIDER_ID.equals(providerId)
                && !StaticModelProviderCatalog.AUTO_PROVIDER_ID.equals(providerId)) {
            throw new IllegalArgumentException(
                    "只内置 xiaomi / deepseek / moss（自动）Provider；--provider="
                            + providerId + " 不支持");
        }
        if (StaticModelProviderCatalog.AUTO_PROVIDER_ID.equals(providerId)
                && !StaticModelProviderCatalog.AUTO_MODEL_ID.equals(settings.model())) {
            throw new IllegalArgumentException(
                    "moss（自动）Provider 只支持 --model=auto；收到: " + settings.model());
        }
        String xiaomiModel = StaticModelProviderCatalog.XIAOMI_PROVIDER_ID.equals(providerId)
                ? settings.model() : "mimo-v2.6-flash";
        String xiaomiKey = StaticModelProviderCatalog.XIAOMI_PROVIDER_ID.equals(providerId)
                && settings.resolvedApiKeyEnvName() != null
                ? settings.resolvedApiKeyEnvName() : "XIAOMI_API_KEY";
        String deepseekModel = StaticModelProviderCatalog.DEEPSEEK_PROVIDER_ID.equals(providerId)
                ? settings.model() : "deepseek-flash";
        String deepseekKey = StaticModelProviderCatalog.DEEPSEEK_PROVIDER_ID.equals(providerId)
                && settings.resolvedApiKeyEnvName() != null
                ? settings.resolvedApiKeyEnvName() : "DEEPSEEK_API_KEY";
        return new StaticModelProviderCatalog(List.of(
                StaticModelProviderCatalog.xiaomi(
                        StaticModelProviderCatalog.XIAOMI_PROVIDER_ID,
                        xiaomiModel, xiaomiKey),
                StaticModelProviderCatalog.deepseek(
                        StaticModelProviderCatalog.DEEPSEEK_PROVIDER_ID,
                        deepseekModel, deepseekKey),
                StaticModelProviderCatalog.mossAuto(
                        StaticModelProviderCatalog.AUTO_PROVIDER_ID,
                        StaticModelProviderCatalog.AUTO_MODEL_ID)));
    }

    /** 隔离模式到 launcher 的唯一选择点；单测直接钉住，避免 required 静默退化成同 UID。 */
    static DshProcessLauncher launcher(boolean enforceIsolation) {
        return enforceIsolation ? new SetprivLauncher() : new SameUserLauncher();
    }

    static WorkspaceFiles workspaceFiles(
            java.nio.file.Path storageRoot, java.nio.file.Path sharedDshHome,
            boolean enforceIsolation) {
        return new PosixWorkspaceFiles(storageRoot, sharedDshHome, enforceIsolation);
    }
}
