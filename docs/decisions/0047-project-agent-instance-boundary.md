# 0047 · Project Agent 是 core 外层的实例侧适配器，复用内核共享面而非另建协议/存储

- **状态**：已接受（2026-12-26，所有者确认 C3 后实现落地）；决策 1 中 Project Agent 的模块位置（`core/project-agent` 与 core reactor 归属）部分已先后由 [ADR 0049](0049-project-agent-service-self-contained.md) 与 [ADR 0050](0050-core-shared-kernel-and-two-services.md) 取代（当前为 `services/project-agent` 并依赖同版本 core 制品）；`sourceRef`、事件先持久化与业务语义归属等继续有效
- **日期**：2026-12-26
- **相关**：[ADR 0042](0042-agent-network-topology-model.md) · [ADR 0044](0044-network-routing-vs-endpoint-authorization.md) · [ADR 0045](0045-gateway-contract-and-async-command-semantics.md) · [ADR 0046](0046-agent-discovery-protocol.md) · [v44 需求](../versions/v44-project-agent/prd.md) · [v44 出站契约](../versions/v44-project-agent/outbound-api-contract.md) · [v44 技术设计](../versions/v44-project-agent/technical-design.md)

## 背景

v44 要让网络层后面的真实项目能力接入：一个实例以 `moss.project-agent` 身份出站连接 Agent Network Gateway，按 v43 的 L0–L2 发现协议暴露实例资料与 operation catalog，并按 v42 的 L3 命令/事件协议提供项目、会话、待办与 DSH 执行能力。已有 `core`（Task/Session/Attention/Turn/SessionEvent/DSH runtime）是唯一业务内核；`services/agent-network` 是独立部署的网络层，不依赖 `core`。

需要决定：

1. Project Agent 代码放在哪、是否依赖 DSH 或网络层内部；
2. 会话标题/已读游标、事件类型等业务事实放哪里；
3. 在途轮次的“已受理”与“启动失败”如何区分、任意 session 的轮次如何提交；
4. `sourceRef` 可见性与外部接口边界如何划，避免把 Grant/主体模型带回 v44；
5. Gateway hello 的 `capabilities` 与 `capabilitySummary` 在 v42/v43 网络实现上的兼容落点。

## 决定

