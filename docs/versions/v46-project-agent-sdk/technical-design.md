# v46 · Project Agent 独立迁入 services 并嵌入 Lattice SDK · 技术设计

> 输入：[prd.md](prd.md)。本设计描述 Project Agent 自包含迁入 `services/project-agent/`（搬入 core main 源码与资源、独立 POM、零 core Maven 坐标）、接入已发布 **Lattice SDK 1.2.0**（`cn.grandtheory:lattice-sdk:1.2.0`，GitHub Packages）的适配方案与兼容性差异；**开放问题已由所有者于 2026-12-27 确认（Q1–Q5）**。v44 对外契约见 [outbound-api-contract.md](../v44-project-agent/outbound-api-contract.md)，旧边界见 [ADR 0047](../../decisions/0047-project-agent-instance-boundary.md)。

## 架构

### 目录、源码搬入与依赖边界

- `core/project-agent/**` 的 `src/main`、`src/test` 与资源整体迁到 `services/project-agent/**`；Java 包名保持 `io.github.grandtheory.moss.projectagent`，artifactId `moss-project-agent`，可执行 jar 主类 `ProjectAgentMain`，version `0.1.0-SNAPSHOT`。
- **搬入 core main 源码与资源**（保持原包名 `io.github.grandtheory.moss.*`；不搬 core 既有测试类）：
  - `core/domain/src/main` → `services/project-agent/src/main`（domain）
  - `core/application/src/main` → `services/project-agent/src/main`（application）
  - `core/adapters/{dsh,filesystem,postgres}/src/main` → `services/project-agent/src/main`（adapter.dsh / adapter.filesystem / adapter.postgres；含 `db/migration/*.sql`、`dsh/moss-tool-guard.mjs`）
  - `core/harness/src/main` → `services/project-agent/src/main`（harness；含 `logback.xml`、`tool-catalog.json`）
  - DSH 插件 `web/src/moss-model-router.mjs` 不复制源码，仍由 service POM 的 `<resources>` 从 `${project.basedir}/../../web/src` 映射到 classpath `dsh/`（与 `core/adapters/dsh/pom.xml` 保持单一来源）。
- 搬入后 `services/project-agent` 源码树同时含 `io.github.grandtheory.moss.{domain,application,adapter.dsh,adapter.filesystem,adapter.postgres,harness,projectagent}`；对外零 `core` 依赖：
  - `services/project-agent/pom.xml` **不继承 `core/pom.xml`/`moss-parent`**，直接以 `org.springframework.boot:spring-boot-starter-parent:4.1.1` 为 parent 管理版本与可执行 jar；
  - POM 与依赖树中不得出现 `io.github.grandtheory:moss-domain`、`moss-application`、`moss-adapter-*`、`moss-harness` 等 core 坐标；
  - service 不依赖 `moss-portal`、`services/agent-network`；service 内 `domain/application/adapters/harness` 不依赖 `projectagent`，`projectagent` 不依赖 `portal`（由迁移后的 `ProjectAgentArchitectureTest` 守护；另加内层不得依赖 `cn.grandtheory.lattice.sdk` 规则，SDK 只允许出现在 `projectagent` 包）。
- `core/pom.xml` 移除 `project-agent` 模块；`core/domain`、`core/application`、`core/adapters`、`core/harness`、`core/portal` 保持原样（源码暂时重复，后续由所有者清理 core）；删除 `core/project-agent/` 旧目录；core 其余模块与测试不引用 service。
- 构建/部署路径：
  - `.github/workflows/ci.yml`：保留 `core/pom.xml verify` 与既有检查，新增 `services/project-agent` 独立构建/测试与 SDK 凭据配置；
  - `.github/workflows/staging-build.yml`：`core/pom.xml -pl portal -am clean package -DskipTests` 构建 portal，`services/project-agent/pom.xml clean package -DskipTests` 独立构建 project-agent；jar 断言/上传改为 `services/project-agent/target/moss-project-agent-*.jar`；
  - `.github/workflows/online-build.yml` 只构建 portal，不改；`deploy/` 目标目录 `/srv/moss/staging/services/project-agent`、启动脚本与 artifact 名称不变；`scripts/acceptance/v44-project-agent-e2e.mjs` 的协议断言不改。

### 独立 POM 与 Lattice SDK 依赖

`services/project-agent/pom.xml` 直接依赖（版本由 Spring Boot parent 或显式属性管理）：

- `cn.grandtheory:lattice-sdk:1.2.0`
- `tools.jackson.core:jackson-databind`、`org.slf4j:slf4j-api`、`ch.qos.logback:logback-classic`
- `org.springframework:spring-jdbc`、`com.zaxxer:HikariCP`、`org.postgresql:postgresql`（runtime）、`org.flywaydb:flyway-core`、`org.flywaydb:flyway-database-postgresql`
- test：`org.junit.jupiter:junit-jupiter`、`org.assertj:assertj-core`、`com.tngtech.archunit:archunit-junit5`（`1.5.1`）、`org.testcontainers:postgresql`/`junit-jupiter`（`1.21.4`）
- plugin：`org.springframework.boot:spring-boot-maven-plugin`（`mainClass=ProjectAgentMain`）
- resources：常规 `src/main/resources` + `${project.basedir}/../../web/src` 的 `moss-model-router.mjs` → `dsh/`。

