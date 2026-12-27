# v46 · Project Agent 独立迁入 services 并嵌入 Lattice SDK · 测试方案

> 输入：[prd.md](prd.md) / [technical-design.md](technical-design.md)。结果约定：逐项填写「通过 / 失败 / 未执行」并附命令与证据摘要；**未执行不得写成通过**。当前为按已确认决策更新的测试方案；本地结果见 §结果，待 CI/PR 收口。测试环境按 [`.dev-sop/profile.md`](../../../.dev-sop/profile.md) 环境声明执行。

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 目录与独立构建迁移完成（core 源码搬入、无 core 坐标、CI/staging 路径） | T1 |
| A2 入网切换到 Lattice SDK 1.2.0（GitHub Packages），旧 Gateway 实现删除，真实 WS hello/心跳/重连/fencing | T2 |
| A3 L0/L1/L2 契约零回归 | T3 |
| A4 L3 operation 与命令语义零回归 + SDK `CommandDecision` 适配覆盖 | T4 |
| A5 事件与重放零回归（持久化、顺序、严格 event_ack、断线补发、重启/游标续传，统一 publish） | T5 |
| A6 配置、健康与安全边界零回归 | T6 |
| A7 真实端到端验收（Lattice + PostgreSQL + 假 DSH） | T7 |
| A8 文档、架构守卫、全量 verify 与循环审计 | T8 |

## 用例

### T1 · 目录、core 源码搬入、独立 POM 与 CI/部署路径迁移（A1）

- 前置：C3 已确认 Q1/Q2/Q3；`services/project-agent/pom.xml` 已配置 GitHub Packages（本地 `~/.m2/settings.xml` 有 id `github` 的 `read:packages` token）；JDK 25 + Maven 3.9+；干净检出/干净工作区。
- 步骤：
  1. 断言 `test -d services/project-agent/src/main/java/io/github/grandtheory/moss/projectagent && test -f services/project-agent/pom.xml`，`test ! -d core/project-agent`；检查 `services/project-agent/src/main` 同时存在搬入的 `domain`/`application`/`adapter/{dsh,filesystem,postgres}`/`harness` 源文件与资源（`db/migration/*.sql`、`dsh/moss-tool-guard.mjs`、`logback.xml`、`tool-catalog.json`），以及 `projectagent` 全部源码。
  2. 检查 `core/pom.xml` `<modules>` 不含 `project-agent`，但仍含 `domain`/`application`/`adapters`/`harness`/`portal`；`core/project-agent` 无文件；core 各模块 POM 不引用 `moss-project-agent` 或 `services/project-agent`。
  3. 检查 `services/project-agent/pom.xml`：parent 为 `org.springframework.boot:spring-boot-starter-parent:4.1.1`（不继承 `moss-parent`）；groupId `io.github.grandtheory`、artifactId `moss-project-agent`、version `0.1.0-SNAPSHOT`；含依赖 `cn.grandtheory:lattice-sdk:1.2.0` 与仓库 `https://maven.pkg.github.com/grandtheory/lattice`（id `github`）；含 spring-jdbc/HikariCP/postgresql/flyway/jackson/slf4j/logback 与测试依赖；**不含任何 `io.github.grandtheory:moss-*` core 依赖**；`spring-boot-maven-plugin` 主类 `ProjectAgentMain`；resources 将 `../../web/src/moss-model-router.mjs` 映射到 `dsh/`。
  4. 从仓库根运行 `mvn -B -ntp -f services/project-agent/pom.xml verify`：全部测试通过（不构建/不安装 core，不使用 core 反应堆）；运行 `mvn -B -ntp -f services/project-agent/pom.xml dependency:tree`，除根节点 `io.github.grandtheory:moss-project-agent` 外无任何 `io.github.grandtheory:moss-*`（尤其 core 坐标 `moss-domain`/`moss-application`/`moss-adapter-*`/`moss-harness`/`moss-portal`/`moss-parent`），且存在 `cn.grandtheory:lattice-sdk:1.2.0`。
  5. 检查产物 `services/project-agent/target/moss-project-agent-*.jar` 存在；无参运行 `java -jar ...` 到达配置校验错误并退出（`project-agent config error`，不连真实网关）；检查 jar 含 `BOOT-INF/lib/lattice-sdk-1.2.0.jar`、搬入资源与主类。
  6. 检查 `.github/workflows/ci.yml` 含 SDK 凭据配置与 `services/project-agent/pom.xml verify`；`.github/workflows/staging-build.yml` 两个 Maven 构建分别构建 portal（core）与 project-agent（service），jar 断言/上传路径为 `services/project-agent/target/moss-project-agent-*.jar`；`online-build.yml` 不引用 project-agent；`deploy/` 目标路径仍 `/srv/moss/staging/services/project-agent`、只引用 jar 文件名；构建/部署/脚本与描述现行架构的活跃文档中不得再把旧路径 `core/project-agent` 当现行路径（PRD/ADR/技术设计中的迁移前历史描述与历史版本目录除外）。
  7. 运行 `python3 scripts/check_docs.py` 退出 0；按 Q3 记录 `.dev-sop` 提议（由所有者确认更新，不在本 PR 自行修改）。
- 期望：目录/源码搬入完整；service 独立于 core 构建；依赖树无 core；旧目录/路径清理；CI/staging-build 路径更新；文档链接检查通过。

