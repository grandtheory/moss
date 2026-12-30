# 代码地图：框架写在哪里

> 结论：**框架不是 `adapters`。框架是 `domain` + `application`。**
> `adapters` 只是把外部系统接到框架上的插头；`harness` 负责把它们组装起来。

## 1. 四层职责

| 层 | 回答的问题 | 允许依赖 | 典型内容 |
|---|---|---|---|
| `domain` | 系统里有什么、什么规则永远成立 | 无 | Tenant、Principal、Workspace、Agent、Session、SessionScope、权限不变式 |
| `application` | 一次请求按什么顺序做、需要什么能力 | `domain`（日志门面 slf4j 除外） | 用例、端口、事务边界、策略编排 |
| `adapters` | 外部系统怎么被接进来 | `application`、`domain` | DSH 进程、PostgreSQL、飞书、文件系统 |
| `harness` | 怎么把真实适配器装成可运行系统 | 所有层 | composition root、CLI、契约测试 |

```text
core/domain（是什么）
   ↑
core/application（框架行为 + 端口）
   ↑
core/adapters（可替换实现）
   ↑
core/harness（组装/共享库）
   ↑ 依赖同版本 core 制品
services/portal（Web 入口，v10；v47 + Lattice SDK 1.2.0）        services/project-agent（v46，+ Lattice SDK 1.2.0）
services/agent-network（旧网络服务目录，不依赖 core）
```

依赖箭头指向内层；`application` 不知道 `adapters` 的存在。`core` 只保留共享库模块（domain/application/adapters/harness），不包含可部署入口；`core/portal` 已于 v46 整体迁出为 `services/portal`。两个服务都通过独立 POM 依赖同一版本的 core Maven 制品（`moss-harness`/`moss-application`/`moss-adapter-*`/`moss-domain`），构建时先把 core 安装到本地 Maven 仓库；最终各服务的可执行 jar 把 core jar 内嵌在 `BOOT-INF/lib/`，不需要单独部署 core。`services/project-agent` 另依赖 `cn.grandtheory:lattice-sdk:1.2.0` 的 `LatticeNode`，不依赖 portal 或 network service，也不含 core 源码/资源副本；`services/portal` 自 v47 起也在 `localagent` 包内依赖 `lattice-sdk:1.2.0`（`LatticeNode` 出站节点 + `LatticeClient` 只读 caller），不依赖 project-agent 或 network service，`core` 仍不依赖 SDK。core 内由 `ArchitectureTest` 守门，portal 内由 `PortalArchitectureTest`、project-agent 内由 `ProjectAgentArchitectureTest` 守门；详见 [ADR 0050](../decisions/0050-core-shared-kernel-and-two-services.md)。

## 2. 当前文件与规划

### 当前已实现（`domain/`）

```text
Tenant.java  TenantStatus.java
Principal.java  PrincipalKind.java  PrincipalStatus.java  PrincipalIdentity.java
Workspace.java  WorkspaceStatus.java
Agent.java  AgentKind.java  AgentStatus.java
Session.java  SessionScope.java  SessionStatus.java  SessionState.java
AgentDefinition.java  ModelProvider.java  ProviderModel.java  ModelSelection.java
Task.java  SessionRole.java
PromptPreferences.java  ResponseStyle.java  PromptLanguage.java  FormattingStyle.java
AttentionItem.java  AttentionPolicy.java  AttentionKinds.java  AttentionState.java
ResultPack.java  SessionEvent.java  SessionEventType.java  SessionEventSource.java
Assignment.java  AssignmentDelivery.java  AssignmentReport.java
AssignmentMode.java  AssignmentReportKind.java  AssignmentStage.java
NotificationDevice.java  NotificationPairing.java  NotificationEvent.java  NotificationDelivery.java
NotificationDeviceStatus.java  NotificationPairingStatus.java  NotificationEventKind.java
NotificationDeliveryState.java  NotificationTargetType.java
TenancyRules.java  TenancyAccessException.java  DomainChecks.java
```

`TaskStatus.java` / `AttentionKind.java` 已在 v16 删除；当前用 `AttentionKinds` 枚举内置 kind。

这里放**没有 IO 的模型和规则**：

- 一个 Principal 只有一个 Workspace；`Workspace.relativePathFor` 是路径的唯一定义，构造时校验；
- 渠道身份（provider + externalId）由 `PrincipalIdentity` 映射到 Principal，一个 Principal 可绑多个；agent Principal 必须有 owner；
- Session 的归属是 `(tenant, principal, workspace, agent)`；
- 停用的 Principal/Workspace/Agent 不能进入路由；
- `AgentDefinition` 只有默认模型与 persona；Provider 的 baseURL/密钥名/模型清单在全局 `ModelProvider`，Agent 只能选 id。

### 当前已实现（`application/`）