GitHub Packages 配置：
- POM 增加 `<repositories><repository><id>github</id><url>https://maven.pkg.github.com/grandtheory/lattice</url></repository></repositories>`（仅解析 SDK 所需，不发布 Moss 制品）。
- 本地：`~/.m2/settings.xml` 的 `<server><id>github</id><username>…</username><password>…</password>` 使用具备 `read:packages` 的 token；README/设计记录示例，不写真实 token。
- CI：`actions/setup-java` 写入 Maven settings（`server-id: github`、`username: ${{ github.actor }}`、`password: ${{ secrets.LATTICE_PACKAGES_TOKEN || github.token }}`），token 只经环境变量/临时 settings 注入、权限 600、不打印；推荐仓库 secret `LATTICE_PACKAGES_TOKEN`（`read:packages`）；是否能在无 secret 时用 `github.token` 读取跨仓包取决于仓库 secret/权限配置，属部署前置（由所有者在合并/预发前配置）。

### 组件职责与旧→新映射

| 旧实现（`core/project-agent`） | v46 落点（`services/project-agent`） | 说明 |
|---|---|---|
| `gateway/GatewayClient`、`JdkWebSocketTransport`、`GatewayTransport`、`GatewaySender`、`GatewayOutbound` | **删除**，由 `cn.grandtheory.lattice.sdk.node.LatticeNode` + SDK `JdkWebSocketTransport` + `CredentialProvider.staticToken` 承接 | SDK 独占 WSS、Bearer 鉴权、hello/心跳/重连/退避、epoch fencing、catalog/command 帧校验与 ack/result/error、事件发送/`event_ack`/pending 补发 |
| `ProjectAgentRuntime` 直接构造 `GatewayClient` | 组装 `LatticeNode.Builder`；新增 `gateway/ProjectAgentProfile`（`AgentProfile` 构造） | 关闭顺序保留：命令收口→DSH 轮次→`node.close()`→存储/健康 |
| `CatalogResponder`（返回 raw map） | 同名类实现 SDK `CatalogHandler`，返回 `List<OperationDescriptor>` | 14 个描述符与顺序、`sourceRef` 可见性、错误语义保持 |
| `CommandDispatcher`（自管帧与 executor） | 同名类实现 SDK `CommandHandler`（含 `beforeAck`） | 用 `CommandDecision` 对齐终态重投/在途重投；策略/缓存/deadline/operation 执行/afterResult 保留；帧由 SDK 发送 |
| `EventPublisher`（自管订阅/ack/重发位点） | 同名类实现 SDK `EventReplayHandler`，经 `LatticeNode.publish` 发送 | 事件存储/投影/顺序/hold/重启游标保留；SDK 管 pending/`event_ack`/重连补发 |
| `HealthServer`（依赖 `GatewayClient`） | 依赖 `LatticeNode` 的 `isEstablished()`/`connectionId()`/`epoch()` | `/healthz` 字段、回环绑定、200/503 规则不变 |
| `SourceRefPolicy`、`ProjectOperationCatalog`、`OperationOutcome`/`OperationException`、`ErrorCodes`、`EventProjector`、`EventRecorder`、`ProjectAgentOperations`、`turns/*` | 原样迁移（最多 import 调整） | 业务语义与错误模型不变 |
| `ProjectAgentConfig`（gateway URL 校验） | 配置入口/凭据安全语义不变；gateway URL 回环判定与路径归一对齐 SDK | 省略路径归一为 `/ws/agent-gateway`；`ws://` 仅认 `localhost`/四段 `127.*`/`::1`（不再 DNS 解析），见兼容性差异 |
| core 搬入的 `domain`/`application`/`adapters`/`harness` main 源码 | `services/project-agent/src/main` 同包名副本 | 不修改业务语义；保持与 core 暂时一致的源码 |

### 运行时装配

`ProjectAgentRuntime.start(ProjectAgentConfig)`（及包内测试装配入口，可注入 SDK `WebSocketTransport`、重连/握手参数）：

1. 同 v44：打开 `MossAssembly`、解析 Principal、注册 `moss.project-agent/TODO` 策略、确保 MAIN 会话、`SessionRecovery` 先恢复补终态。
2. 构造 `EventProjector`、`EventPublisher`、`EventRecorder`、`SessionTurnRunner`、`ProjectAgentOperations`、`CatalogResponder`、`CommandDispatcher`。
3. `ProjectAgentProfile.build(config, identity)` 构造 SDK `AgentProfile`：
   - `agentId=config.agentId()`、`agentType=moss.project-agent`、`runtimeRef=config.runtimeRef()`、`displayName=config.displayName()`（空则 `"Project Agent · " + identity.principalId()`）、`description`/`instructions` 原值；
   - `protocolVersion=v1`、`catalogVersion=v1`；
   - `capabilitySummary` 与旧 `GatewayClient.capabilitySummary()` 完全一致（`domains=project,session,todo`、`project/session/todo/streaming=true`、`operations=ProjectOperationCatalog.names()`）；SDK `helloFrame` 同时写 `capabilitySummary` 与 `capabilities`；
   - `metadata={packageVersion:"0.1.0", domains:"project,session,todo"}`；不发送 `listed`。