### T2 · Lattice SDK 1.2.0 入网、真实 WSS 与旧实现删除（A2）

- 前置：实现完成；SDK `WebSocketTransport` 可用；本机可用真实 loopback WebSocket（无需外网）；本地 Maven 能解析 GitHub Packages 的 `lattice-sdk:1.2.0`。
- 步骤：
  1. `grep`/文件检查 `services/project-agent/src` 不存在 `GatewayClient`、`JdkWebSocketTransport`、`GatewayTransport`、`GatewaySender`、`GatewayOutbound` 及自定义 WS 握手/帧编解码/心跳/重连实现；只通过 SDK `LatticeNode`/`JdkWebSocketTransport`/`CredentialProvider` 入网。
  2. 自动化 `ProjectAgentLatticeNodeTest`（重写自旧 `ProjectAgentGatewayClientTest`，使用 SDK `WebSocketTransport` 假实现）覆盖：
     - 首次连接带 `Authorization: Bearer <token>`；hello 字段完整断言（`v`/`type`/`agentId`/`agentType`/`protocolVersion`/`catalogVersion`/`description`/`instructions`/`displayName`/`runtimeRef` 前缀/`capabilitySummary`/`capabilities` 相等/14 operation 按目录顺序/metadata 含 packageVersion 与 domains/无 `listed`）；断言 hello JSON 不含 token（日志脱敏由代码审阅与 E2E 脚本 scrub 覆盖，未单独抓日志断言）；
     - `hello.ack` 建连、`connectionId`/`epoch`、心跳按 `hello.ack` 下发间隔/超时发送，缺 `heartbeat.ack` 超时断线并以新 epoch 重连重新 hello（断言重连后再次发送 hello 且 `hello` 帧数 ≥2）；
     - 旧 generation/epoch 迟到 `command`/`subscribe`/`catalog.request` 帧不产生处理/返回 `E_CONFLICT`（迟到 `heartbeat.ack` 由 SDK 代际匹配忽略）；
     - `hello.ack` 缺 `connectionId`/`epoch=0`/超长 `connectionId` 断线重连；`hello` error `E_UNAUTHORIZED`/`E_NOT_FOUND`/`E_UNSUPPORTED` 停止重连；
     - 远端 1013 断线指数退避重连；4400/4401/4403/4409 停止重连；缺 `heartbeat.ack` 超时（SDK 4408）断线并以新 epoch 重连（`helloHeartbeatAndReconnectWithNewEpoch`）；
     - 入站 >256KiB 文本帧断线重连（`ProjectAgentRealWebSocketTest`）；
     - `ProjectAgentRuntimeTest` 通过注入 SDK `WebSocketTransport` 验证 Runtime 装配、hello/建连/健康端口与关闭。
  3. 运行 `ProjectAgentRealWebSocketTest`（改为 SDK `LatticeNode` + SDK `JdkWebSocketTransport` + 内置 RawWsServer）验证真实 TCP/WS 握手、catalog/command 往返、断线重连新 epoch、旧 epoch command 返回 `E_CONFLICT`、超限入站帧重连。
  4. 若 T7 预发/本地网络可用，附真实 Lattice 服务握手连通证据（不记录 token）；日志/错误脱敏由代码审阅、测试断言与 E2E 脚本 scrub 共同覆盖（`hello` JSON、错误、健康响应断言不含 token）。
- 期望：Moss 无旧协议实现；SDK 假传输与真实 WS 测试全部通过；token 不出现在测试可断言的 hello JSON/健康响应/错误中（日志由代码审阅与 E2E scrub 覆盖）；重连/epoch fencing 与 v44 一致（含 SDK 1.2 的 4403 fatal 等归一化）。

### T3 · L0/L1/L2 契约零回归（A3）

- 前置：`services/project-agent` 可独立构建；内存 MossAssembly 夹具可用。
- 步骤：
  1. 运行迁移后的 `ProjectAgentConfigCatalogTest`：
     - 配置多实例 description/instructions、runtimeRef 默认、displayName 默认 `"Project Agent · <principalId>"`、描述 ≤1024 code points、instructions ≤32KiB、gateway URL 校验、token 文件 600、CLI/env 优先级；
     - `CatalogResponder` 通过 SDK `CatalogRequest` 调用：顶层 `sourceRef` 原值（含 `" main-agent:alice"` 不命中白名单）可见 14/默认 5/`*` 全 14/空默认 0；`headers`/`args` 内伪造 `sourceRef` 不生效；不可用时 `catalog` 抛 `IllegalStateException`（SDK 响应对应 `E_UNAVAILABLE` 见步骤 2 与 `catalogCommandAndSubscribeFrameRoutingAndHealthEndpoint`）；
     - 14 个描述符顺序、字段、schema/errors/examples/metadata 与 v44 一致（对照原清单/快照；确认 SDK catalog 校验通过）。
  2. 通过 SDK 假传输 + 真实 `CatalogResponder` 向后端发 `catalog.request`（`catalogCommandAndSubscribeFrameRoutingAndHealthEndpoint` 与 `sdkRealDispatcherCatalogUnavailableEnvelopeAndMalformedFrames`），断言 `catalog.response` 的 `requestId`/`connectionId`/`epoch`/`operations` 内容与过滤结果；`available=false` 时响应含 `error.code=E_UNAVAILABLE`、`message="operation catalog unavailable"`、`operations: []`；缺 `requestId` 返回 `error E_VALIDATION`；过期 epoch 返回 `E_CONFLICT` 由 `ProjectAgentRealWebSocketTest` 的命令/旧 epoch 路径与 SDK 前置校验覆盖。
  3. 校验 SDK `AgentProfile` 构造的 hello 与旧 `GatewayClient.hello` 字段等价：`ProjectAgentLatticeNodeTest.helloHeartbeatAndReconnectWithNewEpoch` 逐字段断言（`capabilitySummary`/`capabilities` 同值、14 operation 顺序、metadata、无 `listed`）；`sdkRealDispatcherCatalogUnavailableEnvelopeAndMalformedFrames` 断言真实 `CatalogResponder` 的 14/5 过滤与不可用响应。
