# v44 · Project Agent 技术设计

> 状态：**设计已确认（2026-12-26，所有者确认 C3），实现已完成（2026-12-26）**。需求：[prd.md](prd.md) · 权威接口契约：[outbound-api-contract.md](outbound-api-contract.md) · 测试方案：[test-plan.md](test-plan.md) · 架构背景：[code-map](../../architecture/code-map.md) / [overview](../../architecture/overview.md) · 相关决议：[ADR 0044](../../decisions/0044-network-routing-vs-endpoint-authorization.md) / [0045](../../decisions/0045-gateway-contract-and-async-command-semantics.md) / [0046](../../decisions/0046-agent-discovery-protocol.md) / [0047](../../decisions/0047-project-agent-instance-boundary.md)
>
> 本文件说明「怎么做」；线上帧结构、14 个 operation 的输入输出/错误/幂等/事件语义以 [outbound-api-contract.md](outbound-api-contract.md) 为权威，实现不得在代码里偷偷改形状。新增决策已落到 ADR 0047（见该文件）。实现兼容说明：v43 网络层把 `hello.capabilities` 写入 `AgentInstance.capabilitySummary`，因此实例在 `hello` 同时发送同一份摘要到 `capabilities` 与 `capabilitySummary`。

## 1. 架构

### 1.1 模块位置与边界

新增 **`core/project-agent`**（Maven artifact `moss-project-agent`），作为 `core/pom.xml` 反应堆的新模块，包名 `io.github.grandtheory.moss.projectagent`。理由：

- Project Agent 必须复用 `domain`/`application`/`adapters`/`harness` 与 DSH runtime，属于外层消费者，和 `core/portal` 同一层级；
- 放进 `core/pom.xml` 后 `mvn -B -ntp -f core/pom.xml verify` 自动构建与测试，CI 已有该命令；
- 不进入 `services/agent-network`（网络层不依赖 `core`，红线 1），不新建第二套构建；
- 独立可执行 jar（`spring-boot-maven-plugin` repackage，`mainClass=io.github.grandtheory.moss.projectagent.ProjectAgentMain`），只出站 WSS，不监听公网端口；健康端点可选绑定 `127.0.0.1`。

`core/project-agent/pom.xml` 依赖：`moss-harness`、`tools.jackson.core:jackson-databind`（`tools.jackson` 显式声明便于审计）；测试依赖：`junit-jupiter`、`assertj-core`、`archunit-junit5`、`testcontainers`（PostgreSQL 集成测试）。真实 WSS 握手测试使用测试源内自研 `ProjectAgentRealWebSocketTest.RawWsServer`（不引入 Spring WebSocket 依赖）；可控假 DSH 由测试源内的 `ProjectAgentFakeDshMain` 提供。

依赖方向（新增 `ProjectAgentArchitectureTest`）：`projectagent → harness/application/domain/adapters`；`domain/application/adapters/harness/portal` 不得依赖 `projectagent`。沿用 `core/harness/src/test/java/io/github/grandtheory/moss/arch/ArchitectureTest.java` 与 `PortalArchitectureTest` 的 ArchUnit 规则，并确认 `io.github.grandtheory.moss.(*)..` 无环。

### 1.2 组件与数据流

```text
ProjectAgentMain
  └─ ProjectAgentConfig（解析 --agent-* + 委托 MossConfig.parse）
  └─ ProjectAgentRuntime
       ├─ MossAssembly.open(mossConfig) / server().start()
       ├─ identity = server().resolve(tenantId, provider, account, displayName)
       │            （复用 TenancyService.resolve / PrincipalContext；workspace 由 provisionWorkspace 建好）
       ├─ ProjectOperationCatalog / CatalogResponder ◄── SourceRefPolicy
       ├─ ProjectAgentOperations ──► TaskService / SessionService / AttentionService / AttentionPolicyService
       │        │                       / WorkbenchEventService / SessionTurnRunner
       │        └─ CommandDispatcher ──► ack / result / error（按契约）
       ├─ SessionTurnRunner ──► MossServer.submitSession(...) / stopSession(...)
       │        └─ SessionTurnRunner（含 ActiveTurn 内部投影/tool 摘要/turn 终态/产物扫描）
       │             └─ EventRecorder ──► SessionEventStore（append-only）
       │                                               └─► EventPublisher（Gateway event 帧 + 重放/重连补发）
       ├─ GatewayClient ──► JdkWebSocketTransport（java.net.http.WebSocket，出站 WSS）
       │        ├─ hello / heartbeat / 重连 / epoch
       │        ├─ catalog.request → CatalogResponder
       │        ├─ command → CommandDispatcher
       │        ├─ subscribe/unsubscribe → EventPublisher
       │        └─ event_ack → EventPublisher
       └─ HealthServer（可选，127.0.0.1:<port>/healthz，JDK HttpServer）
```

- **L0/L1** 由 `ProjectAgentConfig` 必填的 `description`/`instructions` 进入 `GatewayClient` 的 `hello`；不在代码中内置通用项目默认值。
- **L2**：`CatalogResponder` 只做 `SourceRefPolicy` 过滤与固定顺序输出；网络层 `/help` 的摘要投影/单 op 展开仍由 `services/agent-network` 完成。
- **L3**：`CommandDispatcher` 统一处理 ack/result/error/idempotency/deadline，具体 operation 由 `ProjectAgentOperations` 调核心服务实现。
- **事件**：先持久化 `SessionEvent` 再发布 Gateway `event`；`EventPublisher` 负责每流 `sequence` 严格递增、`event_ack` 与 `subscribe(sinceSeq)` 重放。

### 1.3 对现有 `core` 的增量改动（已确认共享面 + 最小追加）

实现按「只增不改既有语义」执行，以下文件/符号是真实落点：