4. 构建并启动 `LatticeNode`：
   - `gatewayUrl(config.gatewayUrl())`、`credential(CredentialProvider.staticToken(config.agentToken()))`；
   - `profile(...)`、`catalogHandler(catalogResponder)`、`commandHandler(dispatcher)`、`eventReplayHandler(publisher)`；
   - 保持旧默认：`reconnect(1s, 30s, true)`、`handshakeTimeout(10s)`、`maxBufferedEvents(10_000)`；心跳由 `hello.ack` 下发（15s/45s 同旧）；
   - 生产用 SDK 默认 `JdkWebSocketTransport`；测试注入 SDK `WebSocketTransport` 内存假实现；
   - `publisher.bind(node::publish)` → 启动可选 `HealthServer(node)` → `node.start()`。
5. `close()`：`closing=true` → `dispatcher.beginShutdown()`/`awaitIdle(grace)` → `assembly.server().close(grace)` → `turnRunner.awaitIdle(grace)` → `node.close()` → `assembly.close()` → `healthServer.close()`（与 v44 终止顺序一致）。
6. `ProjectAgentRuntime.gatewayClient()` 移除，改为暴露 `LatticeNode node()` 供健康/测试断言（不改变对外 HTTP；模块内 API）。

### 事件适配（`EventPublisher implements EventReplayHandler`）

**发送通道**：沿用已确认方案——自定义 `EventReplayHandler` 取代 SDK 默认内存 buffer 重放（用于接收校验后的 `SubscribeRequest` 与使用 `EventReplaySink.isCancelled()` 作为取消边界），**不调用 `sink.send`**；实时与回放事件统一经 `LatticeNode.publish(StreamEvent)` 进入 SDK 的序列校验/去重/pending/`event_ack`/重连补发通道，避免重连时 pending 较新 seq 先于回放较小 seq 到达 Gateway 的倒序冲突。

- `EventPublisher` 定义 `@FunctionalInterface EventSink { void publish(StreamEvent event); }`（运行时 `node::publish`，测试可注入内存记录器/抛异常假实现）。
- `StreamState` 保留 `lock`/`sendLock`/`heldEventIds`/`baselineSeq`/`sentSeq`/`replayPending`/`drainPending`/`drainWorker`；删除旧 `ackedSeq`/`inFlightSeq`/`onConnected`/`onDisconnected`/`onEventAck`——不再由 Moss 维护确认位点与重连重发，SDK pending 负责重连补发。`subscribe`/`unsubscribe` 适配为 `replay(SubscribeRequest, EventReplaySink)` + `sink.isCancelled()`，不再单独维护 subscriptionId map。
- `prepare(sessionId)` / `onEvent(event)` / `hold` / `release` 语义与 v44 相同：`onEvent` 以事件存储为顺序来源触发 `drainLocked`；`replayPending` 时等待首个订阅游标，不提前发送更高 seq。
- `drainLocked`：读取 `events.listAfter(sessionId, sentSeq, 200)`；跳过 `<=sentSeq`、遇 `heldEventIds` 停止、投影异常/空跳过并推进；发送前按旧完整帧预算预检（`v/type/eventId/streamId/sequence/commandId?/correlationId?/connectionId(256 字符上界)/epoch(Long.MAX_VALUE)/payload`，`MAX_FRAME_BYTES=262144`），超限/不可序列化记录并跳过并推进 `sentSeq`；否则构造 `StreamEvent`（payload 仍为 `EventProjector.WireEvent.envelope()`，commandId/correlationId 原样带入）调用 `sink.publish`。`publish` 入 SDK pending 视为已入队（无论当前是否已连接），推进 `sentSeq`；`publish` 抛运行时异常（SDK 典型为 `IllegalArgumentException`：重复 eventId/sequence 非递增/帧超限，或传输状态异常）记录日志并停止本轮，不推进。
- `replay(SubscribeRequest req, EventReplaySink sink)`：按旧 `subscribe` 状态机（`effectiveRequested = min(max(0, sinceSeq), latest)`；`replayPending` 重置/否则 `start=max(effectiveRequested, sentSeq)`），每批/每条检查 `sink.isCancelled()` 与 `heldEventIds`；通过 `sink.publish` 同通道发送并推进 `sentSeq`；取消或异常立即停止；结束时若未取消推进到 `min(start, latest)`。因走 `publish`，SDK 对重复 eventId/非递增 sequence 或传输状态异常抛运行时异常时本轮停止不推进；同进程已发布区间由 `sentSeq` 防止重复回放。
- 断线/重连：SDK 在 `hello.ack` 后按插入顺序补发 pending（含实时与回放经 `publish` 的事件）；SDK `event_ack` 严格校验 sequence/当前连接代际；Moss 不再发送/处理 `event_ack` 状态。订阅游标推进到 `sentSeq` 之后时，`replay` 从持久化事件存储读取缺失区间。
- 内存/驱逐边界：SDK 每流 buffer/pending 受 `maxBufferedEvents=10_000` 限制（与 Gateway 事件窗口一致），超出窗口的 oldest 从 SDK pending 驱逐且 `publish` 拒绝重复 eventId/非递增 sequence。因此超过 10,000 条未确认事件时，被驱逐的旧事件在本进程内不再由 SDK 重发，也**不会**被 `EventPublisher.replay` 以低于 `sentSeq` 的游标从 DB 补发；跨进程重启后新 SDK buffer 可再经 `subscribe` 从 DB 尝试重放，但 Gateway 已接受更高 seq 时仍会以 sequence conflict 拒绝。该边界随 Q4 接受的 10,000 pending 上限记录为已知限制（见下文「SDK 已知边界」）。

