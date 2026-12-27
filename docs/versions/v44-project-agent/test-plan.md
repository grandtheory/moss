# v44 · Project Agent 测试方案

> 状态：**方案已确认并完成实现与自动验证（2026-12-26）**。需求：[prd.md](prd.md) · 接口契约：[outbound-api-contract.md](outbound-api-contract.md) · 技术设计：[technical-design.md](technical-design.md) · ADR：[0047](../../decisions/0047-project-agent-instance-boundary.md)
>
> 结果约定：逐项填写「通过 / 失败 / 未执行」，附命令与证据摘要；未执行不得写成通过。当前 T1–T9 通过（T5.6 恢复单测 + 本地进程级崩溃/重启恢复、T5.7 真实 DSH 单轮探针已补跑通过；真实 DSH 模型轮次中强杀为可选额外场景，未单列）；T10 通过（含 3 轮四路循环审计 + 第 4 轮正确性专项复核并修复后复跑；所有者 C4 已确认，v42 事件通道已知边界接受，见 §4）。

## 1. 验收映射

| PRD 验收 | 用例 | 覆盖点 |
|---|---|---|
| A1 实例接入 / L0/L1 配置化 / L2 / 健康 | T1、T2、T9 | hello、可配置 description/instructions、catalog、health、重连 |
| A2 operation catalog 完整且遵循 v43 | T3、T9 | 14 个 descriptor、schema/错误/示例/metadata、help 列表/单 op |
| A3 复用 Task/Session/Attention | T4、T6 | CRUD、归属隔离、归档规则、V14 迁移、重启持久化、无第二套表 |
| A4 DSH 执行 / 取消 / 事件续传 | T5、T9 | 异步受理、turn/tool 事件、cancel、subscribe 重放、重启恢复 |
| A5 todo 状态机 / 越权 / 非法状态 | T6、T9 | Attention 策略/去重/迁移/命名空间/错误码 |
| A6 Gateway 客户端可靠 / 幂等 / epoch | T1、T5、T7 | heartbeat、重连 epoch、ack/result、commandId 去重、requestId 幂等、订阅重放 |
| A7 sourceRef 与安全边界 | T2、T8 | allowlist/default/空/匿名、自报来源忽略、密钥不入日志、路径边界 |
| A8 E2E 与文档 | T9、T10 | 本地真实服务端到端 + 全量验证 + 文档/ADR/审计 |

## 2. 环境与数据

### 2.1 自动化测试（CI 与本地）

- 工具：JDK 25、Maven 3.9+、Docker/Colima（Testcontainers PostgreSQL 16/17；本机如用 Colima 需设置 `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock`、`TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`、`TESTCONTAINERS_RYUK_DISABLED=true`）。
- 核心回归：`mvn -B -ntp -f core/pom.xml verify`（包含 `domain`/`application`/`adapters`/`harness`/`portal`/`project-agent` 与既有 PG 测试）。
- 网络回归：`mvn -B -ntp -f services/agent-network/pom.xml verify`（v42/v43 既有 78 个测试不回归）。
- 项目测试数据：
  - 内存模式：`MossConfig` 的 `database=null`（`InMemory*` store）+ 测试用可控 DSH 进程（`--dsh-command` 注入 project-agent 测试源内的 `ProjectAgentFakeDshMain`；支持 `happy`、`slow`、`tool`、`error`、`crashAfterStart` 等场景，JSON-RPC stdio 协议与 `FakeDshMain` 一致）。
  - PostgreSQL 模式：Testcontainers 临时库；迁移从空库跑到 V14，另用重启场景（关闭 `MossAssembly` 后重新 open 同一库/同一数据目录）验证会话标题/已读游标/事件/幂等记录持久。
  - 假 Gateway：`GatewayTransport` 内存帧对做确定性状态机测试；另用测试源内自研 `RawWsServer`（真实 TCP/WebSocket 帧服务端，回环 `ws://`，不含 TLS）验证 `JdkWebSocketTransport` 的真实 WebSocket 握手/`hello`/`catalog.request`/`command`/重连与旧 epoch 拒绝。
- 清理：测试临时目录用 JUnit `@TempDir` / Testcontainers 生命周期自动回收；不触碰本机其他容器或生产数据。

### 2.2 本地真实服务端到端（T9）

- 组成：
  1. 本地 PostgreSQL（与 v43 验收相同的独立临时库/容器，库名如 `moss_project_agent_acceptance`）；
  2. `services/agent-network` 可执行 jar（本地端口，如 18091；启用 admin token 与 caller token；独立库 `moss_agent_network`）；
  3. `core/project-agent/target/moss-project-agent-*.jar`（本地 `--agent-network-ws-url ws://127.0.0.1:18091/ws/agent-gateway`、独立 storageRoot、`--db-url/--db-user/--db-password` 指向临时库、`--dsh-command` 注入确定性假 DSH，或按需配置真实 DSH）；
  4. 本地验收脚本 `scripts/acceptance/v44-project-agent-e2e.mjs`（Node 22+，使用 `fetch`/SSE，不写仓库密钥）。必需环境变量：`ADMIN_TOKEN`、`CALLER_TOKEN`、`OTHER_CALLER_TOKEN`、`AGENT_ID`、`AGENT_DESCRIPTION`、`AGENT_INSTRUCTIONS`、`PROJECT_AGENT_CMD`、`PROJECT_AGENT_HEALTH_URL`；可选：`NETWORK_URL`（默认 `http://127.0.0.1:18091`）、`CALLER_SOURCE_REF`（默认 `main-agent:e2e`）、`EVIDENCE_DIR`、`E2E_PREFIX`、`E2E_META`、`E2E_VERBOSE`。实例凭据由脚本调用管理面签发后注入子进程环境，不从文件/仓库读取；`E2E_META` 为 JSON 对象，原样写入证据 `metadata`（用于记录 jar sha256、网络层/Flyway 版本、表数量等）。