- 期望：L0/L1/L2 字段、可见性与错误码零回归；已知字段加法差异有断言覆盖并在已知问题记录。

### T4 · L3 operation 与命令语义（A4）

- 前置：夹具 `ProjectAgentTestSupport.RecordingOutbound` 改为实现 `EventPublisher.EventSink`（记录 `StreamEvent`、可拒绝 publish），`RecordingSender` 改为模拟 SDK 1.2 命令入站校验/`beforeAck`/`handle`/ack-result-error 帧/afterResult 的测试驱动；`CommandDispatcher` 决策另由 SDK 假传输与单测覆盖。
- 步骤：
  1. 运行原 `ProjectAgentOperationsTest`、`ProjectAgentTurnTest`、`ProjectAgentAuditFixesTest` 中业务/幂等/取消/恢复/事件顺序用例（迁移后不改业务断言）：
     - 14 个 operation 成功/失败结果与错误信封、`sourceRef` 策略（默认 5 只读/白名单/`*`/空/伪造来源）；
     - `session.message.append` 幂等（同 requestId 同 message 重用、不同 message conflict）、会话串行 busy、超时无幽灵、取消/恢复/INTERRUPTED、产物/工具摘要/事件投影限制、todo 状态机/越权/审批事件。
  2. `ProjectAgentCommandDispatcherTest`（沿用 `RecordingSender` 模拟 SDK 入站 + 直接 `beforeAck`/`handle` 单测）覆盖：
     - 未知 op → 失败 `E_UNSUPPORTED`、body `accepted:false`、`error.code`/`retryable` 对应（ack+result 路径）；
     - 不可见 op → `E_FORBIDDEN` 且不泄漏结果；`headers` 伪造 sourceRef 无效；
     - 过期 deadline → 失败 `E_TIMEOUT`（retryable true）且不执行副作用；
     - 终态重投同 commandId+operation+sourceRef → `beforeAck` 返回 `resultOnly`（不 ack），缓存 body 不重复执行、不重挂 afterResult；同可见来源换 sourceRef/operation 经缓存冲突返回 `E_CONFLICT`（`commandReplayCacheRequiresSameSourceRefAndOperation`），不可见来源返回 `E_FORBIDDEN`、未知 op 返回 `E_UNSUPPORTED`（策略先于缓存）；执行中重投 → `beforeAck` 返回 `ackOnly`（不 handle/result）；
     - 并发窗口：首条已登记 `inProgress` 后，第二条直接进入 `handle` 走 `awaitInFlight` 等待同一 future、只执行一次；返回给等待者的 reply 剥离 `afterResult`（`CommandDispatcherInternalTest.withoutAfterResultStripsOnlyBusinessAfterResult` 验证成功/失败 reply 仅剥离业务 `afterResult`、保留 error/retryable），首次 reply 的 `afterResult` 只挂载一次（`concurrentWindowHandleDuplicateWaitsSameResultAndAfterResultFiresOnce`）；
     - 关闭窗口：`beginShutdown` 后新命令 `beforeAck` 返回 `resultOnly` 失败 `E_UNAVAILABLE`（无 ack），该 reply 计入 `activeCommands`，`awaitIdle` 等 `afterResult` 执行后返回 true（`shutdownResultOnlyStaysInFlightUntilAfterResultRuns`）；`beforeAck` 返回 `ACK_AND_HANDLE` 时即登记 `activeCommands` 与 admitted 请求，关闭后 `handle` 仍按原语义执行且 `awaitIdle` 等 `afterResult` 收口（`beforeAckAckAndHandleReservesShutdownUntilResultAfterResultRuns`）；缓存 `resultOnly` 分支在 DB 活性检查前计入 `activeCommands`；
     - 结果超预算返回既有 `E_VALIDATION` 消息与 `details.maxFrameBytes`（仅失败 error 有 details 时出现；失败 body 内完整 error 含 message/retryable/details）、重投返回同一缓存结果；成功/失败 `CommandReply` 构造与 `result()` 合并语义（body 内 `error` 保留完整 v44 字段，顶层 error 含 code/message/retryable）。
  3. 在 `ProjectAgentLatticeNodeTest` 的真实 `LatticeNode` + 真实 `CommandDispatcher` + 假传输下发送合法/失败 command（`catalogCommandAndSubscribeFrameRoutingAndHealthEndpoint`、`sdkRealDispatcherAfterResultOrderAndDuplicateDecisions`），断言 `ack` 帧 `accepted:true` 且早于 `result`；成功 `result.result.accepted/result/correlationId` 与 v44 一致；不可见来源项目创建返回失败 result 顶层 `error` 含 `code/message/retryable`、`result.error` 完整含 `code/message/retryable`；`session.message.append` 的执行中重投仅 ack、终态重投无 ack 仅 result、不重复事件/执行；SDK `afterResult` 释放的 `message.appended`/`turn.started` 事件帧排在 result 之后。
  4. 畸形 command 与兼容性差异：真实 SDK 假传输覆盖缺 connectionId/epoch → `error E_VALIDATION`、`deadlineAt` 非法/`headers` 非对象 → `error E_VALIDATION`（无 ack/result）；真实 loopback WS 覆盖新连接携带旧 connectionId/epoch command → `E_CONFLICT` 且不执行；缺 commandId、args 非对象、超长 commandId/correlationId 由 `RecordingSender` 模拟用例覆盖；缺 operation/args、小数/字符串 epoch 等其余 SDK 前置校验由 Lattice SDK 自带测试保证；4403/4400/4401/4409 fatal、hello error fatal 由 T2 用例覆盖。