### 命令适配（`CommandDispatcher implements CommandHandler`）

SDK 1.2 在 `CommandHandler.beforeAck(NodeCommandRequest)` 返回 `CommandDecision`，再由 SDK 执行 ack/handle/result；`CommandDispatcher` 据此对齐 v44 语义：

- **`beforeAck(request)`**（worker 线程，SDK 已完成协议帧校验；不在此处执行副作用）：
  1. `shuttingDown` → `CommandDecision.resultOnly(failureReply(E_UNAVAILABLE,"实例正在关闭", request.correlationId()))`（无 ack；仍以失败结果收敛命令，服务端 `onResult` 接受 ROUTED/ACKED）；该 reply 记入 `activeCommands`，由 SDK 发送 result 后执行 `afterResult` 时收口。
  2. 策略检查（未知 operation→`E_UNSUPPORTED`；`SourceRefPolicy.canInvoke(request.sourceRef(), operation)` 不可见→`E_FORBIDDEN`）不通过 → `CommandDecision.ackAndHandle()`，由 `handle` 返回失败 result（保留旧「ack→失败 result」）。
  3. 在 `cacheLock` 下 `purgeExpired`，查 `completed` / `inProgress`；需要返回 `resultOnly` 的缓存分支先占用 `activeCommands`（避免 DB 活性检查期间 close 误判空闲），释放锁后 `operations.requireLiveIdentity()`：
     - `completed` 命中且 `(operation, sourceRef)` 一致 → 锁外 `operations.requireLiveIdentity()`（失败映射为 `resultOnly(failure)`）；成功返回 `CommandDecision.resultOnly(cachedReply)`（**不 ack**，不重新挂业务 `afterResult`，不执行；仅挂内部 active 计数收口动作）；
     - `completed` 命中但 operation/sourceRef 不一致 → `CommandDecision.ackAndHandle()`（handle 返回 `E_CONFLICT` 不泄漏旧结果）；
     - `inProgress` 命中且一致 → `CommandDecision.ackOnly()`（只 ack，不 handle、不发 result、不重复执行）；
     - `inProgress` 命中但 operation/sourceRef 不一致 → `CommandDecision.ackAndHandle()`；
     - 未命中 → `CommandDecision.ackAndHandle()`。
  4. 返回 `ACK_AND_HANDLE` 时在 `shutdownMonitor` 下 `activeCommands++` 并按 request 身份登记 admitted，使 close 不会在 ack 发送与 `handle` 入口之间误判空闲；`beforeAck` 不修改缓存/在途表，并发窗口由 `handle` 二次判定（见下）。
- **`handle(request)`**（同一命令的 `ACK_AND_HANDLE` 路径；SDK 已发 ack）：
  1. 在 `shutdownMonitor` 下消费 admitted 登记（若存在则不重复计数且跳过关闭复查，保证已放行命令不被改判 `E_UNAVAILABLE`）；无登记的直接调用则 `activeCommands++` 并复查 `shuttingDown`（已关闭返回 `E_UNAVAILABLE` 失败）；返回的 reply 统一包装为「执行原 `afterResult`（若有）→ `activeCommands--` 并通知」，由 SDK 在 result 发送尝试后执行，保证 `beginShutdown/awaitIdle` 等到 result 帧发出。
  2. 策略检查（未知 operation→`E_UNSUPPORTED`；不可见→`E_FORBIDDEN`，先于缓存）→ 在 `cacheLock` 下做最终去重：若 `completed`/`inProgress` 已被并发首条命令登记：命中 completed 同键返回缓存回复（不再执行）；命中 inProgress 同键等待其 `CompletableFuture<CommandReply>` 并返回同一结果（窗口内可能多一个 result，不重复执行；future 中保存剥离 `afterResult` 的 reply，避免并发窗口重复执行业务 `afterResult`）；键冲突返回 `E_CONFLICT`；否则登记 inProgress + future，继续执行。
  3. `request.deadlineAt()` 已过期返回 `E_TIMEOUT`（retryable=true，不执行；SDK 已在 handler 前解析合法 Instant）→ `CommandContext` + `operations.invoke`。
  4. 异常经 `CommandErrors.map` 映射并生成旧 v44 失败 body（`accepted:false, error:<完整 errorMap>, correlationId?`）缓存；成功结果构造旧 envelope `{accepted:true, result:<payload>, correlationId?}`；按 SDK `result` 帧预算预检（见下）超限则改为旧 `E_VALIDATION` 消息「result 超过 256KiB 帧上限，请减小 limit 或过滤条件」+ `details.maxFrameBytes=262144` 并缓存。
  5. 缓存 `completed`（LRU 1024、TTL 10min）、移除 inProgress 并完成 future（等待者得到剥离 `afterResult` 的同结果 reply）；外层兜底捕获执行期意外异常映射 `E_INTERNAL` 并缓存；返回：
     - 成功 `CommandReply.success(body)`，若首次执行有 `OperationOutcome.afterResult()` 则 `.withAfterResult(action)`（SDK 在 result 发送尝试后执行一次并捕获异常；外层再包 active 计数收口）；
     - 失败 `CommandReply.failure(error.code(), CommandErrors.truncate(error.getMessage()), error.retryable(), failureBody(error, correlationId))`（body 内保留 v44 完整 error；SDK 顶层 `error` 为 `{code,message,retryable}`）。