- 数据隔离：所有 agentId、instance、token、数据库、storageRoot 均带唯一前缀（如 `v44-e2e-<timestamp>`）；验收结束将实例 `revoked` 或 `listed=false` 并保留/清理临时资源需所有者确认后再执行删除。
- 证据：脚本输出逐步 JSON 断言与最终计数（passed/failed）；证据 `metadata` 通过 `E2E_META` 记录 jar sha256、网络层版本、DB Flyway 版本与事件样例等；保存到 `/private/tmp/moss-v44-acceptance/`（或所有者指定路径），不提交密钥。

## 3. 用例

### T1 · 实例配置、L0/L1 配置化与 hello/重连（自动化，对应 A1/A6）

**T1.1 配置校验与多项目配置**
- 前置：准备两套不同 `agentId`/`description`/`instructions` 的 `ProjectAgentConfig` 参数（如 GrandTheory 与 Moss 项目）。
- 步骤：解析配置；分别构造 `hello` 帧；再测试缺失/空白/超长（description 1025 code point、instructions >32 KiB、token 空）配置。
- 期望：合法配置通过且两套 `hello.description`/`instructions` 各不相同；`agentType="moss.project-agent"`、`protocolVersion="v1"`、`catalogVersion="v1"`、`capabilitySummary` 含 `project/session/todo/streaming` 布尔键与 14 个 operations；非法配置启动失败且错误信息不含 token 值。

**T1.2 hello / hello.ack / 心跳**
- 前置：内存 fake `GatewayTransport`，`hello.ack` 返回 `heartbeatIntervalMs=50`、`heartbeatTimeoutMs=150`、`connectionId/epoch`。
- 步骤：启动 `GatewayClient`；等待 `hello.ack`；等待至少 2 次 `heartbeat`；不回 `heartbeat.ack`（或超时后断开）观察重连；再正常回 ack。
- 期望：客户端先发 `hello` 且包含非空 description/instructions；收到 ack 后按间隔发 `heartbeat`；未 ack 超时后进入重连并重新 `hello`，新 epoch 更新；旧 epoch 回调被丢弃。

**T1.3 断线重连与 fatal close**
- 前置：fake transport；`hello.ack` 首次 epoch=1，重连 epoch=2。
- 步骤：断开连接；重连；分别模拟 close 4401/4400/4409 与 4408/1013。
- 期望：普通断开/4408/1013 按退避重连并发送新 `hello`；4401/4400/4409（SUPERSEDED）不再自动重连并记录告警；重连后 `connectionId/epoch` 为 2，旧 epoch 的待发送/迟到帧不再发送。

### T2 · L0/L1/L2 help 与 `sourceRef` 过滤（自动化 + T9 联调，对应 A1/A2/A7）

**T2.1 catalog.request 过滤与完整描述符**
- 前置：`SourceRefPolicy` 配置 `allowedSourceRefs="main-agent:alice"`，默认 5 个只读 operation；`CatalogResponder` + fake transport。
- 步骤：分别以 `sourceRef="main-agent:alice"`、`sourceRef="other"`、缺失 sourceRef、`sourceRef=""`、`headers={"sourceRef":"main-agent:alice"}`、`args.x-source-ref` 发送 `catalog.request`；也测试 `allowedSourceRefs="*"` 与 `defaultOperations=""`。
- 期望：alice 得到 14 个完整 `OperationDescriptor`（顺序与 `outbound-api-contract.md` §4.2 固定一致，含 schema/errors/examples/metadata）；other/缺失/空串得到默认 5 个只读（`project.list`,`project.get`,`session.list`,`session.get`,`todo.list`）；headers/args 伪造不改变结果；`*` 得到 14 个；空默认得到 `operations:[]`；`requestId/connectionId/epoch` 原样回显。

**T2.2 网络 `/help` 摘要与单 operation**
- 前置：T9 本地网络或 v43 网络层契约测试环境。
- 步骤：调用 `GET /api/v1/agents/{agentId}/help`；再调用 `?operation=session.message.append`；再调用不可见/不存在 operation。
- 期望：列表返回 `OperationSummary[]`（含 14 个可见 field，不含 input/output schema）；单 operation 返回完整 descriptor；`sourceRef` 过滤与 Project Agent 返回一致；不可见/不存在返回 404 `E_NOT_FOUND`；离线返回 503，5 秒超时返回 504（v43 既有行为）。

**T2.3 实例离线/关闭时 catalog 错误**
- 前置：关闭中/未加载 catalog 的 fake responder。
- 步骤：发送 `catalog.request`。
- 期望：返回 `catalog.response.error` 对象（`code=E_UNAVAILABLE`，message 非空），不抛异常、不发送残缺 operations。

### T3 · 14 个 operation 契约完整性（自动化，对应 A2）