```text
PrincipalService.java         渠道身份 → Principal
WorkspaceService.java         Principal → Workspace（id 与路径确定性推导）
AgentCatalogService.java      Principal → 可用 Agent
SessionService.java           续跑 / 新会话 / end / markDormant / requireResumable
TenancyService.java           Tenant → Principal → Workspace → Agent → Session
TurnGateway.java              入口：身份 → 一轮 / stop / endSession
TurnService.java              一轮：鉴权 → Runtime → 终态
SessionKernelRegistry.java    sessionId → KernelRuntime（generation 失效、idle/stop）
SessionRuntimeLocator.java    会话 → Runtime 绝对路径（cwd / sessions / tmp / patch）
TenancyContext.java           已解析的完整归属链
AgentDefaults.java            没有定义行时的部署默认模型
AgentDefinitionService.java   Agent 默认模型/persona；无行回退、越权拒绝
ModelSelectionValidator.java  provider/model/effort 目录校验（应用层共用）
SessionModelService.java      Session 级模型选择：校验、持久化、失效
SessionAgentRuntimeLookup.java 启动前解析定义 + 生效选择 + Provider
IdentityAlreadyBoundException.java 身份已被其他 Principal 占用
TaskService.java              Task 创建 / 更新 / 归档与目录（无工作流状态）
PromptPreferencesService.java Principal 提示词偏好读取/保存；无行合成默认
PromptPreferencesDraft.java   偏好保存请求（枚举 + 五段文本）
AttentionService.java         待处理 inbox：投递、去重、列表、迁移、到期、审计
AttentionPolicyService.java   默认策略 + Principal 覆盖；producer 注册
ResultPackService.java        Worker 结果包（按 session 覆盖）
AssignmentService.java        Assignment 账本：幂等创建、投递/Report/取消事实、派生阶段、对账
AssignmentException.java      Assignment 领域错误码（NOT_FOUND/CONFLICT/INVALID/ACCESS_DENIED 等）
AssignmentStageProjector.java 从事实派生 Assignment 阶段（纯函数）
WorkbenchEventService.java    session_events 追加与去重
NotificationService.java      v35 设备配对/设备状态/完成事件入库、投递与 24h 清理
SessionStateProjector.java    独立读模型：七态状态判定与 counts（纯函数）

port/
  TenantStore.java  PrincipalStore.java  WorkspaceStore.java
  AgentCatalog.java  SessionStore.java
  AgentDefinitionCatalog.java   Agent 默认配置
  ModelProviderCatalog.java     构建期内置只读 Provider 目录
  SessionModelSelectionStore.java  Session 级模型选择
  TaskStore.java  AttentionStore.java  AttentionPolicyStore.java
  PromptPreferencesStore.java  偏好按 Principal 读取/保存
  AttentionQuery.java  ArchivedFilter.java
  ResultPackStore.java  SessionEventStore.java  AssignmentStore.java
  NotificationStore.java  NotificationDeliveryPort.java  v35 设备/事件/投递存储与在线投递端口
  TaskFiles.java                Task 目录与 files/
  AgentRuntimeConfig.java  AgentRuntimeLookup.java  启动 Runtime 的已解析配置
  KernelInvalidation.java       下一次 prompt 换新 Runtime
  KernelPort.java               提交/压缩/关闭/显式 stop
  KernelRuntime.java  KernelRuntimeFactory.java
  RuntimeLocationLookup.java  会话 → 绝对路径（含 osUid/私有 home/dshHome）
  WorkspaceFiles.java          每 Principal 的目录/权限 provision
  TransactionRunner.java       一次入口解析的事务边界
  TurnObserver.java  TurnResult.java  Usage.java
  Clock.java  IdGenerator.java  UidAllocator.java

toolguard/
  ToolGuardService.java         平台授权 + 跨 Principal/外部审批编排
  ToolCatalog.java  ToolDefinition.java  ToolScope.java  ToolRisk.java
  ToolPermissionStore.java  ToolGrant.java
  ToolGuardStore.java           授权只追加；审批可变、单次消费；派发只追加
  ToolRequest.java  ToolActor.java  ToolDecision.java  ToolAuthorization.java
  ToolAuthorizationDraft.java  ResourceRef.java  ResourceKind.java
  ToolApproval.java  ToolApprovalDraft.java  ApprovalState.java
  TurnLedger.java  ActiveTurn.java
  ApprovalPort.java             审批通知出口（C2a 为 NOOP）
  ToolResourceLookup.java       跨 Principal 资源存在性与 owner 校验
  ToolGuardCredentials.java  IssuedCredential.java
  WorkspacePathPolicy.java      相对路径 realpath 限制在 workspace 内
  ToolAuthorizer.java           授权端口
  ToolGuardException.java       稳定 E_* 原因
```

这里才是**框架真正“怎么跑”**的地方：

- `TurnService` 决定一轮的顺序；
- `SessionService` 决定续跑还是新会话；
- `ToolGuardService` 决定 allow/deny/ask：平台授权、路径预检、跨边界审批与审计；
- 端口是框架对外的能力清单，不暴露 JDBC/DSH/HTTP 类型。

### 当前已实现（`adapters/dsh`）