1. **Project Agent 作为 `core/project-agent` 外层消费者模块**。Maven reactor 新增 `moss-project-agent`，包名 `io.github.grandtheory.moss.projectagent`，依赖 `moss-harness`/`application`/`domain`/`adapters`，不进入 `services/agent-network`（网络层不依赖 `core`）。`domain`/`application`/`adapters`/`harness`/`portal` 不得依赖 `projectagent`（ArchUnit 守门）；可执行 jar 只出站 WSS，可选健康端点仅绑定 `127.0.0.1`。
2. **所有对外接口属于 Moss 协议 / Project Agent 层，DSH 只作内部执行内核**。WSS Gateway、L0/L1 资料、L2 help/catalog、L3 14 个 operation/事件/错误均由本模块与网络层实现；DSH 经既有 `DshRuntime`/`KernelPort` 调用，不把 DSH 内部协议暴露为对外接口。L0/L1 由实例配置的 `description`/`instructions` 必填提供，同一架构可按项目/用途部署多个实例；L2 保持 v43 标准协议；L3 只实现 L2 声明的 14 个 operation。
3. **会话标题与已读游标复用 `sessions` 表加法列**。新增 `V14__session_title_and_read.sql`（`title`、`last_read_seq` 及非负 CHECK），扩展 `Session` 域记录与 `SessionStore` 更新方法，`SessionService` 提供 `rename`/`markRead`；不新增业务表，不在实例侧另存会话元数据。旧行默认 `title=NULL,last_read_seq=0`，旧构造器保持兼容。
4. **事件类型复用 `session_events`，不逐 token 落库**。`SessionEventType` 追加 `MESSAGE_APPENDED`、`SESSION_TITLE_CHANGED`、`SESSION_READ_MARKED`、`TOOL_CALLED`、`TOOL_RESULT`、`ARTIFACT_CREATED`；`SessionEventStore` 增加按 `eventId` 查找、`latestSeq` 查询与事务批量 `appendAll`；`AttentionService` 增加提交后事件监听回调供实例实时投影。会话正文仍以 DSH JSONL 为真相，事件只投影消息受理、轮次终态、工具摘要、产物路径与待办/审批状态；`ATTENTION_*` 事件按 producer/kind 投影为 `todo.*` 或 `approval.*`。
5. **以 additive 共享面补齐会话级轮次受理与游标分页**：`TurnService` 增加带 `onAccepted` 与可选 `BooleanSupplier cancelled` 的 `run` 重载（旧方法委托为 no-op，不改变既有行为），取消检查在 `kernel.prompt` 前执行以防幽灵轮次；`TenancyService.enterSession`、`TurnGateway.submitSession`、`MossServer.submitSession`、`TurnExecutor.submit(..., cancelled)` 只增不改；`TenancyService.requireLiveIdentity`/`MossServer.requireLiveIdentity` 供 Project Agent 每个 operation 前重查归属链激活状态；`AttentionStore`/`AttentionService` 增加 `listPage`（抽象方法，JDBC 下推 `(created_at, attention_id)`，内存实现同语义），不改既有 `list`。
6. **事件先持久化、按流有序发送、可重放可恢复**。同一 session 同时只允许一个在途轮次；`session.message.append` 以确定性 `eventId`（`msg_<sha256(sessionId\0requestId)>`）持久化幂等记录；命令先 `ack`，受理后发 `result`，再冲刷 `message.appended`/`turn.started` 与后续 `tool.*`/`turn.ended`；`EventPublisher` 以事件存储为顺序来源按 `sequence` 升序发送（并发写入乱序发布也不丢更小序号），per-stream `ReentrantLock sendLock` 串行发送、`lock` 只保护状态；回放/慢发送占用 `sendLock` 时 `onEvent`/`release` 不阻塞 DSH 读线程或取消路径，由单 worker 合并异步 drain 按序补发（慢发送不阻塞 `event_ack`/`unsubscribe`/事件生产者）；`event_ack` 只接受与已发送/发送中事件匹配的确认，`subscribe(sinceSeq)` 游标 clamp 到存储最新 seq 并从持久化事件存储重放，同进程重连后重发未确认事件（跨进程重启靠 Gateway subscribe 重放）；单条投影事件按完整 JSON 帧（含转义与 connectionId 上界）超帧预算时跳过并推进位点，不永久卡流；`commandId`/`correlationId` 限制 ≤256 字符；启动时对 `turn.started` 无对应 `turn.ended` 的会话补发确定性 `TURN_ENDED(INTERRUPTED)`，不自动重放旧轮次；受理超时/持久化失败不残留 `activeTurns`（快完成场景按 `turnDone` 清理），取消期间保留条目直到 stop 完成，并发重复取消合并为一次 stop 并复用结论，避免幽灵轮次、陈旧 stop 误杀、reason 丢失和槽位泄漏。
7. **`sourceRef` 最小策略在实例侧，不引入 Grant/委托**。只信任网络层注入的帧顶层 `sourceRef`，忽略 `headers`/`args` 自报来源；`allowedSourceRefs` 命中（或显式 `*` 且有非空 `sourceRef`）返回完整 14 个 operation，否则返回 `defaultOperations`（默认 5 个只读：`project.list`、`project.get`、`session.list`、`session.get`、`todo.list`）；catalog 与 command 使用同一可见集，未知 operation 先返回 `E_UNSUPPORTED`，隐藏 operation 返回 `E_FORBIDDEN`；commandId 缓存绑定 `(operation, sourceRef)` 并先做策略检查；每次 operation 前重查归属链激活状态；不把 `sourceRef` 映射为 Principal。**已知边界**：v42 网络层事件通道只认证调用方 token、不按 sourceRef 过滤，`subscribe` 帧不携带 sourceRef，因此该策略不能阻止已认证调用方直接读取事件流；彻底收口需另立网络层协议 bugfix/ADR；所有者已在 C4 接受该已知边界，权限模型留待后续详细讨论。
8. **Gateway hello 兼容 v43 网络映射**：v43 网络层把 `hello.capabilities` 写入 `AgentInstance.capabilitySummary`；v44 实例在 `hello` 同时发送同一份摘要到 `capabilities` 与 `capabilitySummary`（含 `domains/project/session/todo/streaming` 与 14 个 operations），避免 L0/L1 目录能力摘要为空；`metadata` 只放 `packageVersion`/`domains`，不含密钥或用户数据；`hello` 不携带 `listed`。
9. **T9 本地端到端使用确定性假 DSH 进程**：真实 Agent Network + 真实 PostgreSQL + 真实 Project Agent jar，DSH 执行端由 `scripts/acceptance/fake-dsh-main.mjs` 提供（支持 happy/tool/slow/error 与 `[slow]`）；真实 DSH 探针作为 T5.7 可选本地验证，不要求模型 key 进仓库。