**T3.1 描述符字段与 schema 结构**
- 步骤：读取 `ProjectOperationCatalog` 输出；校验数量/名称/`version=v1`/`sideEffect`/`requiredActions`/`idempotent`/`timeoutMs`/`errors`/`examples`/`metadata`；校验每个 `inputSchema`/`outputSchema` 为 object 且含 `type:"object"`、`properties`、`additionalProperties:false`；校验 `examples` 为可解析 JSON 对象字符串。
- 期望：恰好 14 个不重名 operation，字段齐全合法；每个 operation 的 errors 列表包含该 operation 的主要错误码（与契约一致，`session.message.append` 含 `E_PROJECT_NOT_FOUND`）；所有 `idempotent` 为布尔值（`session.message.append=true`、`todo.create=false`）；async 标记（`session.message.append`/`session.cancel`）与 metadata 正确；列表 inputSchema 的 `cursor` 为 nullable string。

**T3.2 参数校验矩阵**
- 步骤：对每个 operation 分别提交：缺少必填字段、字段类型错误、未知额外字段（含 `args` 内自报 `sourceRef`）、超长/空白字符串、越界 `limit`/非法/跨过滤条件 `cursor`、无效 enum、非对象 `args`；以及未知 operation 名。
- 期望：全部返回 `E_VALIDATION`（未知 operation 返回 `E_UNSUPPORTED`），`result.error.code/message` 与 `result.result.error.retryable=false` 一致；`details` 只含字段名/约束等可公开诊断信息；不会执行任何副作用。

**T3.3 错误信封与网络层兼容**
- 步骤：通过 fake gateway 触发一次业务失败（如 `E_SESSION_BUSY`）；检查发出的 `result` 帧顶层 `error{code,message}` 与 `result.result.error{code,message,retryable,details}`；模拟网络层 `CommandOutcome` 映射。
- 期望：网络层得到 `status=FAILED`、`errorCode`/`errorMessage` 与顶层一致，`result` 对象保留结构化错误与 `retryable/details`；成功 result 不带 `error`。

### T4 · Project / Session / Todo 模型复用与持久化（自动化，对应 A3）

**T4.1 project.list/get/create**
- 前置：内存 `MossAssembly` + `ProjectAgentOperations`。
- 步骤：创建 3 个项目（title/description/instructions 含空白归一、超 8000 code point 失败）；`project.list` 分页（limit=2，cursor 续页）；分别用 `archived=all/hide/only` 查；`project.get` 不存在/跨 Principal。
- 期望：按 `updatedAt desc, projectId asc` 稳定分页，无重复/漏项；`relativePath` 恒为 `tasks/<projectId>`；归档过滤正确；超限/空白 title 返回 `E_VALIDATION`；不存在/跨 Principal 返回 `E_PROJECT_NOT_FOUND`。

**T4.2 session.list/get/create/rename/markRead**
- 前置：项目 & MAIN；若干 Worker 会话（含不同 `lastActiveAt`）；对某会话写入事件若干条。
- 步骤：`session.create` 设/不设 title；`session.list`（带/不带 projectId，分页）；`session.get`；`session.rename`；`session.markRead`（省略/指定 upToSequence/回落值/超出 latest）；检查 `SessionView.lastReadSequence`/`unread`/`lastEventSequence`。
- 期望：创建返回事件写入前快照 WORKER、`parentSessionId=MAIN`、`status=ACTIVE`、`lastReadSequence=0`、`lastEventSequence=0`（随后 `session.get` 可见 `session.created`）；列表排序与分页稳定；无 projectId 时包含 MAIN（projectId=null）；rename 更新 title 并持久；markRead 只增不减、clamp 到 latest、重复省略 `upToSequence` 幂等无新事件、并发不回落、`session.read` 事件不导致 `unread=true`；`session.read` 事件 payload 正确；不存在的 session 返回 `E_SESSION_NOT_FOUND`。

**T4.3 归属隔离与归档限制**
- 前置：两个 Principal（可用两套 identity/scope）；已归档项目。
- 步骤：用 Principal A 的实例访问 Principal B 的 project/session/todo ID；向已归档项目创建会话/追加消息；`session.get` 其他 scope。
- 期望：跨 Principal 全部按对应 `E_*_NOT_FOUND` 返回（不泄露存在性）；项目不存在/非本 Principal 时 `session.message.append` 返回 `E_PROJECT_NOT_FOUND`；归档项目 `session.create`/`session.message.append` 返回 `E_PROJECT_ARCHIVED`。

**T4.4 PostgreSQL V14 迁移与重启持久化**
- 前置：Testcontainers PostgreSQL 空库；`PostgresMigrationTest` / 新增 project-agent PG 集成测试。
- 步骤：Flyway 迁移空库到 V14；检查 `sessions` 列/约束/旧行默认值；创建项目/会话、rename、markRead、追加事件、设置 todo；关闭 `MossAssembly`（同一库/同一 storageRoot）后重新装配并读取。
- 期望：`sessions.title`、`sessions.last_read_seq` 列存在且默认 `0`；既有表/索引/约束不变；重启后 title/lastReadSeq/project/session/todo/事件全部保留；不新增任何表。

### T5 · DSH 轮次执行、事件流、取消与恢复（自动化，对应 A4/A6）