```text
DshSettings.java              版本、profile、provider、model、共享安装目录（profile 源）、超时、密钥变量名
DshRuntime.java               子进程 + 环境 + JSON-RPC 事件分发 + 关闭
JsonRpcConnection.java        换行分隔的 JSON-RPC 2.0
JsonRpcException.java         JSON-RPC 错误
JsonRpcTimeoutException.java  请求超时
TurnBridge.java               DSH 事件 → TurnResult
DshKernelRuntime.java         KernelRuntime 实现
DshRuntimeFactory.java        KernelRuntimeFactory 实现，provision、写 patch、起进程、等插件就绪
DshToolGuardPlugin.java       把 moss-tool-guard.mjs 安装到共享 baseHome/plugins（0444）
DshModelRouterPlugin.java     v40 把 web/src/moss-model-router.mjs（构建复制到 classpath）安装到共享 plugins（0444）
resources/dsh/moss-tool-guard.mjs  DSH tools/execute 适配器：authorize + dispatched + 就绪标记
DshSessionPatch.java          per-principal patch：Provider 目录（跳过 moss-auto 自动项）、默认模型、persona、插入 moss-model-router/moss-tool-guard
DshSessionPatchTest.java      同一模块的 patch 渲染与 YAML 转义单测
DshProcessLauncher.java       启动身份接口
SetprivLauncher.java          setpriv --reuid/--regid 切到 Principal UID；可选包一层 Host cgroup
HostCgroup.java               每 Principal UID 的 cgroup v2 内存限额（委派子树内 host-<uid>，按租约清理，fail-closed）
SameUserLauncher.java         显式 off 时保持当前 UID
Launchers.java                ProcessBuilder 的公共装配
```

### 当前已实现（`adapters/filesystem`）

```text
PosixWorkspaceFiles.java      755/700、chown、私有 HOME/TMPDIR/DSH_HOME、profile overlay
CordisPatchMerge.java         profile overlay cordis.patch.yml 按条目三方合并
OverlayDir.java               overlay 目录句柄内 NOFOLLOW 限长读写与原子替换
PosixTaskFiles.java           workspace/tasks/<id>/{files,sessions} 的 700 与 chown
```

### 当前已实现（`adapters/postgres`）

```text
PostgresSettings.java         连接参数（拒绝 URL 内嵌凭据，toString 掩码）
PostgresDatabase.java         HikariCP + Flyway migrate + close
PersistenceException.java     JDBC 实现的数据访问异常
JdbcConnections.java          thread-bound Connection
JdbcTransactions.java         TransactionRunner 实现
JdbcTenantStore.java / JdbcPrincipalStore.java / JdbcWorkspaceStore.java
JdbcAgentCatalog.java / JdbcSessionStore.java / JdbcUidAllocator.java
JdbcAgentDefinitionCatalog.java / JdbcSessionModelSelectionStore.java
JdbcTaskStore.java / JdbcAttentionStore.java / JdbcAttentionPolicyStore.java
JdbcPromptPreferencesStore.java  principal_prompt_preferences 读写
JdbcResultPackStore.java / JdbcSessionEventStore.java
JdbcAssignmentStore.java      assignments / assignment_deliveries / assignment_reports
JdbcNotificationStore.java    v35 notification_* 四表 JDBC 实现
JdbcToolPermissionStore.java  principal_roles / principal_tool_grants 读取
JdbcToolGuardStore.java       授权 + 审批同事务写入、单次派发
db/migration/V1__init.sql     六张表、约束、索引与 UID sequence
db/migration/V2__agent_config.sql  agent_definitions 与 session_model_selections
db/migration/V3__tool_guard.sql    principal_roles/grants + 授权/审批/派发事实
db/migration/V4__web_turn_audit.sql  web_turns 审计
db/migration/V5__adopt_dsh_sessions.sql  会话 source + 单开索引
db/migration/V6__portal_events.sql        门户审计事件
db/migration/V7__personal_workbench.sql   tasks / attention_items / result_packs / session_events 与 sessions 角色列
db/migration/V8__attention_inbox_and_task_metadata.sql  Task 去状态、Attention producer/payload、策略表、旧事项迁移
db/migration/V9__prompt_preferences_and_task_instructions.sql  Principal 偏好表 + tasks.instructions
db/migration/V10__task_description.sql  tasks.description + goal/acceptance 回填 + 长度约束
db/migration/V11__session_dormant.sql   sessions.status CHECK 扩到 DORMANT
db/migration/V12__android_notifications.sql  notification_pairings/devices/events/deliveries
db/migration/V13__assignments.sql  assignments 账本 + delivery/report 事实 + node_id 与事件归因列
db/migration/V14__session_title_and_read.sql  sessions.title + last_read_seq 非负 CHECK
```

### 当前已实现（v10 门户共享业务模块，仍在 `core`）