| 文件（现有/新增） | 改动 | 说明 |
|---|---|---|
| `core/pom.xml` | 新增 `<module>project-agent</module>`（及必要时 dependencyManagement `moss-project-agent`） | 反应堆纳入新模块 |
| `core/domain/src/main/java/io/github/grandtheory/moss/domain/Session.java` | record 增加 `String title`、`long lastReadSeq`；保留旧签名构造器（默认 `null`/`0`）；`withStatus`/`asMain`/`asWorker` 保留新字段；新增 `withTitle`/`withLastReadSeq` | 标题与已读游标唯一事实来源；`title` 空白→`null`、≤200 code point；`lastReadSeq>=0` |
| `core/adapters/postgres/src/main/resources/db/migration/V14__session_title_and_read.sql` | `ALTER TABLE sessions ADD COLUMN title TEXT; ADD COLUMN last_read_seq BIGINT NOT NULL DEFAULT 0;` + 非负 CHECK `sessions_last_read_seq_non_negative`（必加） | 加法迁移，不新增表；旧行 `title NULL / last_read_seq 0` |
| `core/application/src/main/java/io/github/grandtheory/moss/application/port/SessionStore.java` | 新增 `void updateTitle(String sessionId, String title)`、`void updateLastReadSeq(String sessionId, long lastReadSeq)` | 不改 `save`/`touch` 覆盖语义 |
| `core/adapters/postgres/src/main/java/io/github/grandtheory/moss/adapter/postgres/JdbcSessionStore.java` | `COLUMNS`/`find`/`map` 增加 `title`、`last_read_seq`；实现两个更新方法；`save` 写入新列但冲突更新保持既有行为 | `updateTitle` 仅更新 `title`，`updateLastReadSeq` 仅更新 `last_read_seq`（`WHERE session_id=?`） |
| `core/harness/src/main/java/io/github/grandtheory/moss/harness/memory/InMemorySessionStore.java` | 映射新字段；实现两个更新方法；`findOrCreate` 默认 `null`/`0` | 契约测试与无库模式一致 |
| `core/application/src/main/java/io/github/grandtheory/moss/application/SessionService.java` | 新增 `Session rename(String sessionId, String title)`、`Session markRead(String sessionId, long lastReadSeq)`（单调，不回落） | 调 `SessionStore` 更新并重读；不存在由调用方先校验或抛 `IllegalStateException` |
| `core/domain/src/main/java/io/github/grandtheory/moss/domain/SessionEventType.java` | 追加 `MESSAGE_APPENDED`、`SESSION_TITLE_CHANGED`、`SESSION_READ_MARKED`、`TOOL_CALLED`、`TOOL_RESULT`、`ARTIFACT_CREATED` | 复用 `session_events`；无新表/列 |
| `core/application/src/main/java/io/github/grandtheory/moss/application/port/SessionEventStore.java` | 新增 `Optional<SessionEvent> findByEventId(String eventId)`、`long latestSeq(String sessionId)`、`default void appendAll(List<SessionEvent>)`（默认逐条 append；JDBC 覆盖为事务批量 + 同 session 事务级 advisory lock，内存覆盖为 synchronized 批量） | 幂等/游标读取；message.append 受理事件原子落库，同 session 并发写提交顺序不与 seq 顺序反转 |
| `core/application/src/main/java/io/github/grandtheory/moss/application/AttentionService.java` | 新增 `setEventListener(Consumer<SessionEvent>)`（事务提交后回调本事务追加的 `ATTENTION_*` 事件）与 `peek(principal, attentionId)`（只读、不触发到期扫描） | Project Agent 注册 listener 使 `todo.expired`/审批事件实时投影；EventProjector 用 `peek` 避免投影副作用（外部进程写入仍经 subscribe 重放） |
| `core/adapters/postgres/src/main/java/io/github/grandtheory/moss/adapter/postgres/JdbcSessionEventStore.java`、`core/harness/src/main/java/io/github/grandtheory/moss/harness/memory/InMemorySessionEventStore.java` | 实现三个方法（`findByEventId`、`latestSeq` 的 `COALESCE(MAX(seq),0)`、`appendAll` 事务批量）；JDBC `append`/`appendAll` 在同一事务内先取 `pg_advisory_xact_lock(hashtextextended(sessionId,0))` | 保留 `ON CONFLICT(event_id) DO NOTHING` 幂等；锁仅串行化同 session 的 seq 分配/提交顺序，避免小 seq 尚未提交时大 seq 先可见 |
| `core/application/src/main/java/io/github/grandtheory/moss/application/WorkbenchEventService.java` | 转发 `append`、新增 `findByEventId`、`latestSeq`（以及 `listAfter`/`latestOfType` 既有） | Project Agent 通过它对事件表读写 |
| `core/application/src/main/java/io/github/grandtheory/moss/application/TenancyService.java`、`core/harness/.../MossServer.java` | 新增 `TenancyContext enterSession(...)` 与 `PrincipalContext requireLiveIdentity(PrincipalContext)`（`MossServer.requireLiveIdentity` 透传）；`ProjectAgentOperations` 每次 operation 前调用，停用 Tenant/Principal/Workspace/Agent 后拒绝 | 供任意项目会话运行 turn 及非 turn 操作前重查归属链；不改 `enter`/`enterAs` |
| `core/application/src/main/java/io/github/grandtheory/moss/application/TurnService.java`、`TurnGateway.java`、`MossServer.java`、`project-agent/.../TurnExecutor.java`、`MossTurnExecutor.java` | 新增 `run(..., BooleanSupplier cancelled)` 重载；在 `kernel.prompt` 之前检查 `cancelled`，为 true 直接抛 `TurnExecutionException("turn cancelled before start")` 不启动 Runtime；既有重载委托为 `cancelled=null` | 命令受理超时/中断/持久化失败后避免幽灵轮次；不改既有提交语义 |
| `core/application/src/main/java/io/github/grandtheory/moss/application/TurnGateway.java` | 新增 `TurnResult submitSession(String tenantId, String principalId, String sessionId, String text, Consumer<TurnEvent> events, Runnable onAccepted)`：`tenancy.enterSession` → `turns.run(...)` | 不改变 `submit`/`stop` |
| `core/harness/src/main/java/io/github/grandtheory/moss/harness/MossServer.java` | 新增 `TurnResult submitSession(String tenantId, String principalId, String sessionId, String text, Consumer<TurnEvent> events, Runnable onAccepted)`，套用 `enterFlight/exitFlight`；`stopSession(String)` 既有 | 会话级提交入口；复用在途计数与停机 |
| `core/application/src/main/java/io/github/grandtheory/moss/application/port/AttentionStore.java`、`AttentionService.java`、`JdbcAttentionStore.java`、`InMemoryAttentionStore.java` | 新增抽象 `listPage(tenantId, principalId, query, beforeCreatedAt, beforeId)`（JDBC 下推条件 `created_at < ? OR (created_at = ? AND attention_id > ?)`，内存实现同语义；Service 提供 `listPage(principal, query, beforeCreatedAt, beforeId)`；不提供先 `list(limit)` 再过滤的错误默认实现） | 支撑 `todo.list` 稳定游标；无 schema 改动（见开放问题 Q2） |
| `core/adapters/postgres` 迁移/契约测试 | `PostgresMigrationTest` 增加 `sessions.title`、`sessions.last_read_seq` 断言；`StoreContractTest` 增加 title/readSeq 更新、事件 `findByEventId`/`latestSeq`/`appendAll` 契约；`PostgresConcurrencyTest` 验证同 session advisory lock 阻塞；`InMemorySessionStore.save` 保留既有 `title`/`lastReadSeq` 与 JDBC 一致 | 跟随共享面同步 |

不新增业务表；不在 `services/agent-network` 改协议；`core/portal` 既有行为与接口保持兼容（`Session` 旧构造器/旧字段语义不变；旧 sessions 行读取为 `title=null, lastReadSeq=0`）。

### 1.4 线程、状态与一致性