- **结果帧预算**：用与 SDK 1.2 `resultFrame` 一致的字段（`v/type/commandId/correlationId?/connectionId(256 字符上界)/epoch(Long.MAX_VALUE)/error?/result`）估算字节，上限 `LatticeProtocol.MAX_FRAME_BYTES - RELAY_HEADROOM_BYTES(1024)`；SDK 对超限结果另会替换为 `E_VALIDATION "command result exceeds max frame size"`，适配层预检尽量先返回旧消息；255KiB–256KiB 边界差异记录在兼容性表。
- `commandId`/`correlationId` 长度、类型、`args` 缺失/非对象、`headers` 非对象、`deadlineAt` 非法等帧级错误由 SDK 1.2 在进入 handler 前返回 `error E_VALIDATION`/`E_CONFLICT`（不 ack、不执行）；适配层保留防御性检查仅用于直接单测。
- `sourceRef` 由 `NodeCommandRequest.sourceRef()` 提供（SDK 1.2 原值保真，不 trim）；`headers/args` 内伪造 `sourceRef` 不生效。
- 关闭语义：`beginShutdown()` 置位；`awaitIdle(Duration)` 等 `activeCommands==0`（覆盖从 `beforeAck` 放行 `ACK_AND_HANDLE` 起、以及 `RESULT_ONLY` 的缓存/关闭失败结果，直到 SDK 发送 result 并执行包装后的 `afterResult`）；已放行命令按原语义执行完并回 result，关闭后新命令在 `beforeAck` 返回失败 result（无 ack）；`handle` 的关闭复查仅兜底无 admitted 登记的直接调用。

### 目录/Profile/Catalog/健康

- **L2 `CatalogResponder implements CatalogHandler`**：`List<OperationDescriptor> catalog(CatalogRequest request)`。`sourceRef` 取 `request.sourceRef()`（SDK 1.2 原值，不 trim；缺失为 null）；`policy.visibleOperations(sourceRef)`；按 `ProjectOperationCatalog.descriptors()` 顺序将可见描述符映射为 SDK `OperationDescriptor`（name/version/description/inputSchema/outputSchema/sideEffect/requiredActions/idempotent/timeoutMs/errors/examples/metadata 同名映射）；`available=false` 抛 `IllegalStateException("operation catalog unavailable")`，SDK 输出 `error:{code:E_UNAVAILABLE,message:"operation catalog unavailable"}` 并附 `operations: []`；保留 SDK catalog 校验通过。
- **L0/L1**：`ProjectAgentProfile` 用 `AgentProfile.builder(agentId)` 设置上述字段；SDK hello 字段值与旧 `GatewayClient.sendHello` 逐字段等价（`capabilitySummary` 与 `capabilities` 同值；`metadata` 同值；无 `listed`）。
- **健康 `HealthServer`**：构造参数由 `GatewayClient` 改为 `LatticeNode`；`gatewayConnected=node.isEstablished()`、`connectionId=node.connectionId()`、`epoch=node.epoch()`（SDK 未连接时返回 null，与旧一致）；其余字段/绑定/200/503/404/405/脱敏不变。
- **配置/凭据**：配置入口与凭据安全规则不变；`agentToken` 仅传 `CredentialProvider.staticToken`；SDK/适配层不打印 token；gateway URL 回环判定与 SDK `UriSafety` 一致（仅 `localhost`/四段 `127.*`/`::1`，不再 DNS 解析），空或 `/` 路径归一为 `/ws/agent-gateway`，避免配置通过后被 SDK builder 拒绝。

### 兼容性差异（Lattice SDK 1.2.0，2026-12-27 所有者已接受）