```text
application/audit/
  PortalEvent.java             登录/登出/Host 生命周期事件
  PortalEventType.java
  PortalAuditService.java      生成 id、写 PortalEventStore

application/port/
  PortalEventStore.java        append-only 审计端口

adapters/postgres/
  JdbcPortalEventStore.java    V6 portal_events

harness/
  DshWebHost.java              抽取自 MossWeb：安装 profile / 起 dsh web / 等 ready
  DshWebHostSettings.java
  HostEnvironment.java         子进程环境白名单与脱敏
  memory/InMemoryPortalEventStore.java
```

### 当前已实现（`services/portal`，v46 自 `core/portal` 迁出）

```text
services/portal/               v10 Web 入口（Spring Boot 可执行 jar，一个 JVM；依赖同版本 core 制品 + lattice-sdk 1.2.0）
  pom.xml                      独立 POM（Spring Boot parent 4.1.1），依赖 moss-harness/moss-application + cn.grandtheory:lattice-sdk:1.2.0（GitHub Packages id github）
  src/main/java/io/github/grandtheory/moss/portal/
    MossPortalApplication.java
    config/                    moss.portal.* 配置、MossAssembly 生命周期；LocalAgentProperties（moss.portal.local-agent，默认关闭/凭据不入仓）
    security/                  OAuth2 client、PKCE、token 校验、会话/刷新/登出；MossAuthenticationEntryPoint（本地 Agent BFF 401 JSON）
    host/                      HostManager、HostRuntime、ProxyTarget、HostLauncher、DshHostLauncher、DshCookieJar
    localagent/                v47 本地 Agent 只读集成：MainAgentNodeManager（每 Principal main@<id> 节点/管理员确保与凭据轮换，仅内存）、LocalAgentAuthorizer（PEER 有效边/状态/目标过滤）、ReadOnlyOperationService（5 op 白名单/调用/解包/审计，写拒绝）、LocalAgentService（BFF 投影，严格 read-through 不缓存）、LocalAgentSseService/LocalAgentEventNormalizer（SSE 代理/复检/字段白名单）、LocalAgentApiController/ExceptionHandler、LocalAgentAudit、SdkLocalAgentCaller/SdkMainAgentNode*；LocalAgentRuntimeConfig 装配
    web/                       PortalController（含 host-status）、ProxyController/Service、WS 桥；PortalOpenController、NotificationApiController、NotificationDeviceController、NotificationExceptionHandler、PortalNotificationDelivery（v35）
  src/main/resources/
    application.yml            moss.portal.* 既有配置键不变；v47 增加 moss.portal.local-agent.*（默认关闭/空占位）
    templates/portal/          Thymeleaf 页面与 fragments
    static/  templates 资源     静态资源/图标/manifest；行为与 v10 一致
```

门户相关的共享业务模块仍在 core：`application/audit`（PortalEvent/PortalAuditService）、`application/port/PortalEventStore`、`adapters/postgres/JdbcPortalEventStore`（V6）、`harness/DshWebHost`、`harness/HostEnvironment` 等；`services/portal` 只封装 Web/OIDC/Host/代理/页面/通知入口。

### 当前已实现（`services/project-agent`，v46）

```text
services/project-agent/       v46 本地 Project Agent 独立实例入口（Maven `moss-project-agent`，Spring Boot 可执行 jar，独立 POM，一个 JVM）
  pom.xml                      Spring Boot parent 4.1.1；依赖同版本 core 制品（moss-harness/moss-application/moss-domain）+ cn.grandtheory:lattice-sdk:1.2.0
  src/main/java/.../projectagent/
    ProjectAgentMain.java      解析 `--agent-*`/`--health-port` + MossConfig 并启动实例
    ProjectAgentRuntime.java   装配 core 的 MossAssembly、Attention 策略/TODO、事件发布、SessionTurnRunner、LatticeNode（SDK）、HealthServer；启动恢复与优雅关闭
    config/                    ProjectAgentConfig、SourceRefPolicy（sourceRef 可见性与默认只读集合）
    catalog/                   ProjectOperationCatalog（14 个 descriptor）、CatalogResponder（实现 SDK CatalogHandler）
    ops/                       ProjectAgentOperations（project/session/todo 与事件订阅）、CommandDispatcher（实现 SDK CommandHandler/beforeAck）、CommandErrors
    turns/                     SessionTurnRunner（ActiveTurn 投影/取消/产物扫描）、MossTurnExecutor、SessionRecovery
    events/                    EventRecorder、EventPublisher（实现 SDK EventReplayHandler；存储顺序/hold-release/重放经 LatticeNode.publish 统一发布）、EventProjector
    gateway/                   ProjectAgentProfile（构造 SDK AgentProfile/hello 字段）；旧自研 GatewayClient/JdkWebSocketTransport 已删除
    health/                    HealthServer（读取 LatticeNode 状态，127.0.0.1 `/healthz`）
    api/                       ApiViews、CursorCodec、OperationOutcome/OperationException/ErrorCodes、DeterministicIds、JsonSupport
```