- **线程模型**：Gateway 读写用 JDK `HttpClient` 虚拟线程/回调；`GatewayClient` 用单线程调度器发心跳/重连；每个 `session.message.append` 开一个虚拟线程等待 `TurnService` 受理并阻塞到下轮完成；`EventPublisher` 以事件存储为唯一顺序来源，每 stream 用 `ReentrantLock sendLock` 串行读取/发送、用 `lock` 只保护状态字段；`onEvent`/`release` 在 `sendLock` 空闲时同步 drain，回放或慢发送占用时改为单个合并的虚拟线程异步 drain worker（不阻塞 DSH 读线程/TurnBridge/`session.cancel`/Attention 监听器/事件生产者，也不丢 worker 边界到达的事件）；`event_ack`/`unsubscribe` 只取状态锁；按 seq 升序发送，跳过投影异常事件但仍推进位点（`projectSafely`），并发写入即使发布调用乱序也不漏发；`onConnected` 在虚拟线程执行，不阻塞 Gateway 读线程；`CommandDispatcher` 的同步 operation 在虚拟线程执行，避免阻塞 WebSocket 读线程。
- **实例内状态**（不入库，重启可恢复）：
  - `SessionTurnRunner`: `ConcurrentHashMap<String, ActiveTurn>`（sessionId → 当前轮 turnId/requestId/messageId/commandId/correlationId/缓冲事件/完成 Future）；`pendingAppends`（`(sessionId,requestId)` → 同一 ACK 结果）防止并发重复提交。
  - `EventPublisher`: 每 stream `lock`（状态）、`sendLock`（发送串行化）、`baselineSeq`（可随 subscribe 游标调低）、`ackedSeq`、当前连接 `sentSeq`、`inFlightSeq`（发送中位点，允许对应 `event_ack`）、`replayPending`（重启/历史流等待 subscribe 游标）、`heldEventIds`（message.append 在 result 前暂缓两个受理事件）、`Map<String, AtomicBoolean> subscriptions` 回放取消标记，`drainPending`/`drainWorker` 合并异步 drain；`GatewayClient` 在启动回放线程前 `prepareSubscription`，`unsubscribe` 只置位已有取消标记（不存在则不残留条目），回放线程在 `finally` 清理。
  - `CommandDispatcher`: `shuttingDown` 标志、`activeCommands` 计数（关闭宽限等待）；`ProjectAgentOperations`: 每 session 锁串行 rename/markRead。
  - `GatewayClient`: 当前 `connectionId/epoch`、心跳时间、重连 backoff；新 epoch 使旧 epoch 的发送/回调全部失效（generation 计数）；`connect()` 与 `close()` 在同一生命周期锁内，避免 close 后迟到 connect 留下悬挂 socket。
- **一致性**：同一 session 的 rename/markRead 用 session 级锁串行，`markRead` 存储层用 `GREATEST`/max 单调推进；`message.append` 的 `MESSAGE_APPENDED`+`TURN_STARTED` 由 `appendAll` 在同一事务（PostgreSQL 同 session advisory xact lock）原子批量落库，并在 result 通过 `hold/release` 前暂缓发布；所有事件先写 `SessionEventStore`（唯一约束 eventId 幂等）再由 EventPublisher 按序读取发送；重启通过 `session_events` 恢复幂等记录与未收口轮次。`ProjectAgentOperations` 每次 operation 先由 `identityGuard` 重查 Tenant/Principal/Workspace/Agent 激活状态（停用返回 `E_FORBIDDEN`）；`session.rename`/`markRead` 的元数据更新与事件追写目前分两个事务，进程在两者之间崩溃可能缺事件，由后续实现收敛（已知限制）。

## 2. 数据模型

### 2.1 `sessions` 加法列（V14）

| 列 | 类型 | 默认 | 语义 |
|---|---|---|---|
| `title` | text，可空 | `NULL` | 会话标题；`session.create` 可选设置、`session.rename` 修改；空白归一为 `NULL`；≤200 code point |
| `last_read_seq` | bigint not null | `0` | 已读游标（`SessionEvent.seq` 基数）；只增不减 |

- 既有索引/约束不变（`sessions_one_open_main`、`sessions_one_open_entry`、`sessions_task_idx` 等）；不新增表/索引。
- `Session` 域记录的规范构造器新增 `title`/`lastReadSeq`，保留：
  - 4 参旧构造器（`sessionId, scope, status, lastActiveAt`）→ `title=null,lastReadSeq=0`；
  - 8 参旧构造器（含 role/task/parent/label）→ `title=null,lastReadSeq=0`；
  - 9 参构造器（含 `nodeId`）→ `title=null,lastReadSeq=0`（现有 `new Session(..., nodeId)` 调用点不用改）。
- 新规范构造器参数顺序建议 `(sessionId, scope, status, lastActiveAt, role, taskId, parentSessionId, subagentLabel, nodeId, title, lastReadSeq)`；所有 `with*` 原样保留 `title`/`lastReadSeq`。

### 2.2 事件存储与事件映射

- 复用 `session_events` 表；`SessionEvent.seq`（BIGSERIAL 全局序）直接作为该 session 事件流的 `sequence`（按 session 过滤后严格递增，允许间隔）；`SessionEvent.eventId` 作为 `eventId`（幂等）。
- 新增 `SessionEventType` 值及 wire 映射（与契约 §5.2 一致）：

| SessionEventType | wire `type` | payload（存库 JSON 内层） |
|---|---|---|
| `WORKER_CREATED` | `session.created` | `{projectId,title?,role}` |
| `SESSION_TITLE_CHANGED` | `session.title.changed` | `{title,previousTitle?}` |
| `SESSION_READ_MARKED` | `session.read` | `{lastReadSequence}` |
| `SESSION_ENDED` | `session.ended` | `{reason?}` |
| `SESSION_DISPOSED` | `session.disposed` | `{reason}` |
| `MESSAGE_APPENDED` | `message.appended` | `{messageId,requestId,turnId,text}` |
| `TURN_STARTED` | `turn.started` | `{turnId,requestId,messageId}` |
| `TURN_ENDED` | `turn.ended` | `{turnId,requestId?,messageId?,status,finalText,finalTextTruncated,error?,usage:{inputTokens,outputTokens}}` |
| `TOOL_CALLED` | `tool.called` | `{turnId,callId?,toolName?}` |
| `TOOL_RESULT` | `tool.result` | `{turnId,callId?,toolName?,status,preview?}` |
| `ARTIFACT_CREATED` | `artifact.created` | `{turnId?,path}` |
| `ATTENTION_CREATED/RESOLVED/CANCELLED/EXPIRED` | `todo.created/resolved/cancelled/expired`（payload `producer=moss.project-agent`、`kind=TODO`）；`approval.requested/resolved/cancelled`（审批类 kind） | 存库仍为 Attention 既有最小 payload；投影时按 producer/kind 分类，todo 载荷补 `{todo: TodoView}` |

- **关联字段**：Project Agent 追加事件时，把可选 `commandId`/`correlationId` 放在 `session_events.payload` 的保留键（`commandId`/`correlationId`）里；`EventProjector` 拆分：放入 Gateway `event` 帧顶层 `commandId`/`correlationId`，内层 `payload` 只保留契约字段（不把保留键泄露到内层）。旧事件无保留键则帧顶层省略。
- **事件信封**：`EventProjector` 输出 `payload={eventId,sessionId,sequence,type,occurredAt,payload}`；对旧 portal/DSH 插件写入的 `TURN_STARTED`/`TURN_ENDED` 做归一化（`status` 缺失时从 `reason.kind` 推导，`finalText` 兼容 `lastAssistantMessage`/`finalText`，`error` 兼容 `reason.error.message`/`reason.message`），保证跨来源数据可投影。
- **Attention 事件**：`todo.*` 操作经 `AttentionService` 写入的 `ATTENTION_*` 行由 projector 按 producer=`moss.project-agent`/kind=`TODO` 映射为 `todo.*`；审批类 Attention 行映射为 `approval.*`；其余 producer/kind 不发布到 Gateway 流。`todo` 的 `TodoView` 通过 `AttentionService.peek(principal, attentionId)` 在投影时补齐（只读，不触发到期扫描）；历史回放显示事项当前视图（事件最小事实不变，完整历史状态由后续事件序列表达）。
- **不逐 token 落库**：仅 `TurnEvent` 的 `tool/call`、`tool/result` 与终态被投影；raw `turn/start` 不重复投影（`turn.started` 由受理路径写入）；`assistant/message` 文本只进入 `turn.ended.finalText`；DSH JSONL 仍是正文。
- **MESSAGE_APPENDED 幂等 ID**：`eventId = "msg_" + hex(sha256(sessionId + "\u0000" + requestId)).substring(0,32)`；执行前用 `SessionEventStore.findByEventId` 查：存在且 `payload.requestId` 匹配、`payload.text` 相同 → 返回原通知信封（同 turnId/messageId）；text 不同 → `E_CONFLICT`。
- **重启丢轮次恢复**：启动时对当前 Principal 的每个 session（`findMain` + 各 Task `listByTask`）比较 `latestOfType(TURN_STARTED)` 与 `latestOfType(TURN_ENDED)` 的 `seq`；若 started 存在且比 ended 新，追加 `TURN_ENDED`（eventId=`"evt_turn_interrupted_" + sha256(sessionId + ":" + started.eventId()).substring(0,24)`，`status=INTERRUPTED`、`error="project agent restarted"`）；新进程对该流标记 replayPending，等待 Gateway subscribe 游标后从存储按序重放（不自动越过历史发送更高 seq）。