- 期望：所有业务 operation/DP 语义与持久化用例通过；SDK 适配测试覆盖 `beforeAck` 三决策、ack/result/error、缓存/幂等/deadline/关闭/afterResult；差异项与设计表一一对应。

### T5 · 事件持久化、重放、严格 ack 与重连/重启（A5）

- 前置：搬入的 `InMemorySessionEventStore`/`WorkbenchEventService` 与 `EventPublisher`；SDK 假传输或真实 loopback WS；事件存储可直读验证。
- 步骤：
  1. 单元级（`ProjectAgentEventPublisherTest` 改写，通过 `EventReplayHandler.replay` 调用并注入内存 `EventSink` 记录 `StreamEvent`）：
     - 订阅 `sinceSeq=10` 从存储重放 10 之后全部事件，实时事件合并后序列严格递增、streamId 恒为 `session:<id>`；不可见 session 不重放；
     - 已存在历史流 `prepare`/乱序 `onEvent` 先不越序发送，等 subscribe 游标后按存储顺序重放（含 `turn.started`/`turn.ended` 重启补发）；超大 `sinceSeq` clamp 后不吞后续实时事件；
     - 提交顺序：后写入的高 seq 先触发 `onEvent` 时按存储顺序发送；`hold` 的事件及其后事件暂停，`release` 后按序发送；
     - 超限/不可序列化投影事件跳过并推进 `sentSeq`，后续不阻塞；`publish` 抛运行时异常（SDK 典型 `IllegalArgumentException`：重复/非递增/帧超限或传输状态异常）停止本轮不推进；`afterResult` 释放 hold 仍遵循 result→event；
     - `sink.isCancelled()` 在各批/每条前检查，取消后停止重放；同流并发订阅/实时经 `sendLock` 串行。
  2. SDK 集成级（`ProjectAgentLatticeNodeTest` + 假传输或 `ProjectAgentRealWebSocketTest`）：
     - 实时事件经 `LatticeNode.publish` 发出 `event` 帧（payload 信封含 `{type,payload}`、断言 `connectionId`/`epoch` 为当前代际）；收到合法 `event_ack{sequence 匹配}` 后重连不重发已确认事件（断言 ack 帧 `accepted=true`）；伪造 sequence/负序/小数/旧连接代际的 `event_ack` 被 SDK 忽略且 pending 保留；
     - 断线期间新事件经 `publish` 进入 SDK pending；重连 `hello.ack` 后按插入顺序补发未确认事件（evt-1 后 evt-2），已 ack 不重发；
     - 订阅重放经 `publish` 发出历史事件；取消标记在 `EventPublisher` 单元测试覆盖；SDK 集成测试覆盖订阅完成后 `unsubscribe` 不重复重放历史，取消/替换的 SDK 内部状态由 SDK 测试保证；
     - 超大投影事件不进入 SDK `publish` 且不阻塞后续；投影异常日志内容由代码审阅确认只记 session/seq/type 类名（未单独抓取日志断言）；
     - SDK pending 边界：用 `maxBufferedEvents=2` 的节点验证超出时 oldest 从 pending 驱逐、重连只按序补发最新未 ack 事件（`sdkPendingBufferHonorsMaxBufferedEventsBoundary`）；运行时配置 `10_000` 与 Gateway 窗口一致；超 10k 的旧未确认事件不再保证同进程/DB 补发，属已知边界（见已知问题与 TDD）。
  3. 进程重启持久化：`ProjectAgentPostgresPersistenceTest` 2 用例在 PostgreSQL 16 Testcontainers 验证重启后事件/轮次/幂等/标题/已读/todo 持久化与 `SessionRecovery` 补 `TURN_ENDED`（该测试不直接调用 `subscribe` 重放）；订阅游标重放与重启恢复由 `ProjectAgentAuditFixesTest` 内存重启用例及 T7 E2E 重启后 SSE 游标重放/增量事件验证；跨进程 DB 订阅重放的真实 Lattice 路径覆盖见 T7。
  4. 检查事件发送调用顺序：`EventRecorder` 先落库再 `publisher.onEvent`；`CommandReply.withAfterResult` 与 SDK 顺序测试覆盖 `ack → result → event`。