| 场景 | v44 旧行为 | v46 + SDK 1.2 | 影响/处置 |
|---|---|---|---|
| 畸形 command（缺/非法 connectionId/epoch、缺 operation/args、args 非对象、commandId/correlationId >256） | `error E_VALIDATION`/`E_CONFLICT` 不 ack 不执行 | SDK 1.2 返回 `error E_VALIDATION`/`E_CONFLICT`（带 `retryable=false`、当前 connectionId/epoch、合法回显）不 ack 不执行 | 一致；错误帧多 `retryable` 等字段（协议已有） |
| `headers` 非对象 | 旧实现不校验 headers，畸形值会被忽略后继续处理 | SDK 1.2 前置校验返回 `error E_VALIDATION`，不 ack 不执行 | 更严格；正常 Gateway 发送对象 headers，记录接受 |
| gateway URL `ws://` 回环判定/省略路径 | 旧实现用 DNS 解析判断回环，省略路径按原样连接 | 配置校验对齐 SDK `UriSafety`（仅 `localhost`/四段 `127.*`/`::1`），空/`/` 路径归一为 `/ws/agent-gateway` | 避免配置通过后被 SDK builder 拒绝；`127.1`/解析到回环的主机名等旧写法需用 `wss://` 或字面回环；记录接受 |
| 非法 `deadlineAt`（非字符串/空白/非 RFC3339） | 旧实现先 ack，再以 result `E_VALIDATION` 失败 | SDK 1.2 前置校验直接 `error E_VALIDATION`，不 ack 不执行 | 正常 Gateway 不产生；服务端 `handleAgentError`（SDK 1.2）可收敛失败；记录接受 |
| 缺 `args` | `error E_VALIDATION` | SDK requiredMap → `error E_VALIDATION` | 一致 |
| `sourceRef`/commandId/operation 等带空白 | 旧实现原值（Dispatcher/ Catalog 多数原值，部分路径未保留） | SDK 1.2 原值保真（不 trim） | 一致；权威值仍只认顶层字段 |
| commandId 终态重投 | 重发缓存 `result`，不再 ack | `beforeAck` 返回 `resultOnly(cachedReply)`：不 ack、发缓存 result、不重挂 afterResult；result 帧 correlationId 用本次请求值（旧用缓存值），result body 保留旧 correlationId/cached 内容 | 服务端 `onResult` 幂等；记录细微 correlation 差异 |
| commandId 执行中重投 | ack only（不重复执行、不发 result） | `beforeAck` 返回 `ackOnly()`：只 ack、无 handle/result；极小并发窗口若进入 `handle` 则等待首条 future 返回同一结果（仍只执行一次） | 与旧基本一致；窗口内多一个 result，记录 |
| 关闭窗口新命令 | `error E_UNAVAILABLE` 无 ack | `resultOnly` 失败 `E_UNAVAILABLE`（无 ack，无 error 帧；有失败 result） | 仅关闭宽限窗口；服务端 onResult 收敛 FAILED；记录 |
| 失败 result 顶层 `error` | `{code,message}` | SDK 顶层 `{code,message,retryable}`；`result.error` 仍为 v44 完整字段 | 字段加法；记录 |
| 结果帧大小预算 | 完整帧 ≤256KiB | 适配层按 `MAX_FRAME_BYTES-1024` 预检（client 预算留 relay headroom）；SDK 也按 headroom 校验 | 255KiB–256KiB 区间更早 `E_VALIDATION`；仍不超帧 |
| catalog unavailable | 无 `operations` 键 | SDK 多 `operations: []` + `error` | 字段加法；错误码/消息不变 |
| `event_ack` 校验 | 校验事件存储存在/seq 匹配/不越位；不按连接代际 | SDK 1.2 严格校验事件存在、整数 seq 匹配、当前连接代际、已发送/发送中；非法忽略 | 更严格，正常 Gateway 合法 ack 等价 |
| 重连补发未确认事件 | Moss 从 DB 按 `ackedSeq` 重发 | SDK 按 per-stream pending 按插入顺序重发；上限 `maxBufferedEvents=10_000`，超窗 oldest 驱逐 | 与 Gateway 10,000 窗口一致；超窗旧未确认事件本进程内不可补发（见内存/驱逐边界与已知问题）；多会话内存风险记录 |
| `subscribe` 取消/替换 | Moss 自己维护 subscriptionId 取消标记 | SDK 管理 `subscriptionId` 取消/替换/断线/关闭并置 `sink.isCancelled()`；Moss 每批/每条检查 | 行为一致 |
| `StreamEvent` 身份字符串 | 旧帧原样携带 `WireEvent` 字段 | SDK `StreamEvent` 构造器 trim `eventId`/`streamId`/`commandId`/`correlationId` | Moss 生成 id 无空白；异常空白 commandId 仅影响 event 元数据；记录 |
| fatal close | 4400/4401/4409 停止重连 | SDK 另将 4403 也视为 fatal | 更保守，正常路径无影响 |
| `hello` 阶段 `error` | 旧实现一律 disconnect 并重连 | SDK 1.2 对 `E_UNAUTHORIZED`/`E_NOT_FOUND` 置 4401 fatal、`E_UNSUPPORTED` 置 4400 fatal 停止重连；其他 code 仍重连 | 鉴权/协议错误不再无限重试；瞬时 `E_NOT_FOUND` 需重启实例；记录接受 |
| WAS/HTTP 目标 | 同 v44 | 同上，不改 HTTP/SSE/CLI/DB schema | 一致 |