### 2.3 内存状态与限制

- 命令结果缓存：`CommandDispatcher` 按 `commandId` 保留最近结果（LinkedHashMap LRU，上限 1024 或 10 分钟，取先到者）。
- 活跃轮次：每 session 最多 1 个；内存 `ActiveTurn` 存事件缓冲与完成状态；重启由 §2.2 恢复事件对账。
- 事件发送：每流窗口最多 10,000 条由 Gateway 控制；目标侧不截断历史，按游标重放；单次命令/事件帧保持 <256KiB（见契约长度限制）。
- 配置/密钥：只在内存与受保护文件/环境变量；不写日志、不落库、不进仓库。

## 3. 接口与实现

### 3.1 配置与启动（`ProjectAgentConfig` / `ProjectAgentMain`）

- `ProjectAgentConfig.parse(String[] args, Map<String,String> env)`：仿照 `MossWebConfig`（`core/harness/src/main/java/io/github/grandtheory/moss/harness/MossWebConfig.java`）先摘出 `--agent-*`/`--health-port` 选项，其余参数原样交给 `MossConfig.parse`；要求 `moss.accountId()` 非空（Principal externalId，配合 `--account-provider` 解析 Principal）。
- 实例选项（env 同时支持，优先级 CLI > env）：

| 选项 | env | 必填 | 校验/默认 |
|---|---|---|---|
| `--agent-id` | `MOSS_PROJECT_AGENT_ID` | 是 | `[A-Za-z0-9_.@-]+`，≤128 |
| `--agent-network-ws-url` | `MOSS_AGENT_NETWORK_WS_URL` | 是 | `ws://` 或 `wss://`；生产必须 `wss://`（测试允许 `ws://` loopback） |
| `--agent-token-file` | `MOSS_PROJECT_AGENT_TOKEN_FILE` 或 `MOSS_PROJECT_AGENT_TOKEN` | 是 | 读取后 trim 非空；文件需普通文件且 POSIX 权限不向 group/other 开放（600）；非 POSIX 跳过权限检查；值不打印；禁止命令行直接传 token |
| `--agent-description` | `MOSS_PROJECT_AGENT_DESCRIPTION` | 是 | 非空，≤1024 code point |
| `--agent-instructions-file` / `--agent-instructions` | `MOSS_PROJECT_AGENT_INSTRUCTIONS_FILE` / `MOSS_PROJECT_AGENT_INSTRUCTIONS` | 是 | 非空，UTF-8 ≤32 KiB |
| `--agent-runtime-ref` | `MOSS_PROJECT_AGENT_RUNTIME_REF` | 否 | 默认 `project-agent:<hostname>` |
| `--agent-display-name` | `MOSS_PROJECT_AGENT_DISPLAY_NAME` | 否 | 默认 `Project Agent · <principalId>`（principalId 启动后可知，`hello` 用解析值） |
| `--agent-allowed-source-refs` | `MOSS_PROJECT_AGENT_ALLOWED_SOURCE_REFS` | 否 | 逗号分隔精确值或 `*`；空=无 allow |
| `--agent-default-operations` | `MOSS_PROJECT_AGENT_DEFAULT_OPERATIONS` | 否 | 逗号分隔；默认 5 个只读；含未知 op 启动失败 |
| `--health-port` | `MOSS_PROJECT_AGENT_HEALTH_PORT` | 否 | 未设=禁用；`0`=随机绑定 127.0.0.1；`1..65535`=固定 |

- 启动顺序（`ProjectAgentRuntime.start()`）：
  1. `ProjectAgentConfig.parse` + `SourceRefPolicy.parse`（失败即退出，不打印密钥）。
  2. `MossAssembly.open(config.moss())` → `assembly.server().start()`。
  3. `PrincipalContext identity = assembly.server().resolve(tenantId, provider, accountId, "Project Agent")`；`assembly.provisionWorkspace(identity)`；记录 `tenantId/principalId/workspaceId/agentId`。
  4. `assembly.attentionPolicyService().register(identity.principal(), "moss.project-agent", List.of(new AttentionPolicy("moss.project-agent","TODO",true,null,null)))`（`AttentionPolicy` 见 `core/domain/.../AttentionPolicy.java`）。
  5. `ensureMain(identity)`：`sessionService.findMain` 为空则 `sessionService.adoptRoot(new SessionScope(...), idGen.next("s_"), now)`（`SessionService.adoptRoot` 既有，单 Principal 唯一 MAIN）。
  6. `SessionRecovery.recoverDanglingTurns(...)` 追加中断事件。
  7. 启动 `HealthServer`（如配置）、`EventPublisher`、`GatewayClient.connect()`。
- 关闭顺序（`close()`）：标记 shuttingDown（健康 DOWN、catalog 不可用）→ `CommandDispatcher.beginShutdown()` 拒绝新 command → 等待在途 command 宽限期（复用 `MossConfig.shutdownGrace`，即 `--shutdown-grace`）→ `assembly.server().close(grace)`（在途 DSH 轮次收口/强杀）→ `SessionTurnRunner.awaitIdle(grace)` 等待终态/产物落库与事件发送（此时 Gateway 仍连接）→ `gatewayClient.close()`（发送 `RUNTIME_STOPPED`，不再重连）→ `assembly.close()` → 停健康服务；终态写库失败时重启由 `SessionRecovery` 补 `INTERRUPTED`。

### 3.2 Gateway 客户端（`GatewayClient` / `GatewayTransport`）