`services/project-agent` 不再包含 core `domain`/`application`/`adapter`/`harness` 源码或 `src/main/resources` 副本：迁移 SQL 来自 `moss-adapter-postgres` jar、DSH 插件和 `moss-model-router.mjs` 来自 `moss-adapter-dsh` jar、`logback.xml`/`tool-catalog.json` 来自 `moss-harness` jar。若 Spring Boot 嵌套 jar 读取需要，可在打包插件对相关依赖使用 `<requiresUnpack>`（不复制资源回服务）。

### 规划中（尚未实现）

```text
application/port/
  AuditPort.java               跨入口统一 Turn 账本（规划；区别于已落地的 v14 `session_events` 产品事件）

harness/
  LeaseContractTest.java
```

### `adapters/` 的职责（已实现适配器同样适用）

不做业务决策：

- 不问“这个用户能不能用这个工具”——那是 application 的事；
- 不问“会话该不该切”——那是 application 的事；
- 只负责“怎么存、怎么起进程、怎么发请求”。

### `harness/`

```text
MossHarness.java               一次性 CLI：账号 → 归属链 → 一轮 DSH
MossServe.java                 长驻宿主：装配、信号、health 日志
MossWeb.java                   v9 Web 入口：Control + profile + stock DSH Host 生命周期
MossWebControl.java            回环 Control：runtime/session/turn/tool 授权与审计；v33 report-context 与 lastTurn 派生；v34 DORMANT 生命周期、session detail/overview state+counts、unresumable、stop clearQueue、派发/待处理审计事件；v35 完成事件通知钩子；v37 Assignment API、latestAssignment/nodeId 读面、stop 取消落账、事件归因与 Attention 关联
MossWebConfig.java             Web 入口参数（--web-* / --file-isolation）
MossAssembly.java              唯一组合根（CLI/serve/web 共用）
MossServer.java                在途计数、idle reaper、stop/end、优雅停机、health
MossConfig.java                CLI/serve/web 共用参数、时长解析、DB 预检
ToolGuardSettings.java         guard 开关、approvalsEnabled、审批超时、租户审批人
ToolGuardHttpServer.java       只绑回环的 /moss/tools/* 端点
ToolGuardTokenRegistry.java    每 Runtime 一个绑定身份的 token
StaticToolCatalog.java         构建期只读工具目录；baseline() 读 tool-catalog.json
resources/tool-catalog.json    60 个工具：42 个 DSH 实际工具 + 18 个 Moss 工作台工具，及 scope/risk/path 基线
StoreToolResourceLookup.java   用现有 stores 校验跨 Principal 资源
IdleRuntimeReaper.java         周期性调用 SessionKernelRegistry.reapIdle
UuidIdGenerator.java           生产 id
AtomicUidAllocator.java        进程内 UID 分配（无数据库时用；v4 用于文件隔离）
StaticModelProviderCatalog.java 构建期内置只读 Provider 目录（xiaomi / deepseek / moss/auto）
logback.xml                    生命周期日志输出到 stderr
memory/                        内存 stores（含 InMemoryPromptPreferencesStore / InMemoryNotificationStore / InMemoryAssignmentStore）与 ImmediateTransactions（开发/回退）

ArchitectureTest.java          依赖方向守门
HeadlessWalkingSkeletonTest.java
SessionKernelRegistryTest.java 注册表 stop/reap/generation 清理
IdleRuntimeReaperTest.java     idle 调度与禁用
MossServerTest.java            双 Principal、并发、idle、stop、close、health、guard 启停
MossServeTest.java             serve 健康日志格式
MossServeProcessTest.java     T5 进程级：真实 SIGTERM、退出码、stderr 收尾标记
MossConfigTest.java            参数默认值、时长解析、fail-closed
InMemoryPrincipalStoreTest.java 内存身份绑定的并发与冲突
TurnServiceFailureTest.java
TurnBridgeTest.java            DSH 事件映射（含 STOPPED）
DshTurnContractTest.java       脚本化 DSH 进程的端到端
DshEnvironmentTest.java        子进程环境白名单与密钥注入
AgentConfigurationTest.java    v5 T1/T3/T4/T5/T6：Provider 扩展、双 Principal、换模型、默认与校验
TestAgentRuntimes.java         测试用 Agent 配置与 Provider 目录
JsonRpcConnectionTest.java     换行帧、超时、EOF
SessionRuntimeLocatorTest.java 归属链 → 路径
DshRuntimeFactoryTest.java     patch 内容/mode、命令、profile/key 预检、osUid 与 provision 顺序、guard 凭据注入/撤销、插件安装
DshToolGuardPluginTest.java    插件资源安装、mode、幂等
ToolGuardPluginNodeTest.java   Node 可用时跑插件 allow/deny/超时/路径/digest 单测
ToolCatalogBaselineTest.java   60 工具目录（42 DSH + 18 Moss）与模型可见子集
core/application/src/test/.../SessionStateProjectorTest.java v34 七态判定与计数纯函数测试
src/test/js/moss-tool-guard.test.mjs  插件 Node 契约测试（node:test）
MossHarnessTest.java           CLI 退出码、隔离开关/warn、显式注入空环境、guard 需 serve
ToolGuardServiceTest.java      平台授权、路径、跨 Principal/外部审批、turn 绑定、审计失败/并发恢复
ToolGuardHttpServerTest.java   回环端点认证、session 绑定、状态码、关闭后拒绝
ToolGuardTokenRegistryTest.java token 签发前置条件、绑定与撤销
WorkspacePathPolicyTest.java   相对路径、越界与符号链接逃逸
TurnLedgerTest.java            单 session 单在途 turn
PostgresToolGuardStoreTest.java PG 授权/审批/派发事实与权限读取（无 Docker 时跳过）
PostgresSettingsTest.java      连接串凭据拒绝与 toString 脱敏
PosixWorkspaceFilesTest.java   布局、mode、幂等、路径逃逸、.env、overlay cordis.patch.yml 迁移/合并/权限
PosixTaskFilesTest.java        Task 目录层级、700、符号链接与未 provision
SetprivLauncherTest.java       UID 切换命令形状
HostCgroupTest.java            环境解析、fail-closed、限额写入、按 UID 租约清理、sh 入组
IsolationProbe.java            Linux root 隔离探针（跨 UID EACCES）
StoreContractTest.java         内存与 PG 共用的 store 契约
MemoryStoreContractTest.java   内存实现跑契约
PostgresMigrationTest.java     迁移、索引、幂等、租户 ensure
PostgresStoreContractTest.java PG 实现跑同一套契约
PostgresConcurrencyTest.java   并发首次进入、身份冲突
PostgresUidTest.java           UID 跨重启与重复拒绝
PostgresRestartRecoveryTest.java 两个组装根续上同一 Session
PostgresTestSupport.java       Testcontainers 共享容器
fake/FakeDshMain.java          脚本化 DSH 子进程
support/                       测试替身（clock / id / uid / fake runtime）
```