### SDK 1.2.0 已知边界（记录接受，不在本仓 fork/修 SDK）

1. **pending 10k 超窗驱逐**：见上「内存/驱逐边界」；超窗 oldest 未确认事件本进程内不补发，跨进程 DB 重放受 Gateway 已接受更高 seq 约束。Q4 已接受 `maxBufferedEvents=10_000` 上限。
2. **重连 flush 与 publish 的时序竞争（上游 SDK）**：SDK `handleHelloAck` 先置 ESTABLISHED 再获取 `eventLock` 执行 `flushPendingEvents`；若新事件 `publish` 在窗口内先拿到 `eventLock`，新 seq 可能先于 pending 旧 seq 发出，Gateway 对旧 seq 返回 sequence conflict 后 SDK 会移除该 pending。概率低但会导致事件缺失；需在 Lattice 仓库另立版本修复，Moss 侧先记录。
3. **flushPendingEvents 同步发送**：SDK 在传输接收线程同步逐条重发并持有 `eventLock`；大积压/慢链路可能阻塞心跳 ack 与其他流发布，待 Lattice 侧评估异步化。
4. **Gateway event error 帧**：SDK 收到 `error`（`frameType=event`）会移除对应 pending，Moss 不会自动重试该事件；当前 Gateway 仅在冲突/非法帧产生此类错误，记录为已知行为。
5. **hello error fatal**：见兼容性差异表。

## 数据模型

无新增数据库表/列/Schema；`session_events`、`sessions`、`tasks`、Attention 等沿用搬入源码与既有迁移。进程内状态：

| 状态 | 位置 | 意图 |
|---|---|---|
| `LatticeNode` 连接/epoch/pending/event buffer | SDK（`cn.grandtheory.lattice.sdk.node`） | 替代旧 `GatewayClient` 全部连接与帧协议状态；每流 buffer/pending 受 `maxBufferedEvents` 限制（含 dedup 窗口） |
| `StreamState`（`baselineSeq`/`sentSeq`/`replayPending`/`heldEventIds`/drain worker） | `EventPublisher` | 以 DB 为顺序与事实来源的实时/重放调度；`sentSeq` 为已交给 SDK `publish` 的最高 seq；删除旧 `ackedSeq`/`inFlightSeq` |
| `completed`（LRU 1024、TTL 10min）与 `inProgress`（含 `CompletableFuture<CommandReply>`） | `CommandDispatcher` | commandId 去重、结果缓存、在途等待、`activeCommands`/关闭等待 |
| `ProjectAgentProfile` 输出 `AgentProfile` | 构建后交给 SDK | L0/L1 与 capabilitySummary/capabilities/metadata 的 v44 兼容投影 |

## 接口

### 外部协议（不变）

Gateway WSS v1 帧、L0/L1/L2、14 操作与事件类型、配置入口、`/healthz`、HTTP/SSE/CLI 调用方均不改；差异见上表。

### 模块内接口（迁移/适配后）

```java
public final class ProjectAgentProfile {
    static AgentProfile build(ProjectAgentConfig config, InstanceIdentity identity);
}

public final class EventPublisher implements EventReplayHandler {
    @FunctionalInterface public interface EventSink { void publish(StreamEvent event); }
    public void bind(EventSink sink);          // 运行时 node::publish
    public void prepare(String sessionId);
    public void hold(String sessionId, String eventId);
    public void release(String sessionId, String eventId);
    public void onEvent(SessionEvent event);
    @Override public void replay(SubscribeRequest request, EventReplaySink sink);
}

public final class CommandDispatcher implements CommandHandler {
    public CommandDispatcher(SourceRefPolicy policy, ProjectAgentOperations operations, Clock clock);
    @Override public CommandDecision beforeAck(NodeCommandRequest request);
    @Override public CommandReply handle(NodeCommandRequest request);
    public void beginShutdown();
    public boolean awaitIdle(Duration timeout);
}

public final class CatalogResponder implements CatalogHandler {
    public CatalogResponder(SourceRefPolicy policy, BooleanSupplier available);
    @Override public List<OperationDescriptor> catalog(CatalogRequest request);
}

public HealthServer(String agentId, int port, BooleanSupplier storesOk,
                    LatticeNode node, BooleanSupplier closing, Instant startedAt);
```

- 删除：`gateway/GatewayClient`、`JdkWebSocketTransport`、`GatewayTransport`、`GatewaySender`、`GatewayOutbound` 及对应旧协议测试；`ProjectAgentGatewayClientTest` 重写为 `ProjectAgentLatticeNodeTest`（SDK 假传输），`ProjectAgentRealWebSocketTest` 改用 SDK `LatticeNode` + SDK `JdkWebSocketTransport`。
- `ProjectAgentRuntime` 暴露 `node()`（替代 `gatewayClient()`）；测试装配入口可注入 SDK `WebSocketTransport`、重连/握手参数。
- 搬入的 core 类不新增对外接口；包名/类名保持，便于后续对比/删除 core。