- 生产传输 `JdkWebSocketTransport`：`java.net.http.HttpClient.newWebSocketBuilder().header("Authorization","Bearer "+token).buildAsync(uri, listener)`；只发文本帧，JSON 用 Jackson 3（`tools.jackson.databind.JsonMapper`）。测试用 `GatewayTransport` 假实现（内存帧对）验证状态机，另加一个嵌入式 WebSocket 假 Gateway 集成测试验证真实握手/帧编码。
- 状态机：`DISCONNECTED → CONNECTING → HANDSHAKE → ESTABLISHED`。
  - 连接成功后发 `hello`（字段按契约 §1.2；`listed` 不发送）；收到 `hello.ack` 后保存 `connectionId/epoch/heartbeatIntervalMs/heartbeatTimeoutMs`，启动心跳调度，重置重连 backoff，并在虚拟线程调用 `EventPublisher.onConnected()` 从存储按序补发/等待 Gateway subscribe 游标重放（不阻塞 Gateway 读线程）。
  - 握手超时（默认 10s，构造参数可注入）：发出 `hello` 后未收到 `hello.ack` → 关闭并重连。
  - `heartbeat` 定时发送；`heartbeat.ack` 仅在 `connectionId/epoch` 匹配当前连接时更新最近 ack 时间；超过 `heartbeatTimeoutMs` 未 ack → 主动关闭并重连。
  - 收到 `catalog.request` → `CatalogResponder.respond(frame)` → 发送 `catalog.response`（只回应当前 `connectionId/epoch`）。
  - 收到 `command` → 缺少/非法 `connectionId/epoch` 先返回 `error(E_VALIDATION)`；存在但与当前不一致返回 `error(E_CONFLICT)` 不执行；一致后交 `CommandDispatcher`。
  - 收到 `subscribe` → 先 `EventPublisher.prepareSubscription` 再启动虚拟线程重放；`unsubscribe` → 置取消标记；`event_ack` → `EventPublisher.onEventAck`（仅接受已发送/发送中且与事件存储匹配的 eventId+sequence；异常记录日志不打断读线程）。
  - 收到 `error` → 记录 code/message（含 correlationId/commandId）；不把协议错误当业务结果；不重试非幂等业务。
  - 发送异常/关闭：按 close code 处理（`4401`/`4400`/`4409`（SUPERSEDED，已有新连接替换本连接）停止重连并 fail-fast 记录，标记 fatal、不自动退出进程，健康端点仍 200 且 `gatewayConnected:false`；`4408`/`1013`/`1011`/网络错误走指数退避 `1s→2s→…→30s` 带抖动）。重连拿到新 epoch 后所有旧连接的回调/发送被 `generation` 过滤丢弃。
- 帧收发：发送 `synchronized` 单连接串行写；出站文本帧长度校验 <256KiB；命令帧 `commandId`/`correlationId` 超过 256 字符返回 `E_VALIDATION`，`hello.ack` 的 `connectionId` 超过 256 字符或为空按非法握手断开；入站分片按 UTF-8 字节累计超过 256KiB 立即 abort 并触发错误回调（重新连接），不无限缓存；写失败触发关闭+重连；`command` 的 `ack`/`result` 由 dispatcher 通过 `GatewaySender.sendFrame` 发送，事件经 `GatewayClient.sendEvent` 发送。`subscribe` 回放异常在虚拟线程边界捕获并记录，不让订阅线程静默死亡。

### 3.3 Catalog 与 `sourceRef` 策略

- `SourceRefPolicy` 不可变对象：`allowAll`、`Set<String> allowedSourceRefs`、`Set<String> defaultOperations`、`List<String> allOperations`（14 个固定顺序）。
  - `visibleOperations(String sourceRef)`: `sourceRef` 非空白且 (`allowAll` 或 `allowedSourceRefs.contains(sourceRef)`) → 全部 14；否则 `defaultOperations`。
  - `isKnown(String op)`、`canInvoke(sourceRef, op)`：先判 known（未知→`E_UNSUPPORTED`），再判 visible（隐藏→`E_FORBIDDEN`）。
  - 配置校验：`defaultOperations` 必须是 catalog 子集（否则启动失败）；`allowedSourceRefs` 空=空集合（不是 `*`）。
- `idempotent` 为 v43 要求的布尔值（读操作/rename/markRead/cancel/events.subscribe/message.append 为 `true`；create/todo.create/todo.update 为 `false`，其中 message.append 的 `requestId` 幂等与 todo.create 的 `dedupeKey` 去重在 descriptions/semantics 中说明，不写进布尔字段）。
- `ProjectOperationCatalog`: 静态构建 14 个 `OperationDescriptor`（本项目自有 record/Map，不依赖 `services/agent-network` 类），包含契约 §4 的 `description`、`inputSchema`、`outputSchema`、`sideEffect`、`requiredActions`、`idempotent`、`timeoutMs`、`errors`、`examples`、`metadata`；顺序固定为 `project.list, project.get, project.create, session.list, session.get, session.create, session.message.append, session.rename, session.markRead, session.cancel, session.events.subscribe, todo.list, todo.create, todo.update`。
- `CatalogResponder.respond(Map<String,Object> frame)`: 读 `catalog.request.sourceRef`（缺失→`null`）；`sourceRef` 只取顶层，忽略 `headers`；返回 `catalog.response{requestId,connectionId,epoch,operations=[...]}`；空集合返回 `operations:[]`。`CatalogResponder` 自身不吞异常；`GatewayClient` 捕获其异常后返回带 `E_UNAVAILABLE` 的 `catalog.response`。

### 3.4 命令分发（`CommandDispatcher`）

1. 帧预检：`type="command"`，`commandId/connectionId/epoch/operation/args` 类型校验；`args` 必须 JSON object；失败 → `error` 帧 `E_VALIDATION`。
2. `connectionId/epoch` 当前匹配校验；失败 → `error` 帧 `E_CONFLICT`。
3. 读顶层 `sourceRef`（不读 headers/args 自报来源）。
4. `commandId` 去重：先做 operation 策略检查；命中已完成结果且 `(operation, sourceRef)` 一致 → 先重查 `identityGuard`，仍可用则直接重发原 `result`（不再 ack），身份已停用返回 `E_FORBIDDEN`；不一致 → ack 后返回 `E_CONFLICT`（策略不可见时 `E_FORBIDDEN`），不泄露其他来源结果；进行中且同来源同 operation → 重发 `ack`，否则按上述冲突处理。
5. 发送 `ack{accepted:true}`（除帧级错误外所有命令都 ack）。
6. `operation` 策略检查（`E_UNSUPPORTED`/`E_FORBIDDEN`）→ `deadlineAt` 检查（过期→`E_TIMEOUT` 不执行）→ `ProjectAgentOperations` 内 args schema/资源校验（`E_VALIDATION`，错误字段在 message/details）。
7. 调用 `ProjectAgentOperations.invoke(operation, args, CommandContext{sourceRef, commandId, correlationId, deadlineAt})`：
   - 抛 `OperationException(code,message,retryable,details)` → 发失败 `result`（帧顶层 `error{code,message}` + `result` 对象 `{accepted:false,error{code,message,retryable,details}}`，即 `result.error`）。
   - 正常返回 `OperationOutcome`（`payload` + 可选 `afterResult`）：发成功 `result{accepted:true,result:<payload>,correlationId?}`；若完整帧 UTF-8 超过 256KiB，则改发 `E_VALIDATION`（`retryable:false`，message 提示减小 limit/过滤条件）并缓存该失败结果，不静默丢弃。对 `session.message.append`，返回前已等待内核受理，`afterResult` 在 result 发出后释放暂缓事件并触发 `ActiveTurn.activate()`（见 §3.5）。
8. 记录 `commandId→result` 缓存（LRU 1024/10m；条目绑定 `operation`+`sourceRef`）；`correlationId` 原样回显（帧/`result` 包内）。

错误映射（`CommandErrors`）：领域/应用异常映射到契约 §6 的稳定码，未知异常统一 `E_INTERNAL`（日志保留 cause，响应不带堆栈/绝对路径）；`KernelSubmissionException`/`TurnExecutionException`/`PersistenceException` → `E_UNAVAILABLE`（`retryable:true`）；`TenancyAccessException` 中含 `Session` 且已结束/不存在/归属不匹配分别映射 `E_SESSION_ENDED`/`E_SESSION_NOT_FOUND`，其余归属链停用映射 `E_FORBIDDEN`；`IllegalStateException` 含 “already in progress” → `E_SESSION_BUSY`；`IllegalArgumentException` → `E_VALIDATION`。