**T5.1 message.append 异步受理与轮次事件**
- 前置：`MossServer` + 可控假 DSH（`happy` 场景，发 `turn/start`、`assistant/message`、`turn/end`，可配置 `tool/call`/`tool/result`）；fake gateway 记录帧；测试用 `ProjectAgentOperations`/`SessionTurnRunner`。
- 步骤：调用 `session.message.append`；检查 ack/result 帧；订阅会话事件流（`session.events.subscribe` 得到 streamId 后 fake gateway 发送 `subscribe`）；等待 `turn.ended`。
- 期望：命令先 `ack`，受理 `result` 含 `{accepted:true,turnId,messageId,requestId}` 且在 DSH prompt 受理后返回；事件按 `sequence` 严格递增依次包含 `message.appended`、`turn.started`、`tool.called`、`tool.result`（若场景有）、`turn.ended(FINISHED)`；`turn.ended` 含 `finalText`/`finalTextTruncated=false`/`usage`；超长输出截断并置 flag；`SessionView.running` 结束后为 false、`unread=true`、`lastTurn` 摘要正确；工具事件不含完整参数/敏感输出。

**T5.2 requestId / idempotencyKey 幂等与冲突**
- 步骤：同一 `(sessionId, requestId)` 相同 message 调用两次（第二次在轮次进行中与结束后各一次）；同 requestId 不同 message；同一 `idempotencyKey` 重复 command（fake gateway 重投）；同 commandId 重投。
- 期望：相同 request 返回相同 `turnId/messageId`，只启动一次 DSH prompt（假 DSH 记录计数=1），不重复写 `message.appended`；不同 message（含并发同 key 不同 message）返回 `E_CONFLICT`（原始字符串逐字符比较，含空白）；`idempotencyKey` 由网络层按 `(sourceRef,targetAgentId,idempotencyKey)` 命中后重放缓存结果、不再向目标发新 `commandId`（假 Gateway 模拟该行为，不要求目标侧另建 idempotencyKey 表）；重启后再次同 `(sessionId,requestId)` 仍返回原结果（PG 持久）。

**T5.3 busy / ended / 归档与并发**
- 步骤：在一个轮次进行中（假 DSH `slow` 场景）追加第二条消息；向已结束会话追加；并发两个不同 requestId 追加到同一会话。
- 期望：前者返回 `E_SESSION_BUSY`（`retryable:true`），不启动第二 prompt；已结束返回 `E_SESSION_ENDED`；并发仅一个成功，另一个 `E_SESSION_BUSY`。

**T5.4 session.cancel**
- 步骤：轮次进行中调用 `session.cancel(reason)`；空闲会话调用；模拟 `stopSession` 失败/返回 false；检查返回与事件。
- 期望：进行中返回 `{accepted:true,cancelled:true,activeTurnId}`，随后 `turn.ended(status=STOPPED, error=reason?)`（未传 reason 时保留 DSH 默认停止说明）；空闲/已自然终态竞态返回 `cancelled:false, activeTurnId:null` 不报错；停止失败返回 `E_UNAVAILABLE`（`retryable:true`）且不谎报 cancelled；取消后会话仍可续跑下一条消息。

**T5.5 events.subscribe / Gateway 订阅重放与顺序**
- 前置：会话已有若干持久事件；fake gateway 可模拟 SSE 订阅 `subscribe(subscriptionId,streamId,sinceSeq)`/`unsubscribe`。
- 步骤：`session.events.subscribe(sinceSequence=0)` 检查返回 `streamId=session:<id>`/`latestSequence`；发送 `subscribe(sinceSeq=0)` 检查回放；并发追加新事件；发送 `subscribe(sinceSeq=中间)`；模拟断线后重连重放；模拟 `unsubscribe` 停止未完成回放；检查 `event_ack` 推进。
- 期望：回放事件按 `sequence` 升序覆盖 `> sinceSeq`；无重复/无乱序；实时事件追加在回放之后或按序合并；`eventId` 幂等；重连后未 ack 事件补发、acked 不重复；Gateway 10,000 窗口边界按 v42 规则（回放窗口外由 sinceSeq 重订阅）。

**T5.6 重启恢复与产物事件**
- 步骤：假 DSH `crashAfterStart` 启动后实例重启；重新启动后检查会话事件与 `session.get`；项目 `files/` 预置文件后跑一轮正常 turn。
- 期望：重启恢复补发 `turn.ended(status=INTERRUPTED)`（eventId 幂等），会话可接受新消息；`files/` 扫描（基线：按相对路径排序取前 200 个文件，逐个在事件表尚无该 session+path 的 `ARTIFACT_CREATED` 时生成）产生 `artifact.created` 事件且路径不含绝对路径/不越界（符号链接越界被跳过）。

**T5.7 真实 DSH 可选本地探针（非 CI）**
- 前置：本机配置 DSH profile 与模型 API key（不入仓；按现有 `DshRuntime` 配置方式）。
- 步骤：启动 Project Agent 连接本地 Agent Network；`session.message.append` 一条真实提示；观察 `turn.started`/`tool.*`/`turn.ended`。
- 期望：真实 DSH 完成一轮并产出 `turn.ended(FINISHED)`；若真实 DSH 对无历史新 sessionId 拒绝，记录为 Q3 问题并按技术设计处置；证据记录命令/阶段/结果，不包含 key。

### T6 · todo 状态机、策略与命名空间（自动化，对应 A5）

**T6.1 todo.create 校验与去重**
- 步骤：合法创建（带 projectId/sessionId/payload/actions/dedupeKey/expiresAt）；重复同 dedupeKey（OPEN 内）；缺/超长 title、超 4000 body、超 16KiB payload、actions 非法、过期 expiresAt；不存在的 project/session/跨 Principal。
- 期望：合法项返回 `TodoView`（OPEN、producer/kind 固定、字段完整）；同 dedupeKey 返回同一 `todoId`；非法参数 `E_VALIDATION`；引用不存在/越权按 `E_PROJECT_NOT_FOUND`/`E_SESSION_NOT_FOUND`；`AttentionService` 策略已启用（不出现 `AttentionPolicyException`）。