harness 负责把适配器装进服务并做契约测试；v6 起 `MossAssembly` 是 CLI/serve 共用的唯一组合根，v9 起 Web 也通过它装配，`MossServer` 提供在途计数、idle 回收、stop/endSession、健康与优雅停机。DSH 适配器已实现（v2 基础适配器在本机真实 DSH 跑通过一轮；v7 的 `DshToolGuardContractTest` 用真实 DSH 进程验证插件加载与 allow/deny，完整 `moss serve` + PG 审计仍待 PG 环境）；PG 适配器已实现（v3），没有数据库配置时回退内存 stores；文件系统适配器已实现（v4），Linux CI 用 `scripts/verify-file-isolation.sh` 验证跨 UID 拒绝。

### `web/`（v9 起，v14 扩展的 Node 运行时资产）

```text
web/src/install-profile.mjs   生成/更新 DSH moss-web profile（dsh-base + dsh-web-app）；依赖对齐 DSH 0.2.3-alpha.3，overrides 写在 pnpm-workspace.yaml 为 visualize 补 peer（pnpm 11+ 不读 package.json#pnpm）；从 dsh --dump-default-config 生成 preset-standard override：关 skill-filesystem 默认根，并给 compaction-basic 注入 moss/auto、deepseek/deepseek-flash、xiaomi/mimo-v2.6-flash 的 modelPolicies（保留预算与摘要上限见脚本内 COMPACTION_POLICY）；缺源/缺行/该行已有 config 时 fail-closed；v37 把共享 helper（moss-envelope.mjs / moss-assignment-client.mjs）随单文件插件复制；v40 复制 moss-model-router 单文件插件
web/src/moss-envelope.mjs     v37 Moss Agent Envelope v1 构造/序列化/解析 helper
web/src/moss-assignment-client.mjs v37 派发工具共享的 Assignment Control 客户端（create/dispatched/acked/failed/cancel/按 requestId 查询）
web/src/cordis.patch.yml      v40：MiMo + DeepSeek provider（Anthropic Messages 端点）、默认 moss/auto、禁用 stock DeepSeek、插入 moss-model-router 与 Moss 插件；tool-web 在子代理 preset 显式开 search
web/src/moss-model-router.mjs v40 自动路由插件：注册 moss/auto DSH LLM adapter（补齐 imageRequestPricing/imageRequestTarget 默认行为），按北京时间峰谷在 turn/start 冻结目标并委托 xiaomi/deepseek；跨目标剥离 replayState；缺 key 文案替换；CN_HOLIDAYS 写死 2026/2027
web/src/moss-web-search.mjs   DSH ctx.web 的 search provider（id `moss`，火山引擎）；返回来源，不生成答案；不 import DSH 内部包
web/src/moss-runtime-plugin.mjs  root session 采纳、agent/pre-step 授权、turn/end 审计、停止后用户插话接续、v33 mossMainDispatch 来源登记与子会话完成/失败回传唤醒、偏好/项目 Remote 与提示词缓存写回；v37 信封发送/REPORT 归属、重启后按 requestId 恢复 origin、事件归因与 Report 先落账
web/src/moss-tool-guard.mjs   tools/execute allow/deny、root session 归并、派发标记
web/src/moss-role-tools.mjs   角色工具面 + ctx.provide('mossRole') 角色信号
web/src/moss-session-prompt.mjs 提示词五层（公共/角色/固定事实/项目/个人）+ ctx.provide('mossPromptData') 缓存
web/src/moss-attention.mjs    待处理服务插件：ctx.provide('mossAttention')
web/src/moss-main-dispatch.mjs v34 独立插件：session_dispatch（plan/execute 方案级派发、进程内草稿 TTL、并发池、审计事件）；v37 execute 每目标创建 Assignment 并带信封派发
web/src/moss-pending-interactions.mjs v34 独立插件：mossPendingInteractions 桥 + attention_answer / attention_decide（原生确认）
web/src/moss-attention-hooks.mjs  原生提问适配（ask_user_question → ASK_QUESTION）；v34 接桥并透传 interactionId/questions、外部答案与原生先到先得
web/src/moss-attention-approvals.mjs 原生工具 / 沙箱审批适配（approval/request → TOOL_APPROVAL）；v34 接桥并跳过 attention_decide
web/src/moss-task-tools.mjs   task_* / session_spawn / result_* / attention_list、项目提示词与缓存写回；v33 spawn 派发来源登记；v37 spawn 前建 Assignment 与失败清理
web/src/moss-agent-tools.mjs  subagent_spawn / subagent_list / subagent_message / subagent_stop（只操作子代理）
web/src/moss-session-tools.mjs MAIN 的 session_overview / session_detail / session_continue / session_stop；Control 判定归属，DSH 执行 prompt/cancel/updateQueue；DORMANT 可续、clearQueue、v33 continue 派发来源登记；v37 continue 前建 Assignment 并带信封、stop 回传 clearedRequestIds
web/src/moss-skillmaster.mjs  固定事实层 SkillMaster 守则（官方五条，第二句补加载）；pre-step 给 DSH skill catalog 提醒补通道边界；Session 沙箱写权限；把 Principal key 写到 skillmaster/api.key 供 skmr wrapper
web/src/moss-skillmaster-cards/  按 bash 命令渲染 skmr search / invoke 卡片（client-capable package）
web/src/moss-skillmaster-panel/  侧栏 SkillMaster 控制台 iframe（client-capable package）
web/src/moss-workbench-client/  项目树 / 待处理界面 / 设置“偏好”分区 / v34 侧栏「全部 / 活跃 N」切换与活跃列表 / v35 通知深链打开 / v37 聊天流信封 ASSIGNMENT·REPORT block 展示（折叠、复制、产物预览）/ v47 本地 Project Agent 项目融合与只读项目/会话详情、SSE 事件（client-capable package）
web/src/moss-notifications-client/ v35 设置“通知”分区、配对/测试/解绑与 standalone presence 上报（client-capable package）
web/test/                     插件的 node:test 契约测试（假 Control）
```