- 期望：事件先持久化、顺序、hold/release、投影上限/截断、取消重放、严格 ack、断线补发、跨进程重启与游标续传均有自动化断言；未跑的 PG 用例明确记录未执行与补跑位置。

### T6 · 配置、健康与安全边界（A6）

- 前置：`ProjectAgentConfig`、`HealthServer`、SDK 假传输已连接 `LatticeNode`。
- 步骤：
  1. 运行 `ProjectAgentConfigCatalogTest` 的配置/凭据权限/URL 校验用例（同 T3 步骤 1）；确认解析入口（`--agent-*`/`MOSS_PROJECT_AGENT_*`、instructions env file 优先级、token 仅 env/file）与 v44 一致。
  2. 健康端点测试（`ProjectAgentLatticeNodeTest.catalogCommandAndSubscribeFrameRoutingAndHealthEndpoint` 及相关断言）：启动 `HealthServer(agentId, 0, storesOk, node, closing, startedAt)`：
     - `GET /healthz` 200，字段 `status/agentId/gatewayConnected/connectionId/epoch/storesOk/startedAt` 与 `LatticeNode` 状态一致（已连接断言 connectionId/epoch；关闭中 `closing=true` → 503 `DOWN`；空闲未连接节点 `gatewayConnected=false`、connectionId/epoch 为 null 仍 200）；storesOk=false → 503 `DOWN`；
     - 仅绑定 `127.0.0.1`（代码审阅 `HealthServer` 绑定地址，E2E 通过 `127.0.0.1` 访问健康端点）；`/nope` 404、POST `/healthz` 405；响应不含 token/model key/内部路径。
  3. 安全回归：断言 hello JSON/health 响应/错误中不出现 `secret-token`（日志经代码审阅与 E2E scrub 覆盖）；`sourceRef` 只认顶层原值（catalog 用 `CatalogRequest.sourceRef()`、command 用 `NodeCommandRequest.sourceRef()`），headers/args/callback 伪造无效；非回环纯 `ws://` 与 `ws://127.1` 被拒、`wss://` 接受、省略/`/` 路径归一为 `/ws/agent-gateway`（`ProjectAgentConfigCatalogTest`）；`ProjectAgentArchitectureTest` 通过（含内层不依赖 SDK 的规则）。
- 期望：配置解析与限制、健康响应/错误码/绑定、凭据保护与安全边界零回归。

### T7 · 真实端到端验收（A7）

- 前置：按 v44 T9 环境准备真实 PostgreSQL（独立库）+ 可用 Lattice Agent Network 服务（本地 Lattice 服务或预发等价；不改服务端）；构建新 `services/project-agent` 可执行 jar + 确定性假 DSH 脚本（复用 `scripts/acceptance` 与 `ProjectAgentFakeDshMain`）；不把 token/密钥写入仓库。
- 步骤：
  1. 启动 PostgreSQL；启动 Lattice 服务（本地/预发等价），准备管理 token/调用方 token/另一调用方 token；
  2. 注册 `moss.project-agent` 实例并签发实例凭据（脚本管理面，不落仓）；用新 jar 启动 Project Agent（`--agent-*`、真实 DSH 假进程/可控假 DSH、健康端点；本地 E2E 使用 `ws://` loopback；`wss://` 由配置校验与 SDK 传输测试覆盖，真实 wss 端点待预发/部署环境复核）；
  3. 运行 `scripts/acceptance/v44-project-agent-e2e.mjs`（必要时仅改启动命令/jar 路径/证据目录，不改 HTTP/WS 协议断言），覆盖发现/list/describe/help、14 op 摘要与单 op、`sourceRef` 未授权默认 5 只读、command `ack/result`/错误信封、`session.message.append` 幂等、DSH 轮次/工具事件/`turn.ended`、SSE 事件顺序与 cursor 重放、取消、重启后 epoch/恢复 `INTERRUPTED`/幂等/持久化、健康端点；
  4. v46 关注点分工：E2E 脚本覆盖发现/help/command/SSE 顺序与游标/取消/重启新 epoch/持久化/幂等/`sourceRef` 只读（62 断言）；重连未确认事件补发与严格 ack、订阅重放、旧 epoch 迟到帧拒绝、终态/执行中重投帧形状由 `ProjectAgentLatticeNodeTest`/`ProjectAgentRealWebSocketTest` 自动化覆盖；证据（jar sha256、服务版本、Flyway 版本、sessionId、事件序列样本）写到 `/private/tmp/moss-v46-acceptance/`（不入库、不打印 token）。
- 期望：E2E 脚本全部断言通过、0 失败；关键协议行为与 v44 契约一致；证据完整且脱敏。本地已执行真实 Lattice server jar + PostgreSQL 16 独立库 + 新 jar，`ws://` loopback；未单独在本地执行 `wss://` 端到端（记入已知问题）。

### T8 · 文档、架构守卫、全量验证与循环审计（A8）