**T6.2 todo.list**
- 步骤：创建 OPEN/RESOLVED/CANCELLED 多项；分别按默认/state=all/projectId/sessionId 查询；分页 limit/cursor；同时插入其他 producer 的 Attention（如 `moss.tools/TOOL_APPROVAL`）。
- 期望：默认只返回 OPEN；filter 正确；排序 `createdAt desc, todoId asc` 稳定分页；只返回 `moss.project-agent/TODO`，其他 producer 不出现；越权 project/session 返回对应 NOT_FOUND。

**T6.3 todo.update**
- 步骤：OPEN→RESOLVED、OPEN→CANCELLED；重复 transition；不存在/其他 producer/跨 Principal；非法 state（OPEN/EXPIRED）。
- 期望：成功返回更新后 `TodoView`（`resolvedAt`/`resolvedBy=sourceRef`）；重复/已关闭 → `E_TODO_NOT_OPEN`；不存在/跨 Principal/其他 producer → `E_TODO_NOT_FOUND`；非法 state → `E_VALIDATION`；原 Attention 领域规则不被绕过。

**T6.4 todo 事件**
- 步骤：带 sessionId 的 todo create/update/expire；无 sessionId 的 todo。
- 期望：有 sessionId 时对应 `todo.created/resolved/cancelled/expired` 出现在 `session:<id>` 流，payload 含 `{todo: TodoView}`（字段完整/无内部路径）；本进程 `AttentionService` 事务提交后实时投影 `todo.expired`/`approval.*`（外部进程写入经 subscribe 重放可见）；无 sessionId 不产生 Gateway 事件；事件顺序与 `sequence` 递增；重放可见。

### T7 · Gateway 客户端可靠性与协议边界（自动化，对应 A6/A1）

**T7.1 真实 WebSocket 帧编码与重连 fencing**
- 前置：test-scope 嵌入式 WebSocket 假 Gateway。
- 步骤：建立真实 WSS/WS 连接，完成 `hello`/`hello.ack`；下发 `catalog.request`、`command`、`subscribe`；关闭连接后重连拿到 epoch+1；向旧连接发送迟到 `command`/`catalog.response`；模拟 4409 `SUPERSEDED` 与握手超时。
- 期望：所有帧字段/类型/`v` 正确，文本帧 <256KiB；新 epoch 建立后旧 epoch 事件/结果不发送；旧 epoch 迟到帧被忽略/返回 `E_CONFLICT`；`4409`/`4401`/`4400` 停止重连（避免重复实例抢占），握手超时自动断开重连；Gateway 对旧 epoch 的拒绝不会影响新连接。

**T7.2 command 协议与幂等**
- 步骤：下发缺少 `commandId/connectionId/epoch/args` 的命令；错误 epoch；过期 `deadlineAt`；同一 `commandId` 重投；ACK 顺序；结果帧超过 256KiB（如大项目列表）；结果发送失败后重连。
- 期望：缺失字段（含缺 `connectionId/epoch`）发 `error(E_VALIDATION)` 不执行；错误 epoch 发 `error(E_CONFLICT)`；过期命令不执行并返回 `E_TIMEOUT`；重复 commandId 返回同一结果且副作用一次；先 `ack{accepted:true}` 再 `result`；超限 result 不发超大帧也不静默丢弃，返回 `E_VALIDATION` 并缓存；断线不丢待发事件（重连补发），未确认命令由网络按 `UNKNOWN`/调用方幂等重试处理。

**T7.3 订阅重放与流量控制**
- 步骤：30 条事件连续写入并动态发送 `subscribe(sinceSeq=10)`；模拟发送慢/回放中追加事件；`unsubscribe`；`event_ack` 乱序/重复。
- 期望：回放只发 `>10` 且严格递增；回放期间新事件按序合并；`unsubscribe` 后未完成回放停止（实时事件仍保持流缓冲）；重复 ack 幂等；不会向 Gateway 发送低于当前连接已发送位点的旧事件导致 `E_CONFLICT`。

### T8 · sourceRef 策略、安全与秘密（自动化，对应 A7）

**T8.1 策略矩阵**
- 步骤：配置 allowlist 精确值/`*`/空；分别用匹配、未匹配、缺失、`anonymous`、大小写不同、带空白 sourceRef 调用 catalog 与 `command`；对隐藏 operation 直接猜名调用。
- 期望：匹配者得到 14 个 operation 并可调用；其他得到默认只读且隐藏 operation 返回 `E_FORBIDDEN`；未知 operation 返回 `E_UNSUPPORTED`；配置项 trim 后匹配、帧内 `sourceRef` 原值精确匹配且大小写敏感；claim 的 `anonymous` 未列入时只能默认集合；help 与 command 使用同一可见集。

**T8.2 伪造来源与身份**
- 步骤：在 `headers`、帧顶层、`args` 中放入 `sourceRef`/`sourceAgentId`/`from`/`principalId`；用伪造者 sourceRef 请求；`todo.update` 检查 `resolvedBy`；`payload` 作为数据保存不参与策略。
- 期望：策略与 `resolvedBy` 只取帧顶层 `sourceRef`；`headers`/帧其它自报身份字段被忽略且不透传到业务或事件；`args` 的严格 schema 额外字段（含自报身份）返回 `E_VALIDATION`；`payload` 仅为数据；无 `sourceRef` 应用默认集合。