`web/` 不 in-process 依赖 Java；它通过回环 HTTP + service token 调 `MossWebControl`。V1 的 `moss-session-controller.ts` / `moss-workspace-controller.ts` 已不被安装流程引用，待 v1 清理单元删除。

portal / Web Host 的 provider 路由以安装后的 `cordis.patch.yml` 为准；CLI / `moss serve` 的会话 patch 由 `StaticModelProviderCatalog` 渲染。两处必须同步，见 [ADR 0019](../decisions/0019-mimo-anthropic-messages-endpoint.md)；v40 的目录/自动路由决策见 [ADR 0040](../decisions/0040-model-provider-switch-and-auto-routing.md)。

## 3. 为什么把 `WorkspaceService` 拆开

旧代码里 `WorkspaceService` 同时做：

- 查 PG：这个 Session 属于哪个 Principal；
- 拼路径：`tenants/t_default/principals/p_A`；
- 建目录、写 patch、`chmod/chown`。

这会让“框架策略”和“文件系统适配器”粘在一起。新 core 拆成：

| 关注点 | 层 | 例子 |
|---|---|---|
| Session 归属、Workspace 策略 | `application` | `WorkspaceService` |
| 目录创建、权限、UID provision | `adapters/filesystem` | `WorkspaceFiles` |
| sessions patch 与子进程启动 | `adapters/dsh` | `DshRuntimeFactory` |
| PG 查询 | `adapters/postgres` | `JdbcSessionStore` |

这样换 NAS、换容器挂载、换 UID 方案时，不需要改应用层策略。

## 4. 端口与适配器对照