## 发布与 CI

- `services/project-agent/pom.xml` 独立解析 `cn.grandtheory:lattice-sdk:1.2.0`：仓库 id `github` URL `https://maven.pkg.github.com/grandtheory/lattice`；发布与分发包不写凭据。
- `.github/workflows/ci.yml`：在 Java setup 配置 GitHub Packages server（`server-id: github`、`username: ${{ github.actor }}`、`password: ${{ secrets.LATTICE_PACKAGES_TOKEN || github.token }}`）；除现有 `core/pom.xml verify`、PG 断言、isolation probe、web/egress/nginx tests 外，新增 `mvn -B -ntp -f services/project-agent/pom.xml verify`；保留现有断言，确保服务 PG 测试报告存在（可按现有脚本检查 `services/project-agent/target/surefire-reports`）。
- `.github/workflows/staging-build.yml`：独立构建 portal 与 project-agent（两个 Maven 调用），jar 断言/上传路径改 `services/project-agent/target`，其余 web/skmr artifact 不变；`online-build.yml`/`online-deploy.yml` 只涉及 portal，不改。
- 本地开发说明写入 `services/project-agent/README.md`（或 `sdk` 同级注释）：`~/.m2/settings.xml` server id `github` 示例（占位 token）与 `mvn -B -ntp -f services/project-agent/pom.xml verify`；不写真实 token。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | 目录迁移 + core main 源码/资源搬入 + 独立 POM + core/pom 移除 project-agent + CI/staging-build 路径与凭据配置 + 旧 Gateway 类删除 | A1（T1） |
| 2 | `ProjectAgentProfile`、`LatticeNode` 装配、`CatalogResponder`、`HealthServer`、`ProjectAgentRuntime` 适配 + SDK 假传输/真实 WS 测试 | A2、A3、A6（T2、T3、T6） |
| 3 | `CommandDispatcher` 适配 `CommandHandler`/`beforeAck`/`CommandDecision`/`CommandReply`/`afterResult` + SDK 帧级/幂等/deadline 测试 | A4（T4） |
| 4 | `EventPublisher` 适配 `EventReplayHandler` + `publish` 统一通道 + 重连/重启/订阅重放测试 | A5（T5） |
| 5 | E2E、ADR 0049、架构文档/code-map/ROADMAP、架构守卫、`.dev-sop` 提议、循环审计 | A7、A8（T7、T8） |

五个切片同一 PR 交付；每期测试并入对应 Project Agent 测试类；不新增外部服务/数据库迁移。

## 开放问题（2026-12-27 所有者已确认）

1. **Q1 · 搬入 core 的范围（已确认 2026-12-27：推荐项）**：推荐只搬 `core/domain`、`core/application`、`core/adapters/{dsh,filesystem,postgres}`、`core/harness` 的 `src/main` 源码与资源；不复制这些模块的既有测试（core 保留期间仍由 `core/pom.xml verify` 覆盖；Project Agent 自身测试完整迁移并重写适配测试）。备选：同时复制 core 测试到 service（验证面更全但构建/维护量大、部分测试依赖 core 环境）。后续删除 core 时的测试处置另立单元。
2. **Q2 · CI GitHub Packages 凭据（已确认 2026-12-27：`LATTICE_PACKAGES_TOKEN` 推荐项）**：推荐在 Moss 仓库配置 Actions secret `LATTICE_PACKAGES_TOKEN`（PAT/凭据具备 `read:packages`），workflow 写入 Maven settings（`server-id: github`），本地用 `~/.m2/settings.xml`；若可用则回退 `github.token`。secret 由所有者配置；若 `github.token` 本身可读该包则无需 secret。若 `github.token` 本身可读该包，则无需 secret。
3. **Q3 · `.dev-sop` 验证命令（已确认 2026-12-27：仅提议，所有者更新）**：推荐由所有者把 `.dev-sop/profile.md`/`audit.md` 的验证命令补充 `mvn -B -ntp -f services/project-agent/pom.xml verify`（core 与 service 各一条）；agent 不直接修改 `.dev-sop/`，只在 PR 中提议。
4. **Q4 · 兼容性差异接受（已确认 2026-12-27：接受上表差异）**：确认接受上表「兼容性差异」中 SDK 1.2 的行为（gateway URL 回环/路径对齐 SDK、非法 deadlineAt/非对象 headers 改 `error` 不 ack、关闭窗口失败 `resultOnly` 代替 error 帧、失败 result 顶层加 `retryable`、catalog `operations:[]`、结果预算预留 1KiB headroom、在途重投窗口多一个 result、`StreamEvent` 身份 trim、pending 10k 上限及超窗驱逐边界、4403 与 hello 阶段鉴权/协议 error 停止重连），在 ADR 0049/测试/已知问题记录，不再修改 Lattice 仓。
5. **Q5 · 事件发送通道（已确认 2026-12-27）**：实时与回放统一经 `LatticeNode.publish`，`EventReplayHandler` 仅用于接收 `SubscribeRequest`/取消边界，不调用 `EventSink.send`。