**T8.3 配置/秘密/边界**
- 步骤：缺 token/description/instructions 启动失败；检查日志（含启动/错误/关闭）、`/healthz`、catalog/hello/事件 payload；扫描仓库新增文件是否含 token/key；检查健康端口仅绑定 127.0.0.1；产物扫描构造越界符号链接。
- 期望：启动失败信息/日志/健康/API 响应均不出现实例 token、模型 key 或绝对文件路径；健康端点精确 `/healthz` 且仅绑定 `127.0.0.1`（其他路径 404）；仓库无 `.env`/密钥；越界文件不会出现在 `artifact.created`；实例凭据由环境变量或 600 权限文件注入（POSIX 下 group/other 有权限时启动拒绝）；代码审查确认 Project Agent 不自行读写文件/执行工具，DSH 工具调用仍经既有 `MossAssembly`/`DshRuntime`/Tool Guard 链路（A7 复用现状、不新增绕过点）。

### T9 · 本地真实 Agent Network 端到端验收（手动/脚本，对应 A8 + A1–A7 汇总）

- 前置：按 §2.2 启动 PostgreSQL、Agent Network 服务、Project Agent 实例（fake DSH）；管理面注册 `agentId`、签发实例凭据、设置 `listed=true`；准备 caller token（映射 `sourceRef=main-agent:e2e`）与第二个未授权 caller token（`OTHER_CALLER_TOKEN`），并将 `allowedSourceRefs` 配置为精确值 `main-agent:e2e`（不使用 `*`，否则无法验证未授权 sourceRef 默认只读与 `E_FORBIDDEN`）。
- 步骤（脚本按序断言并记录）：
  1. `GET /api/v1/agents?agentType=moss.project-agent` → L0 含实例、`description` 非空、`instructions` 不返回（null）、`health=ONLINE`；`GET /api/v1/agents/{id}` → L1 返回 `description` + `instructions`（与配置一致）。
  2. `GET .../help` → 14 个 `OperationSummary`；`?operation=session.message.append` → 完整 descriptor（schema/errors/examples）；
  3. `POST .../commands` `project.create` → 创建项目；`session.create` → 创建会话；`todo.create` → 创建待办；
  4. `session.message.append` → 返回 accepted/turnId；SSE `/api/v1/agents/{agentId}/streams/session:<sessionId>/events?sinceSeq=0` 收到 `message.appended`→`turn.started`→（可配置 `tool.*`）→`turn.ended(FINISHED)`，`sequence` 严格递增；`session.get` 显示 `lastTurn`/`unread`；`session.markRead` 后 `unread=false`；
  5. `session.rename` 返回新 title；`session.cancel` 空闲返回 cancelled=false；再发起 slow turn 并 cancel 得 `turn.ended(STOPPED)`；
  6. 停止并重启 Project Agent（同一数据库/storageRoot），验证实例重新 `hello`（新 epoch）、项目/会话/标题/已读/待办仍在；
  7. 以未授权 sourceRef 调用 `GET .../help` → 默认 5 个只读；直接调用 `project.create` → `E_FORBIDDEN`；伪造 headers 不改变；
  8. 验证管理面 `listed=false` 后 L0 不出现；`hello` 不携带 `listed` 字段由 T1.1/T7.1 测试断言（管理面操作不属于 Project Agent）。
- 期望：脚本全部断言通过、0 失败；证据含通过 `E2E_META` 注入的 jar sha256、网络服务版本、Flyway 版本（Project Agent PG 库 V14 / 网络库 V2）、表数量、事件样例与最终 `listed=false` 结果；不包含任何 token/密钥。
- 数据清理：保留临时资源需所有者确认后删除；不得删除既有 v42/v43 验收容器或生产资源。

### T10 · 文档、回归与循环审计（对应 A8）

- 步骤：
  1. `python3 scripts/check_docs.py`、`python3 scripts/next_number.py`（ADR 编号检查）；
  2. `mvn -B -ntp -f core/pom.xml verify`（含新增 project-agent 测试与 PG 测试，要求 0 failure/0 error/0 skipped 关键 PG 类）；
  3. `mvn -B -ntp -f services/agent-network/pom.xml verify`（v43 78 测试不回归）；
  4. 循环审计（至少覆盖：协议/契约一致性、并发与幂等、安全/密钥/归属、事件顺序/恢复、PG 迁移与兼容、测试覆盖/文档断言）；记录轮次与发现，修完复跑。
- 期望：链接/编号检查通过；全量构建测试通过；审计无 blocker/high；测试结果表逐项如实填写；PR 描述贴关卡清单与证据。

## 4. 结果