## 理由

- 把 Project Agent 放在 `core` 外层可复用唯一内核（Task/Session/Attention/Turn/事件/文件隔离/DSH 装配）且不污染网络层独立边界；若放网络层会违反 ADR 0041/0042 的独立部署与 ADR 0044 的薄网络。
- 会话标题/已读/事件都是会话产品事实，放回核心 `sessions`/`session_events` 保持「同一事实只有一个家」；另建实例表会与 Portal/Workbench 双写漂移。
- `onAccepted` 与 `enterSession` 入口让异步受理语义可验证：内核未受理时不写事件、不占幂等；已受理后即使等待异常也能在虚拟线程 `finally` 收口 `turn.ended`。
- `sourceRef` 最小策略满足 v44“只读默认可发现、显式 allowlist 可写”的安全边界，同时避免把 Grant/Principal 授权模型提前塞进 v44（留给后续单元）。
- 确定性 eventId 与重启恢复使 `requestId` 幂等、turn 终态和订阅重放跨进程稳定。

被否掉的方案：

- **把 Project Agent 放进 `services/agent-network`**：网络层需依赖 `core`，破坏独立构建/部署（ADR 0041）与红线 1；
- **在实例侧另建会话元数据/事件表**：与核心 Session/SessionEvent 双事实，重启/迁移/Portal 兼容成本高；
- **逐 token 事件写入 `session_events`**：与 DSH JSONL 正文真相重复且放大存储/帧；只投影终态与摘要；
- **在 hello 只发 `capabilities` 不发 `capabilitySummary`（或反之）**：会分别破坏 v44 契约字段或 v43 网络目录能力摘要；双发同一份摘要兼容两侧；
- **把 `sourceRef` 解析为 Principal/Grant**：超出 v44 范围，且与 ADR 0044 的薄网络边界不一致。

## 后果

- `core` 新增 `project-agent` 模块与可选可执行 jar；`mvn -B -ntp -f core/pom.xml verify` 覆盖其测试；`services/agent-network` 不改协议与表结构，保持独立构建。
- `core` 共享面新增 V14 加法迁移（`sessions.title`/`last_read_seq` 及非负 CHECK）、`SessionEventType` 6 个枚举值、`SessionEventStore.findByEventId/latestSeq/appendAll`、`AttentionService.setEventListener`、`TenancyService.enterSession/requireLiveIdentity`、`MossServer.requireLiveIdentity`、`TurnService.run(..., onAccepted, cancelled)`、`TurnGateway/MossServer.submitSession(..., cancelled)`、`AttentionStore/Service.listPage`、`InMemorySessionStore.save` 保留标题/已读与 JDBC 一致；均为加法，现有调用与旧行兼容（`AttentionStore.listPage` 为新抽象方法，仓内两实现已覆盖）。
- 已知残留：`session.rename`/`markRead` 的元数据更新与事件追写仍分两个事务，进程恰在两者之间崩溃可能缺事件；v42 事件流无 sourceRef 过滤（见决策 7）。所有者已在 C4 接受这两项已知残留（2026-12-26）；v42 事件流权限模型留待后续详细讨论/单独立项。
- 运维需为每个实例配置必填 `description`/`instructions`、实例凭据（env 或受保护文件，不支持命令行明文 token）与 Gateway WSS 地址；生产必须 `wss://`（仅回环测试允许 `ws://`）；健康端点未设置时禁用，设置后仅绑定回环。
- 健康响应与日志不包含实例 token、模型 key、`headers` 或用户消息全文；错误响应只含稳定错误码与可公开 details；`turn.ended.error` 与启动错误经路径脱敏（已知根目录 + 通用绝对路径）。
- 真实 DSH 对无历史新 sessionId 的 `session/prompt` 行为尚未做本地真实探针（T5.7 未执行）；当前按既有 `DshRuntime` 行为（`session/resume` 无历史时忽略并直接 `prompt`）运行，若真实 DSH 拒绝需按技术设计 Q3 单独立项补显式建会话，不改变对外契约。