### 3.5 Operation 实现（`ProjectAgentOperations` / `SessionTurnRunner`）

统一命名与映射（详细 schema 以契约为准）：

- **项目**
  - `project.list`: `archived` 严格接受 `all|hide|only`（区分大小写；缺失视为 `all`；其他值含空串返回 `E_VALIDATION`），再调 `TaskService.list(tenant, principal, filter)`；内存按 `(updatedAt desc, taskId asc)` 排序，过滤游标后取 `limit`；`CursorCodec` 编码 `<scope>\n<instant>\n<id>`（Base64URL 无 padding；scope 含 operation 与归一化 archived 过滤，跨 scope 解码返回 `E_VALIDATION`）。
  - `project.get`: `TaskService.find(projectId)` + 归属校验（`tenantId/principalId`）→ `ProjectView`；否则 `E_PROJECT_NOT_FOUND`。
  - `project.create`: 校验 title/description/instructions；`TaskService.create(principal, workspace, title, description, instructions)`（内部 `PosixTaskFiles` 创建 `tasks/<id>` 目录）。
- **会话**
  - `session.list`: 汇集 `SessionService.findMain` + 对 `TaskService.list(..., ArchivedFilter.ALL)` 每项 `SessionService.listByTask`；可选 `projectId` 过滤（先校验项目归属）；按 `(lastActiveAt desc, sessionId asc)` 排序；游标 `<scope>\n<instant>\n<id>`（scope 含 `session.list|projectId`，跨过滤条件返回 `E_VALIDATION`）。
  - `session.get`: `SessionService.find(sessionId)` + scope 匹配（tenant/principal/workspace/agent 与实例 identity 一致）→ `SessionView`。
  - `session.create`: 校验 project（存在/归属/未归档）；`ensureMain`；`SessionScope scope = new SessionScope(tenant, principal, workspace, agent)`；`SessionService.adoptWorker(scope, idGen.next("s_"), projectId, main.sessionId(), null, now)`；若有 title 调 `SessionService.rename`；返回事件写入前计算出的快照 `SessionView`（`lastEventSequence=0`、`unread=false`），随后追写 `WORKER_CREATED`（事件帧可在 command result 之前发出）（内部存储 payload `{projectId,title,role:"WORKER",sessionId}`，`sessionId` 仅内部字段、投影时剥离，eventId=`evt-worker-created-` + `sha256(projectId:sessionId)` 前 24 位，经 `EventRecorder` 发布，关联 commandId/correlationId）。
  - `session.rename`: 读旧 `Session`；校验 scope；`SessionService.rename(sessionId, title)`；title 变化时追写 `SESSION_TITLE_CHANGED{title,previousTitle}` 并发布。
  - `session.markRead`: 在 session 锁内遍历/定位忽略 `SESSION_READ_MARKED` 簿记事件后的 `latestNonReadSeq`（不单独读取 `latestEventSeq`）；`target` 始终 clamp 到 `latestNonReadSeq`（无论省略还是显式 `upToSequence`，都不把 `session.read` 簿记事件自身计入上界）：`upToSequence == null` 时 `target=max(current, latestNonReadSeq)`，否则 `target=max(current, min(upTo, latestNonReadSeq))`；`target>current` 时 `SessionService.markRead`（存储层 `GREATEST`/max 单调）并在实际推进时追写 `SESSION_READ_MARKED{lastReadSequence: updated.lastReadSeq()}`，重复调用无事件；`SessionView.unread` 由投影时计算「最近非 `SESSION_READ_MARKED` 事件 seq > lastReadSeq」。
  - `session.cancel`: 找 `SessionTurnRunner.activeTurnId(sessionId)`/活动轮次；无或已终态 → `{accepted:true,cancelled:false,activeTurnId:null}`；有且未终态 → 标记 cancelReason 并 `stopSession(sessionId)`，失败且未自然结束抛 `E_UNAVAILABLE`；成功则等待终态写入（短超时 2s），终态为 `STOPPED` 时返回 `cancelled:true,activeTurnId`；若竞态自然 `FINISHED` 或轮次失败（无 result 但有 failure）返回 `cancelled:false`。
  - `session.events.subscribe`: `SessionService.find` + scope 校验；读 `latestSeq`；返回 `streamId="session:"+sessionId, sessionId, sinceSequence, latestSequence, replayable:true`；不负责建立 SSE。
  - `session.message.append`: 见下。
- **待办**（固定 producer `moss.project-agent`、kind `TODO`）
  - `todo.list`: 先校验 projectId/sessionId 归属（若提供）；`AttentionService.listPage(principal, new AttentionQuery(state, "moss.project-agent", "TODO", projectId, sessionId, limit), beforeCreatedAt, beforeId)`（`state` 默认 OPEN；`all` → `state=null`）；游标 `<scope>\n<instant>\n<id>`（scope 含 `todo.list|state|projectId|sessionId`，跨过滤条件返回 `E_VALIDATION`）。
  - `todo.create`: 校验参数（复用 `AttentionEnvelope` 与额外 JSON/长度校验）；`AttentionService.emit(principal, new AttentionEnvelope(1, "moss.project-agent", "TODO", title, body, projectId, sessionId, actionsJson, dismissible, dedupeKey, expiresAt, payloadJson, null))`；提交后事件已由 `AttentionService` listener 实时投影，`publishAttentionEventsQuietly` 仅作兼容重试发布且异常只记日志，不把已提交 todo 报错；返回 `TodoView`（`eventId` 等由 `AttentionService` 写入 ATTENTION_CREATED；EventProjector 投影为 `todo.created`）。
  - `todo.update`: `AttentionService.get(principal, todoId)` 校验 producer/kind（否则 `E_TODO_NOT_FOUND`）；非 OPEN → `E_TODO_NOT_OPEN`；`AttentionService.transition(principal, todoId, to, sourceRefOrUnknown, reason)`；提交后事件实时投影，兼容重试发布异常只记日志；返回 `TodoView`。

**`session.message.append` 与轮次执行（`SessionTurnRunner` 内部投影 + `EventProjector`）**