| 端口（application） | 状态 | 适配器 | 替换场景 |
|---|---|---|---|
| `KernelPort` / `KernelRuntime` / `KernelRuntimeFactory` | 已有 | `adapters/dsh`；未来 `adapters/sandbox` | 本机 DSH → 共享沙箱 |
| `TenantStore` / `PrincipalStore` / `WorkspaceStore` / `AgentCatalog` | 已有；PG 已实现 | `adapters/postgres` | 单库 → 分库/远程管理面 |
| `SessionStore` | 已有；PG 已实现 | `adapters/postgres` | 内部会话元数据迁移 |
| `AgentDefinitionCatalog` | 已有（v5）；PG 已实现 | `adapters/postgres` | Agent 默认配置存储 |
| `SessionModelSelectionStore` | 已有（v5）；PG 已实现 | `adapters/postgres` | Session 模型选择 |
| `ModelProviderCatalog` | 已有（v5） | `harness.StaticModelProviderCatalog` | 构建期内置只读目录（新增需发版）→ 未来管理面 |
| `AgentRuntimeLookup` / `KernelInvalidation` | 已有（v5） | `SessionAgentRuntimeLookup` / `SessionKernelRegistry` | 换模型重启 |
| `TransactionRunner` | 已有 | `JdbcTransactions` / `ImmediateTransactions` | 事务边界 |
| `WorkspaceFiles` | 已有；v4 实现 | `adapters/filesystem` | 本地目录 → NAS/容器挂载 |
| `ToolAuthorizer` / `ToolPermissionStore` / `ToolGuardStore` / `TurnLedger` | 已有（C2a） | `ToolGuardService`；PG `JdbcTool*`；内存 `InMemory*` | 授权/审批/审计事实与 turn 绑定 |
| `ApprovalPort` | 已有（C2a，NOOP） | 未来 `adapters/feishu` | 飞书审批卡（C2b） |
| `ToolGuardCredentials` | 已有（C2a） | `ToolGuardTokenRegistry` | 每 Runtime token 签发/撤销 |
| `AuditPort` | 规划 | 规划：`adapters/postgres` | 跨入口统一 Turn 账本（非工具审计；不是 v14 的 `session_events`） |

## 5. SubAgent 将来放在哪

SubAgent 不是新的 core 层，而是 `application` 里的运行期角色：

```text
application/SubAgentService.java
domain/SubAgentRun.java
```

- `AgentDefinition`（v5 已有）描述默认模型与 persona；skills、工具白名单在后续单元补；
- `SubAgentRun` 描述一次派生的生命周期；
- 权限是父 Principal 的子集，不新建 Principal/Workspace；
- 具体的 Agent 定义放 `moss-agents` 仓库，不放 core。

## 6. 为什么目录看起来这么深

```text
application/src/main/java/io/github/grandtheory/moss/application/port/
```

这是两件事叠在一起：

1. **Maven 标准目录**：`src/main/java`；
2. **Java 包命名空间**：`io.github.grandtheory.moss`。

它们不是六个架构层。真正的架构层只有：

```text
domain / application / adapters / harness
```

为了减少视觉层级，`application` 下默认只保留 `port/` 一个子包；service 类直接放在 `application` 根，不再多套一层 `service/`。C2a 起 `application/toolguard/` 是一个有意保留的内聚子包：工具治理的端口、策略与状态机共同演进，拆到 `port/` 和根目录会打散同一事实。VS Code 可以打开 `Explorer: Compact Folders` 把中间目录折叠成一行。

## 7. 加代码前的检查

1. 这段逻辑有没有 IO？有 → 不要放 `domain`/`application`，放 `adapters`。
2. 这段逻辑是不是业务规则/顺序？是 → 放 `application`，不要放 controller/adapter。
3. 这段逻辑是不是“永远成立”的模型约束？是 → 放 `domain`。
4. 这段代码需要 JDBC/进程/HTTP 类型吗？需要 → 端口定义在 `application`，实现放 `adapters`。
5. 这段代码在组装依赖吗？是 → 放 `harness`。
## v48 本地节点代码落点

- `core/domain`、`core/application`：Node/Confirmation/MainWakeup、`LocalSessionService`、`LocalFileService`、`ProjectDirRules`、`Session.archivedAt`。
- `core/adapters/postgres`：`JdbcNode*`/`JdbcConfirmation*`/`JdbcMainWakeup*`、`V15__nodes.sql`、`V16__session_title_not_blank.sql`、`V17__unify_session_title.sql`。
- `core/adapters/worker`：`ServerHostWorkerFlow` / `LocalNodeWorkerFlow`（继承 `core/application.WorkerFlow`，共享 Worker 创建/派发/turn/报告写入，节点特有步骤走钩子）。
- `core/harness`：`NodeConnectionHub` 命名帧流、`MossAssembly`、`MossWebControl` 本地会话路由。
- `services/portal`：`node/NodeGateway*`；`web/NodeApiController`、`LocalSessionApiController`、`LocalFileApiController`。
- `node-agent/`：`moss node`、`dsh-host.mjs`、`dsh-rpc.mjs`（单 mux）、`file-rpc.mjs`、账本/outbox、Bridge。
- `web/src/moss-local-session-client/`：单前端 adapter、节点栏与不可用状态页；`web/src/moss-workbench-client/`：节点设置/新建项目/确认卡片/本地会话管理。
- 旧 v38 iframe/embed/独立 origin/前端资源隧道方案不在本仓。