- 前置：实现与测试完成；C3 已确认开放问题；`.dev-sop/profile.md` 更新由所有者完成（agent 只提议）。
- 步骤：
  1. 新增 ADR 0049（标题记录迁入 `services/`、core 源码搬入/去 core 依赖、嵌入 Lattice SDK 1.2.0 与对 ADR 0047 的替代）。编号：v45 工作区已有未提交的 `0048-main-agent-and-binding-aggregation.md`，v46 使用 `0049`；`python3 scripts/next_number.py --claim 0049` 在当前工作区因本 ADR 已存在返回 1 属预期，已人工确认整个合并后范围只占用 0048（v45）与 0049（v46）。
  2. 更新 `docs/architecture/overview.md`、`docs/architecture/code-map.md`、`docs/architecture/agent-collaboration/ROADMAP.md` 的目录/依赖/入网客户端描述与 v46 状态；检查无重复事实源、历史版本文档路径标注保留。
  3. 运行 `python3 scripts/check_docs.py`（扫描范围含 `services/`）；检查 `git status` 无 `target/`/生成物/密钥/token；检查旧路径仅作为迁移历史/对比描述出现、构建/部署/脚本不再引用旧路径；运行 `python3 scripts/next_number.py`。
  4. 运行全量验证：`mvn -B -ntp -f services/project-agent/pom.xml verify`（独立，不构建 core）与 `mvn -B -ntp -f core/pom.xml verify`（core 保留模块回归）；确认 CI 绿（含 SDK 凭据配置、service/core 构建、PG 测试断言、isolation probe、web/egress/nginx render 测试）。
  5. 运行 `skmr skill invoke lijinzhao/code-audit` 循环审计（至少 2 轮，覆盖代码正确性、规格一致、文档引用、构建/CI、测试真实性、凭据安全），记录全部 blocker/high/medium 处理；无 blocker/high 才收口。
- 期望：文档与 ADR 完整、链接/编号检查通过；service 与 core 构建测试全绿；CI 绿；循环审计无 blocker/high；PR 五节（改了什么/关卡清单/证据/没做什么/已知问题）齐全，工作区无生成物/密钥。

## 环境与数据

- **本地**：JDK 25（实测 OpenJDK 25.0.4.1）+ Maven 3.9.16；Node 24（web/render 与 E2E）；Docker 可用（Testcontainers PostgreSQL 16 用例按 profile 执行；不可用记为未执行，不冒充通过）；真实 WS 测试仅 loopback，无需外网。
- **SDK 制品环境**：`cn.grandtheory:lattice-sdk:1.2.0` 已发布到 GitHub Packages（`https://maven.pkg.github.com/grandtheory/lattice`，Publish SDK run `52070726376`）；本地 `~/.m2/settings.xml` server id `github`；CI 使用 `secrets.LATTICE_PACKAGES_TOKEN`（回退 `github.token`）配置 Maven server；不提交 SDK 二进制/凭据。
- **数据**：单元/内存夹具全部使用临时字符串、临时目录与 `InMemorySessionEventStore`；PostgreSQL 用例使用 Testcontainers 临时库；E2E 使用独立临时库/容器与 `/private/tmp/moss-v46-acceptance/`，测试后清理；不写仓库任何 token/密钥。
- **CI**：`.github/workflows/ci.yml` 与 `staging-build.yml` 需新增/调整 Lattice SDK 凭据配置和 `services/project-agent` 独立构建；PR 要求 CI 全绿，并保留既有 PG 测试执行断言、isolation probe、web/egress/nginx render 测试。
- **依赖/前置**：Lattice SDK 1.2.0 已发布；Moss v44 Project Agent 实现与 v43/v44 契约存在；core 暂留（源码重复）；v45 工作区未提交，ADR 编号按实际占用处理。

## 结果