1. `SessionTurnRunner.append(sessionId, message, requestId, ctx)`：
   - 校验会话存在/scope，项目存在未归档，状态非 ENDED；检查 `pendingAppends` 同 `(sessionId,requestId)` -> 返回同一受理结果（即使原轮次仍在途）或 `E_CONFLICT`；检查 `events.findByEventId(msgEventId)` 历史幂等（同 §2.2）；存在即返回原 `turnId/messageId`。
   - 检查无在途轮次（`activeTurns`），否则 `E_SESSION_BUSY`。
   - 生成 `turnId=turn_<sha256(sessionId:requestId:nanoTime) 前 20 hex>`、`messageId=msg_<sha256(turnId:sessionId) 前 20 hex>`；`pendingAppends` 保存 `{message, acceptedFuture}`，并发同 key 先比较 message，不同直接 `E_CONFLICT`；登记 `ActiveTurn`（缓冲事件，acceptedFuture）；在虚拟线程调用 `MossServer.submitSession(..., active::onRawEvent, active::markAccepted, active::isAbandoned)`，取消检查在 kernel prompt 前执行。
   - 等待 `accepted`（受 `deadlineAt` 与启动超时限制）：`onAccepted` 被调用后，先用 `EventRecorder.hold` 暂缓两个事件，再用 `appendDeferredBatch` 原子批量写入 `MESSAGE_APPENDED`（payload 含 text/requestId/turnId/messageId + 关联字段）与 `TURN_STARTED`（payload `{turnId,requestId,messageId}` + 关联字段），返回 `OperationOutcome`（缓冲原始 `TurnEvent` 在内部 `ActiveTurn`）。若批量写库失败：释放 hold、abandon、停止内核，若轮次虚拟线程已完成则立即移除 `activeTurns`（`turnDone` 标记防止快完成+持久化失败残留占用），清理 pending，返回 `E_UNAVAILABLE`。若 `submitSession` 在受理前抛异常 → 清理 pending，按错误映射抛 `OperationException`（含 `E_SESSION_BUSY`/`E_UNAVAILABLE`）。受理超时/中断时先 `abandon` + `stopSession`，若轮次线程已完成则立即清理 `activeTurns`，否则由轮次线程 `finally`（`turnDone`）在确认不再 submit 后移除；若 `markAccepted` 在 abandon 后到达则不再置 accepted，且仅当该 `ActiveTurn` 仍是当前轮次时才停止 Runtime，避免迟到轮次变成幽灵或误停后续轮次。`cancel` 在检查与停止内核之间设置 `cancelInProgress` 并暂缓移除 `activeTurns`，阻止新轮次在 `stop` 返回前启动后被陈旧 stop 误杀；stop 失败时清理 cancelReason，取消收尾后统一移除已完成条目；并发重复 `cancel` 不会重复 `executor.stop` 或覆盖 cancelReason，后到调用等待首个取消收口并复用其 `cancelled/activeTurnId` 结论。
   - 受理事件批量落库成功后，处理器发送 accepted `result` 并执行 `afterResult`：`recorder.release` 释放两个事件（各自异常仅记录日志，不阻止另一个释放/激活；EventPublisher 从流基线按 seq 升序读取发送），`finally` 中调用内部 `ActiveTurn.activate()`；快速完成的轮次在 `activate()` 前也不从 `activeTurns` 移除，避免 result 发出前启动第二个轮次。`ActiveTurn.drain()` 按序处理缓冲/live 原始事件（忽略 raw `turn/start`，因为已写 TURN_STARTED；`tool/call` → `TOOL_CALLED`；`tool/result` → `TOOL_RESULT`；其余忽略；单条投影异常记录日志不终止轮次），`TurnResult` 到达时（`onFinished`）写 `TURN_ENDED`（状态直接把 `TurnResult.Status` 名映射；`finalText` UTF-8 ≤32KiB 截断并设 `finalTextTruncated`；`error`/`usage`）；若会话属于项目，再 best-effort 扫描 `tasks/<projectId>/files/`（按相对路径排序取前 200 个文件，逐个检查事件表尚无该 session+path 的 `ARTIFACT_CREATED` 即写，相对路径、防符号链接越界）；最后在 `finally` 标记 `terminalDone`，非 `cancelInProgress` 时移除 `activeTurns`，并移除 `pendingAppends`（`awaitIdle` 因此在产物写入后才返回）。
   - `TurnEvent` 回调线程：`TurnService` 的事件消费者只把原始事件放入 `ActiveTurn` 队列并同步触发 `drain()`（没有独立事件线程）；`activate` 后由回调/轮次线程顺序写库+发帧。
   - 如果 DSH 启动/提交后、`onAccepted` 前抛异常：不写事件、不占幂等记录；返回 `E_UNAVAILABLE`。
   - 若 `TurnService.await` 超时/中断/异常（已受理后）：`onFailure` 进入 `drain` 写 `TURN_ENDED(FAILED, error)` 并清理 `activeTurns/pendingAppends`；终态写库失败最多重试 3 次（间隔 50ms），仍失败则记录日志并在本次运行放弃（清回 `terminalWritten=false`），重启由 `SessionRecovery` 依据 `TURN_STARTED` 无 `TURN_ENDED` 补 `INTERRUPTED`。

### 3.6 事件发布与恢复（`EventRecorder` / `EventPublisher` / `EventProjector`）

- `EventRecorder.append(sessionId, taskId, type, payload, commandId, correlationId[, explicitEventId])`：先 `publisher.prepare(sessionId)` 记录流基线，把关联字段并入 payload JSON，`events.appendAll([...])`/`events.append`（append-only 幂等），`events.findByEventId(eventId)` 取实际 seq；非延迟路径再 `publisher.onEvent(stored)`。`appendDeferredBatch` 支持事务批量，配套 `hold(sessionId, eventId)`/`release(sessionId, eventId)`。
- `EventPublisher`：
  - 每 stream 维护 `lock`、`sendLock`、`baselineSeq`（首次写入前记录的流基线）、`ackedSeq`、当前连接 `sentSeq`、`inFlightSeq`、`heldEventIds`、`replayPending`。
  - `prepare(sessionId)` 在首次写入前设置 `baselineSeq=latestSeq(sessionId)`；`hold/release` 在 result 前暂缓/放行受理事件，drain 遇到被 hold 的事件即停止（不越过它发送更大 seq）。
  - `onEvent(SessionEvent)`: 仅对可发布且 `sessionAllowed` 的会话触发 drain（投影/发布不跨 Principal）；未知流通过 `events.listAfter(sessionId,0,1)` 判断该会话是否已有更早历史：无历史（含新会话首条 Attention 事件）按基线 0 实时发送，有历史则进入 `replayPending` 等待 subscribe 游标；并发首条事件竞争时，仅当到达事件确实是该会话最早事件才解除 `replayPending`；drain 在 `sendLock` 内从 `events.listAfter(sessionId, sentSeq, 200)` 按 seq 升序读取并发送，发送成功后推进 sentSeq；projector 返回 empty 的内部事件只推进 sentSeq 不发送；`sendBounded` 按与 `GatewayClient.sendEvent` 一致的完整 JSON 帧（含 commandId/correlationId 的 JSON 转义膨胀与 256 字符 connectionId 最坏转义上界）检查，超限事件记录日志后跳过并推进位点（不永久卡住流）。并发写入/发布乱序时仍按存储顺序发送、不丢更小 seq。
  - 新进程/已有历史流：`prepare` 发现 `latestSeq>0` 或 `onEvent` 为未知流创建状态且基线>0 时置 `replayPending=true`，自动 drain 暂不发送；收到 Gateway `subscribe(sinceSeq)` 时以该游标（可低于 baselineSeq）作为起点重放，同时把 `baselineSeq` 调低到 `min(baselineSeq, min(sinceSeq, latestSeq))`，随后切回实时发送。这样重启后孤儿 `TURN_STARTED` 等未确认旧事件不会被恢复事件的更高 seq 越过，重放中途断线重连也不会跳过较低 seq。
  - 新 epoch `onConnected`: 非 replayPending 流重置 `sentSeq = max(ackedSeq, baselineSeq)`，从存储重发本进程未确认事件；跨进程重启的未确认事件由 Gateway subscribe(sinceSeq)/回放补齐；重复发送在 Gateway 窗口内按 eventId 幂等。
  - `subscribe(subscriptionId, streamId, sinceSeq)`：解析 sessionId、校验 `sessionAllowed`（不存在/隐藏会话忽略）；调用方 `sinceSeq` 先 clamp 到 `min(max(0,sinceSeq), latestSeq)`；非 replayPending 流从 `max(effectiveSince, sentSeq)` 读取 `listAfter` 分批发事件并遵守 hold；replayPending 流以 `effectiveSince` 为起点按游标重放（见上）；空重放/已追平后把 `sentSeq` 推进到 `max(sentSeq, min(start, latestSeq))`，避免后续从 0 重放历史或超大游标吞掉后续事件；`unsubscribe` 取消该订阅未完成的重放（`prepareSubscription` 提前登记 + 取消标记保留到回放线程清理；实时事件仍由 stream 级 drain 发送以维持 Gateway 回放缓冲）；回放结束/取消后清理 subscription 记录。
  - 事件发送严格按 `sequence` 升序；同一 stream 串行；真实发送失败保留 sentSeq 不丢待发事件；重连后补发；`event_ack` 只接受已发送/发送中且与事件存储 `(sessionId, seq)` 匹配的确认；`AttentionService` 事件经提交后 listener 进入同一个 `EventPublisher.onEvent`。