> 验证命令（2026-12-26，最终修复后复跑）：
> - `mvn -B -ntp -f core/pom.xml verify`（Colima 环境下设置 `DOCKER_HOST`/`TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE`；本地无 0.14 ryuk 镜像时网络层复跑加 `TESTCONTAINERS_RYUK_DISABLED=true`）→ BUILD SUCCESS；domain 23、application 5、dsh 37（既有 1 skipped）、harness 355、portal 133、project-agent 76，共 629 tests、0 failure/0 error。
> - `mvn -B -ntp -f services/agent-network/pom.xml verify`（同 Docker 环境）→ BUILD SUCCESS，78 tests、0 failure/0 error。
> - `python3 scripts/check_docs.py` → 文档链接检查通过；`python3 scripts/next_number.py` → 下一个 ADR 0048（0047 已被本单元占用）。
> - T9 本地真实服务端到端（真实 PostgreSQL + Agent Network jar + Project Agent jar + Node 假 DSH）：`scripts/acceptance/v44-project-agent-e2e.mjs` → **PASS 62 passed / 0 failed**；证据 `/private/tmp/moss-v44-acceptance/v44-e2e-v44e2e004323k.json`（Project Agent jar sha256 `94927c424a4e1854f3d6c6bfa24b3dd4744995643085db54580cf339ecb00509`；网络 jar sha256 `192117b14b758f41d3ce233bda2166c45d871334c301b825bc67bc955630d601`；Project Agent Flyway V14、网络 Flyway V2、29 张表；sessionId `s_273d1a093d76`，事件序列 2..12 严格递增）。T9 环境命令需以逗号分隔 `--dsh-command <node>,<fake-dsh-main.mjs>`（`MossConfig` 按逗号拆分）并提供精确 `--agent-allowed-source-refs main-agent:e2e`。
> - T5.6 本地进程级崩溃/重启恢复：`agent-project-crash` 慢轮次运行中用 `SIGKILL` 强杀 Project Agent 进程，DB 保留 `TURN_STARTED=1 / TURN_ENDED=0`；同 DB/storage 重启后 SSE 回放 `turn.ended(status=INTERRUPTED, error="project agent restarted")` 且仅一条终态；随后追加消息成功并 `turn.ended(FINISHED, finalText="after clean crash restart")`；sessionId `s_9e336ff9b477`，日志/临时状态 `/private/tmp/moss-v44-local-deploy-crash/`。DSH 进程自身 `crashAfterStart` 另由 `DshTurnContractTest`（本轮/下一轮重建）自动化覆盖。
> - T5.7 真实 DSH 单轮探针：修复本机共享 `moss-poc` profile（`pnpm-workspace.yaml` 开 `autoInstallPeers: true` 并 `pnpm install` 补齐 peer deps）后，使用真实 DSH `0.2.3-alpha.2` + `deepseek/deepseek-flash` 连接本地 Agent Network，`session.message.append` → `turn.ended(FINISHED, finalText="配置完成")`；sessionId `s_42aaa1f59354`，日志 `/private/tmp/moss-v44-local-deploy-real/project-agent-moss-poc.log`（profile 修复属于本机环境，不入仓库）。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 配置/L0L1/hello/重连 | 通过 | `ProjectAgentConfigCatalogTest`（L0/L1 多实例配置、token 文件 600 权限、CLI 优先级、gateway URL 禁止 userinfo/query/fragment）、`ProjectAgentGatewayClientTest`（hello 双发摘要/心跳/超时重连/4401/4400/4409 fatal/握手超时/非法命令字段）；T9 重启后新 epoch + L0/L1 通过。 |
| T2 catalog 与 sourceRef 过滤 | 通过 | `ProjectAgentConfigCatalogTest.catalogFiltersByTopLevelSourceRefOnly`（14/默认 5/`*`/空默认/headers 伪造忽略/不可用）；T9 真实网络 `/help` 14 摘要、单 op descriptor、未知 op 404、未授权 sourceRef 默认 5 只读。 |
| T3 14 operation 契约 | 通过 | `ProjectAgentConfigCatalogTest` 描述符断言（14 个固定顺序、boolean `idempotent`、schema/errors/examples/metadata、`upToSequence` nullable）；`ProjectAgentOperationsTest.allCatalogOperationsRejectMissingRequiredWrongTypeAndUnknownFields`（14 个 op 缺失必填/类型错/未知字段矩阵）；`ProjectAgentCommandDispatcherTest` 参数/信封/超时/重复 commandId；`ProjectAgentAuditFixesTest`（严格 args、超大 result、重复 commandId 缓存绑定 `(operation, sourceRef)`）。 |
| T4 模型复用/隔离/V14 持久化 | 通过 | `ProjectAgentOperationsTest`（project/session/todo CRUD、分页、归档、跨 Principal、改名/已读幂等与隔离）、`ProjectAgentAuditFixesTest`（严格 archived 枚举）；`ProjectAgentAuditFixesTest`（重复 markRead 无新事件、并发不回落、跨过滤游标拒绝）；`ProjectAgentPostgresPersistenceTest`（真实 PG V14 重启保留标题/游标/todo/幂等、停用 Principal 后被 guard 拒绝）；`harness` 的 `PostgresMigrationTest`（29 表、新列与 CHECK）、`StoreContractTest`（事件新方法/标题已读契约）、`PostgresConcurrencyTest`（同 session advisory lock 阻塞）；T9 重启持久化。 |
| T5 DSH 执行/事件/取消/恢复 | 通过（本地补充验证） | `ProjectAgentTurnTest`（真实假 DSH 工具轮次/事件顺序/幂等/慢轮次 busy/cancel/resume/截断/工具摘要/重启 INTERRUPTED/产物越界）；`ProjectAgentEventPublisherTest`（重放/实时合并/ack/重连/取消回放）；`ProjectAgentAuditFixesTest`（存储顺序发布、重启孤儿轮次 subscribe 重放、历史流乱序事件、hold/release、legacy STOPPED、快完成轮次保持 active、快完成+持久化失败清理 activeTurns、取消 stop 期间保留 activeTurns 阻止新轮次、并发重复取消合并且不重复 stop/不擦除 reason、并发同 requestId 同消息共享受理、默认取消原因、受理超时无幽灵且可续跑、回放阻塞时实时事件非阻塞且按序补发、非阻塞 ack/早到 unsubscribe、超大游标/伪造 ack/超大/转义膨胀投影跳过、事件长度截断、关闭宽限、MAIN 会话追加）；`TurnServiceFailureTest.cancelledBeforePromptDoesNotStartRuntime`；T9 SSE 顺序/turn.ended/取消 STOPPED。`DshTurnContractTest` 覆盖 DSH `crashAfterStart` 本轮 FAILED 与下一轮重建；本地进程级强杀/重启恢复验证 `turn.ended(INTERRUPTED)` 且会话可续跑；T5.7 真实 DSH 单轮探针已完成（`moss-poc` profile 修复后 DeepSeek 返回 FINISHED）。真实 DSH 模型轮次中途强杀为可选额外场景，未单列。 |
| T6 todo 状态机/命名空间 | 通过 | `ProjectAgentOperationsTest`（dedupe/迁移/命名空间/越权/分页/state 默认 OPEN 与 RESOLVED/CANCELLED 过滤/payload 16KiB 上限/跨 Principal todo 不可见不可更新/审批投影）；`ProjectAgentAuditFixesTest.todoExpiredAndApprovalEventsArePublishedLive`（提交后实时帧）；T9 todo 创建/重启保留/未授权 sourceRef 只读访问。 |
| T7 Gateway 可靠性与协议 | 通过 | `ProjectAgentGatewayClientTest`（hello 双发同摘要、缺 connectionId/epoch 返回 E_VALIDATION、4409 fatal、握手超时、心跳超时重连、fatal close、健康端点）、`ProjectAgentRealWebSocketTest`（真实 TCP/WS 帧、入站字节上限、鉴权头、catalog/command/重连旧 epoch 拒绝）、`ProjectAgentCommandDispatcherTest`（幂等缓存/关闭拒绝）、`ProjectAgentEventPublisherTest`、`ProjectAgentAuditFixesTest`（非阻塞状态锁与回放期间异步实时发布、事件顺序、转义膨胀完整帧预算、commandId/correlationId 与 hello.ack connectionId 长度限制、超大 result 返回 E_VALIDATION、关闭等待在途、策略先于缓存）。 |
| T8 sourceRef/安全/秘密 | 通过（事件通道边界见 T10 已知项） | `ProjectAgentConfigCatalogTest`（精确/大小写/空白/`*`/空、headers/args catalog 伪造忽略、token 文件权限、URL 组件拒绝）、`ProjectAgentCommandDispatcherTest`（headers 伪造、`resolvedBy` 仅顶层 sourceRef）、`ProjectAgentAuditFixesTest`（headers/args 自报字段 E_VALIDATION、commandId/correlationId 长度限制、commandId 缓存来源绑定与重放前身份重查、超大帧/游标、OperationException 1000 字符截断、伪造 ack、超大/转义膨胀投影跳过、停用身份 guard、路径脱敏保留 https URL 并脱敏 file:/// 与 path:/ 绝对路径、首条 Attention 实时发布）、`ProjectAgentPostgresPersistenceTest`（停用 Principal 拒绝）、配置/健康/事件无 token；代码审查确认无 Tool Guard/文件隔离绕过点（沿用 `MossAssembly`/`DshRuntime`）。**已知边界**：v42 网络层事件通道未按 sourceRef 过滤且 subscribe 帧无 sourceRef，已记录于契约 §7 / 技术设计 §3.8；所有者 C4 接受为已知边界，权限模型留待后续详细讨论。 |
| T9 本地真实 Agent Network E2E | 通过 | `/private/tmp/moss-v44-acceptance/v44-e2e-v44e2e004323k.json`：PASS，62 passed / 0 failed；含 L0/L1/help/command/SSE 顺序与 commandId 校验/取消/重启持久化与幂等/未授权 sourceRef 只读访问/list listed=false；metadata 含 jar sha256、Flyway V14/V2、29 张表、sessionId `s_273d1a093d76` 与事件序列 2..12 样例。 |
| T10 文档/回归/循环审计 | 通过（C4 已确认；1 项已知网络层边界已接受） | `python3 scripts/check_docs.py`、`next_number.py`；`core` 全量 629 tests（project-agent 76）与 `services/agent-network` 78 全绿；ADR 0047 与 v44 文档指针已补 `overview.md`/`code-map.md`/ROADMAP；第 6 关循环审计 3 轮四路只读代理 + 第 4 轮正确性专项复核已执行并修复确认的 blocker/high 项（事件恢复/锁顺序/回放阻塞 DSH 读线程/快完成+持久化失败槽位泄漏/取消 stop 竞态/订阅竞态/幽灵轮次/缓存越权/停用身份/超大帧与转义预算等）；第 4 轮复核发现的并发取消竞争与 URL 脱敏回归已修复并再次复核无已确认 blocker/high；遗留唯一较高风险为 v42 事件通道 sourceRef 边界（按 PRD 不改网络层协议）；所有者 C4 已接受为已知边界，权限模型留待后续详细讨论。T5.6/T5.7 本地补充验证已完成；真实 DSH 模型轮次中途强杀为可选额外场景。 |