| 用例 | 结果 | 命令 / 证据摘要 |
|---|---|---|
| T1 目录/独立构建/CI 路径 | 通过 | `mvn -B -ntp -f services/project-agent/pom.xml verify`：**89 tests，0 failures/errors，0 skipped，BUILD SUCCESS**；`dependency:tree` 除根节点 `moss-project-agent` 外无 `io.github.grandtheory:moss-*`、含 `cn.grandtheory:lattice-sdk:1.2.0`；jar `services/project-agent/target/moss-project-agent-0.1.0-SNAPSHOT.jar` sha256 `5dde929888b619659aaa722598cbaa98c8d8f201449c170e00976b7c8cd627e1`，含 `BOOT-INF/lib/lattice-sdk-1.2.0.jar`、搬入迁移/插件/配置资源；`core/pom.xml` 保留模块 `mvn -B -ntp -f core/pom.xml verify`：577 tests（1 skipped 既有），0 failures/errors，BUILD SUCCESS（本轮最新改动仅在 service，core 未改）；`check_docs.py`（扫描范围已含 `services/`）通过；`staging-build.yml`/`ci.yml` 路径与凭据配置已更新。 |
| T2 Lattice SDK 入网/真实 WSS | 通过 | `ProjectAgentLatticeNodeTest` 13 tests（hello 全字段/`capabilitySummary`=`capabilities`/无 `listed`/metadata/hello JSON 无 token、心跳/超时重连再次 hello 新 epoch、`hello.ack` 非法重连、hello error `E_UNAUTHORIZED`/`E_NOT_FOUND`/`E_UNSUPPORTED` fatal、4400/4401/4403/4409 fatal、1013 重连、握手超时、超长 connectionId、catalog/command/subscribe/health、严格 event_ack/断线补发、订阅重放、pending 驱逐边界、真实调度器帧校验/afterResult/重投）；`ProjectAgentRealWebSocketTest` 2 tests（SDK `JdkWebSocketTransport` 真实 loopback 握手/catalog/command/重连旧 epoch `E_CONFLICT`/超限入站帧重连）；`ProjectAgentRuntimeTest` 1 test（注入传输装配/健康端口/关闭）；源码无旧 Gateway 实现，架构测试断言旧类不存在。 |
| T3 L0/L1/L2 契约 | 通过 | `ProjectAgentConfigCatalogTest` 4 tests（配置/凭据 600/URL 归一与回环规则含 `ws://127.1` 拒绝、`wss://` 接受、路径归一、14 描述符、`sourceRef` 过滤）；`ProjectAgentLatticeNodeTest.helloHeartbeatAndReconnectWithNewEpoch` 逐字段断言 hello（`runtimeRef` 前缀、`displayName`、domains/operations 顺序、metadata）；`catalogCommandAndSubscribeFrameRoutingAndHealthEndpoint` 断言真实 `CatalogResponder` 的 14 操作、`connectionId`/`epoch`、不可用 `E_UNAVAILABLE`+`operation catalog unavailable`+`operations: []`、缺 `requestId` `E_VALIDATION`；`sdkRealDispatcherCatalogUnavailableEnvelopeAndMalformedFrames` 断言真实 SDK 调度器下 14/5 过滤与 catalog 不可用信封。 |
| T4 L3 operation/命令语义 | 通过 | `ProjectAgentOperationsTest` 7、`ProjectAgentTurnTest` 6、`ProjectAgentCommandDispatcherTest` 7（含并发窗口 `awaitInFlight`/afterResult 只执行一次、关闭窗口 `resultOnly` 计入 `activeCommands`、`beforeAck` 返回 `ACK_AND_HANDLE` 时即登记 active/admitted 且关闭后仍按原语义执行并等 `afterResult` 收口）、`ProjectAgentAuditFixesTest` 38（含结果预算 `details.maxFrameBytes=262144` 与缓存重投）、`CommandDispatcherInternalTest` 1（`withoutAfterResult` 仅剥离业务 `afterResult`）；`ProjectAgentLatticeNodeTest` 真实 SDK+真实 `CommandDispatcher` 验证 `ack(accepted:true)→result`、成功/失败信封、`afterResult` 后 `result→event` 顺序、执行中重投 `ackOnly`、终态重投 `resultOnly` 无 ack；真实 SDK 假传输验证畸形 `deadlineAt`/非对象 `headers` 返回 `error E_VALIDATION` 且无 ack/result。 |
| T5 事件与重放 | 通过（边界已记录） | `ProjectAgentEventPublisherTest` 3 tests（重放合并、publish 拒绝重试、取消重放）；`ProjectAgentAuditFixesTest` 事件顺序/hold/release/超大跳过/游标/重启补发/取消；`ProjectAgentLatticeNodeTest` 严格 `event_ack`（伪造/负序/小数/旧 epoch 忽略）、事件帧 `connectionId`/`epoch` 断言、ack 帧 `accepted=true`、断线期间 publish 进入 pending 后按序补发（evt-1→evt-2）、ack 后不重发、订阅重放、`maxBufferedEvents=2` 驱逐边界；`ProjectAgentPostgresPersistenceTest` 2 tests 在 PostgreSQL 16 Testcontainers 执行通过（验证持久化/恢复/重启幂等，不直接调用 subscribe）；跨进程订阅游标重放与重启增量由 T7 E2E 验证。 |
| T6 配置/健康/安全边界 | 通过 | 配置解析/凭据 600/URL 校验与 SDK 一致（`ProjectAgentConfigCatalogTest`）；健康端点 200/503/404/405、字段与 `LatticeNode` 状态一致（已连接 connectionId/epoch；closing=true→503；空闲未连接 gatewayConnected=false、connectionId/epoch 为 null 仍 200）、响应不含 token（`ProjectAgentLatticeNodeTest.catalogCommandAndSubscribeFrameRoutingAndHealthEndpoint`）；绑定 `127.0.0.1` 由代码审阅与 E2E 访问确认；`ProjectAgentArchitectureTest` 5 tests（无循环、内层不依赖 projectagent/Lattice SDK、legacy Gateway 已删）；`ProjectAgentRuntimeTest` 装配/关闭；E2E 证据脚本 scrub token。 |
| T7 真实端到端 | 通过（本地 ws loopback；wss 未单独执行） | 本地真实 Lattice server jar（lattice repo v1.2.0 worktree，sha256 `580c56afcb812c9dbf49b4b68eb6590f45b5523d9e232067962753360cc0fcc0`）+ 本地 PostgreSQL 16 独立库 + 新 `services/project-agent` jar（sha256 `5dde929888b619659aaa722598cbaa98c8d8f201449c170e00976b7c8cd627e1`）+ 假 DSH：`node scripts/acceptance/v44-project-agent-e2e.mjs` → **PASS 62 passed / 0 failed**；证据 `/private/tmp/moss-v46-acceptance/v44-e2e-v46lat1227152235.json`（agentId `agent-project-v46lat1227152235`，health `epoch=1`/`gatewayConnected=true`，重启后 `epoch=2`，SSE sequence `2..6` 严格递增，metadata 记录 Project Agent/Lattice jar sha256）。另对原本地 `services/agent-network` 0.1.0-SNAPSHOT 服务也跑过同脚本 PASS 62/0（`v44-e2e-v46e2e1227150237.json`，对应前版 jar）。未把 token 写入仓库/输出。`wss://` 配置校验与 SDK 传输测试通过，真实 wss 端点待预发/部署环境复核。 |
| T8 文档/守卫/验证/审计 | 通过（CI 绿） | ADR 0049、架构文档/ROADMAP/README（含旧调研 HTML 标为历史资料）更新，`check_docs.py` 通过、`next_number.py` 下一个 0050；`services` verify 89/0、`core` verify 577（1 skipped）0 fail、此前 web 385/0、egress/nginx render 通过；循环审计共 **2 轮**、**无 blocker/high**：第 1 轮 high/medium 已逐条修复（ADR 编号冲突→0049、code-map、pending 驱逐文档边界、并发窗口 afterResult、关闭窗口结果计数、缓存锁外活性检查、URL 校验对齐、测试/文档缺口、roadmap 版本号、check_docs 含 services、headers 兼容表修正）；第 2 轮 medium/low 已修复（`ACK_AND_HANDLE` 关闭窗口预留与缓存分支计数、`withoutAfterResult` 测试、配置/健康/`wss` 断言、文档与测试方案口径对齐、docs README 权威说明），PR #91 CI 绿：`verify` pass（run 52083152267，3m27s，含 service/core/agent-network 构建与 PG 断言；期间修复 `setup-java` 写 `${env.LATTICE_PACKAGES_TOKEN}` 需 job 级环境变量并同步 `staging-build.yml`）。 |