- `EventProjector`：输入 `SessionEvent` + 可选 `AttentionService`/Principal；输出 `WireEvent{eventId, streamId, sequence, commandId, correlationId, type, occurredAt, payload}`（`envelope()` 组装 P1 事件信封）；映射表见 §2.2；未知 `SessionEventType` 返回 empty（不发布）；`turn.ended.finalText` UTF-8 ≤32KiB、`error` UTF-8 ≤4KiB（超出截断），避免单事件超过帧上限。`session.created` 等已列类型照常投影；`SESSION_READ_MARKED` 计入 `lastEventSequence` 但不算 `unread`。

### 3.7 健康检查（`HealthServer`）

- JDK `com.sun.net.httpserver.HttpServer` 绑定 `127.0.0.1`（不监听外网）；`GET /healthz` 返回契约 §8 JSON（`status`、`agentId`、`gatewayConnected`、`connectionId`、`epoch`、`storesOk`、`startedAt`）；`storesOk` 取自 `MossServer.health().storesOk()`；`gatewayConnected` 取自 `GatewayClient.isEstablished()`；关闭中或 stores 不健康返回 503 且 `status:"DOWN"`。无凭据/密钥/路径。其他路径 404；非 GET 405。

### 3.8 错误与安全边界

- CLI/实例凭据不入日志；`headers` 原样忽略、不持久化；`sourceRef` 只用于策略判定与 `resolvedBy` 审计，不映射 Principal/Grant；命令响应不返回内部堆栈；`turn.ended.error`/启动错误经 `PathSanitizer` 脱敏已知根目录与通用绝对路径；`gatewayUrl` 拒绝 userinfo/query/fragment，启动失败与运行日志不输出完整 URL；非 turn 操作每次重查归属链激活状态。
- **v42 事件流授权边界（已知限制）**：v42 网络层按设计只做调用方 token 认证、不按业务权限过滤事件，且 `subscribe`/`/events`/`/snapshot` 帧不携带 `sourceRef`；因此 v44 的 `sourceRef` 最小策略约束 catalog/command，`session.events.subscribe` 的默认隐藏只隐藏命令，**不能**阻止已认证调用方经网络事件通道读取事件。彻底收口需另立网络层协议 bugfix/ADR（携带/校验 sourceRef 或按流授权）；所有者已在 C4 接受为已知边界，权限模型留待后续详细讨论。
- 文件边界沿用 `MossAssembly.provisionWorkspace` + `PosixWorkspaceFiles`/`PosixTaskFiles`；产物扫描用 `RuntimeLocation.workspaceRoot` + 真实路径校验，要求任务目录与 `<task>/files` 真实目录均等于期望路径（拒绝任意层级符号链接），以有界最大堆保留字典序前 200 个相对路径。
- Tool Guard 沿用 `MossAssembly` 现有装配与 `ToolGuardHttpServer`；v44 不改审批策略/工具清单，不绕过现状（Project Agent 不自行读文件执行工具，DSH runtime 仍走既有 `DshRuntimeFactory`/Tool Guard 凭据链路）。

## 4. 分期与交付切片

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | `core` 共享面增量：V14 迁移、`Session` title/readSeq、`SessionStore`/`SessionService`、`SessionEventStore`/`WorkbenchEventService` 新增查询、`SessionEventType` 新值、`TenancyService.enterSession`、`TurnService`/`TurnGateway`/`MossServer` 的 `onAccepted`+session 提交、`AttentionStore/Service.listPage`；同步更新 PG/内存实现与既有测试 | `mvn -B -ntp -f core/pom.xml verify`（既有测试全绿 + 新增契约测试 + `PostgresMigrationTest` 新列断言） |
| 2 | 新模块骨架：`core/project-agent` POM/主类/配置、`SourceRefPolicy`、`ProjectOperationCatalog`、`CatalogResponder`、`HealthServer`；接入 `MossAssembly` 与 identity/provision/Attention 策略注册 | 配置/目录/策略/健康测试通过；`hello`、`catalog.response`、`/healthz` 断言通过 |
| 3 | `ProjectAgentOperations` 的 project/session/todo handlers + views + cursor/错误映射；`Session` 元数据操作 | T4/T6 契约/领域测试通过（内存 + PG） |
| 4 | `SessionTurnRunner`（含内部 `ActiveTurn` 轮次投影）、`EventRecorder`、`EventProjector`、启动恢复；真实 `MossServer` + 可控 DSH 进程完成消息/事件/取消/恢复 | T5 测试通过（Fake DSH/可控 Runtime） |
| 5 | `GatewayClient`/传输/重连/心跳/ack/result/idempotency/订阅重放；真实 WSS 假 Gateway 集成；本地 Agent Network E2E | T1/T2/T3/T7/T8/T9 通过 |
| 6 | 文档/ADR 0047/CI 配置（若需）/循环审计/全量验证 | T10：`python3 scripts/check_docs.py`、`mvn -f core/pom.xml verify`、`mvn -f services/agent-network/pom.xml verify`、本地 E2E 证据 |

## 5. 已定问题（2026-12-26 所有者确认）

| # | 问题 | 决定 |
|---|---|---|
| Q1 | 是否接受为 `TurnService.run` / `TurnGateway` / `MossServer` 增加 `onAccepted` 重载与会话级提交入口（`enterSession`/`submitSession`），用于区分「内核已受理」与「启动失败」？ | **已确认接受**：只增不改；按本设计实现。 |
| Q2 | 是否接受 `AttentionStore`/`AttentionService` 增加 additive `listPage`（不改 schema、不改既有 `list` 行为）以支撑 `todo.list` 游标分页？ | **已确认接受**：JDBC 下推 `created_at < ? OR (created_at = ? AND attention_id > ?)`，内存实现同语义；按本设计实现。 |
| Q3 | 真实 DSH 对「Moss 新生成、尚无历史的 sessionId」调用 `session/prompt` 是否能自动建会话？ | **已确认**：先按既有 `DshRuntime` 行为依赖 `session/prompt` 自建；本地真实 DSH 探针验证。若探针失败，再单独立项补显式建会话并回写设计（不改变对外契约）。 |
| Q4 | T9 本地真实服务端到端验收的 DSH 执行端用确定性 Fake DSH 命令，还是必须真实 DSH + 模型 key？ | **已确认**：T9 用确定性 Fake DSH 命令（真实 Project Agent + 真实 Agent Network + 真实 PostgreSQL）；真实 DSH 作为 T5 可选本地探针单独记录证据。 |
| Q5 | 对外接口与 DSH 的边界 | **已确认**：所有对外接口（WSS Gateway、L0/L1 资料、L2 help、L3 14 operation/事件/错误）均为 Moss 协议 / Project Agent 层，不是 DSH 标准服务；DSH 只作为 Project Agent 内部执行内核，经 `DshRuntime`/`KernelPort` 调用。 |