## 已知问题

- **所有者已确认（2026-12-27）**：Q1 仅搬 core `src/main` 与资源、不搬 core 测试；Q2 CI 使用 `secrets.LATTICE_PACKAGES_TOKEN` 并回退 `github.token`（secret 由所有者配置，缺失且 `github.token` 无 `read:packages` 时 service 构建无法解析 SDK，属部署前置）；Q3 `.dev-sop` 由所有者更新，本单元不直接改；Q4 接受 SDK 1.2 兼容性差异（见 [技术设计](technical-design.md)「兼容性差异」表）；Q5 实时与回放统一经 `LatticeNode.publish`。
- **SDK 1.2 兼容性差异（已接受，详见技术设计表）**：gateway URL 回环判定与路径归一对齐 SDK（仅 `localhost`/四段 `127.*`/`::1` 可 `ws://`，空/`/` 路径归一为 `/ws/agent-gateway`，使用 `ws://127.1` 或解析到回环的主机名等旧写法需改用 `wss://` 或字面回环）；非法 `deadlineAt`/畸形命令帧（含非对象 `headers`）由 SDK 前置返回 `error E_VALIDATION` 不 ack；关闭窗口新命令走 `resultOnly` 失败 `E_UNAVAILABLE`（无 ack/error 帧）；失败 `result` 顶层 `error` 附带 `retryable`（body 内保留完整 v44 error）；catalog 不可用响应含 `operations: []`；结果帧预算预留 1KiB headroom；`StreamEvent` 身份字符串 trim；pending 上限 10,000；4403 与 `hello` 阶段 `E_UNAUTHORIZED`/`E_NOT_FOUND`/`E_UNSUPPORTED` 也停止重连。
- **SDK 1.2 已知边界（记录接受，需修复时在 Lattice 仓库另立版本）**：超过 `maxBufferedEvents=10_000` 时 oldest 未确认事件被 SDK pending 驱逐，本进程内不会重发，`EventPublisher.replay` 也不会以低于 `sentSeq` 的游标从 DB 补发（跨进程 DB 重放仍受 Gateway 已接受更高 seq 约束）；重连 `flushPendingEvents` 与 `publish` 存在低概率时序竞争；`flushPendingEvents` 在传输接收线程同步持 `eventLock` 发送；Gateway `event` error 帧会移除 pending，Moss 不自动重试。
- **`.dev-sop` 更新提议（仅提议，由所有者改）**：`profile.md` 命令表增加 `mvn -B -ntp -f services/project-agent/pom.xml verify`（独立构建）；`audit.md` 第 6 关验证增加同命令；环境说明补充 GitHub Packages `read:packages` 凭据（本地 `~/.m2/settings.xml` id `github`，CI secret `LATTICE_PACKAGES_TOKEN`）。
- core 与 `services/project-agent` 在 v46 后源码暂时重复；core 保留给 portal，后续删除/迁移由所有者另立单元。
- T7 的 v44 E2E 脚本本身不校验全部 v46 新增协议细节（终态/在途重投帧形状、严格 ack/非法 ack、断线 pending 顺序、驱逐边界）；这些由 `ProjectAgentLatticeNodeTest`/`ProjectAgentRealWebSocketTest`/`ProjectAgentEventPublisherTest` 自动化覆盖，脚本未改协议断言。
- 本地 T7 以 `ws://` loopback 运行；真实 `wss://` 端点需在预发/部署环境复核（配置校验接受 `wss://` 且 SDK 传输层已有真实 WS 测试，但未直接跑 wss 端到端）。
- 编号: v45 工作区已有未提交 ADR 0048，v46 ADR 使用 0049，合并两者不冲突。
