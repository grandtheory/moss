# 0038 · 单节点 Assignment 账本与 Moss Agent Envelope v1

- 状态：已接受
- 日期：2026-12-24
- 交付单元：[`v37-delegation-core`](../versions/v37-delegation-core/prd.md)

## 背景

v27/v33/v34 已经有 `session_continue`、`session_spawn`、`session_dispatch` 与 Worker 完成后唤醒主会话的回传链路，但「主会话委托给项目会话的一笔工作」只存在于 Host 进程内的 `mossMainDispatch` 登记与 DSH JSONL 正文里。后果是：

- 幂等、取消、停止、清队列、投递失败与迟到报告都缺少逐委托的持久事实；
- 重启后进程内登记丢失，无法区分「未送达」「已送达未 ack」「已回报」；
- 回传与派发消息的系统归因依赖 `【来自主会话】` / `【来自子会话】` 正文前缀，既可能被伪造，也不适合后续消息卡或跨节点转发（v37 为兼容模型与既有提示词仍保留可读前缀，但不再作为可信依据）；
- 多节点目标架构要求「Assignment 是持久追踪单位」，单节点需要先有同一套账本地基。

## 决定

- **新增 Control 拥有的持久账本**（PG 表 + 内存实现契约）：
  - `assignments`：一笔委托的稳定身份（`assignment_id`、`request_id`、dispatcher/target session、`node_id`、`mode`、`title`、`brief_message_id`、创建/取消时间与原因）；`UNIQUE(tenant_id, principal_id, request_id)`；不存聊天正文，不存 `status`/`stage`。
  - `assignment_deliveries`：投递事实（attempt、lease、dispatched/acked/failed/reconciled、failure_code）；`UNIQUE(assignment_id, attempt_no)`。
  - `assignment_reports`：Worker 回执（`progress/waiting/ready/blocked/failed/dropped`、summary、artifact_refs、来源 session/turn、`message_id`）；`UNIQUE(assignment_id, message_id)`。
  - 既有表 additive：`attention_items.assignment_id`、`session_events.assignment_id/source/message_id`、`tasks.node_id`、`sessions.node_id`（默认 `server`）。
- **事实与阶段分离**：`QUEUED / DISPATCHING / RUNNING / WAITING_INPUT / REPORTED / CANCELLED / UNKNOWN` 只在读取时由纯函数 `AssignmentStageProjector` 从事实派生；不写状态列，不做状态机写入路径。
- **Control 是确定性权威**：`MossWebControl` 暴露 `/moss/web/assignments` 创建/查询、`delivery`、`reports`、`cancel`、`reconcile`；校验 Principal/Workspace 归属、dispatcher 为 MAIN、target 为项目 WORKER、节点当前只接受内置 `server`；同一 `requestId` 幂等返回，不同内容冲突 `409`。
- **内部消息信封 `Moss Agent Envelope v1`**：`schema = moss.agent.v1`，包含 `messageId`、`kind = ASSIGNMENT | REPORT`、可读 `parts`、可选 `artifacts` 与受信任 `metadata`（`assignmentId`、`requestId`、`fromSessionId`、`toSessionId`、`nodeId`、`source`）。Agent 消息走 stock DSH prompt 的多 text part（可读正文 + 序列化信封），人类消息保持普通文本；系统归属只信受信任插件写入/Control 校验的元数据，不靠正文前缀或用户可写的 JSON（可读前缀本版为兼容模型保留，但不是可信依据）。
- **派发与回传接入**：
  - `session_continue` / `session_spawn` / `session_dispatch execute` 在 `sessionController.prompt` 前向 Control 创建 Assignment 并写 `dispatched`（带 5 分钟 lease），投递成功后写 `acked`；prompt 失败写 delivery `failed`（Control 同时写 cancel）并调用 cancel `delivery-failed`；同 `requestId` 已有账时不再重复 prompt。
  - 派发工具写 `SESSION_CONTINUED` 的顶层归因；`moss-runtime-plugin` 在 `agent/inbox/claimed` / `agent/pre-step` 按 `requestId` 识别来源（Host 重启/进程内 registry 为空时按 ASSIGNMENT 信封 + Control 回查恢复 origin），把 `assignmentId/messageId/source` 写进 `TURN_STARTED` / `TURN_ENDED` / `SESSION_REPORTED` 事件归因；人类直接轮次 `source=HUMAN`，子代理不带归因。因 stock DSH 先 `turn/start` 后 `inbox.claim`，`TURN_STARTED` 先挂起，等 claim/pre-step 确定来源或恢复落定后补发，`turn/end` 前保证顺序。
  - 子会话完成/失败先写 `assignment_reports` 再唤醒 MAIN，唤醒消息带 `REPORT` 信封；报告写入失败只记日志，不阻断原有回传。重复 `turn/end` 用确定性的 report `messageId` 幂等；迟到报告可按 `requestId` 找回 `assignmentId`。
  - `session_stop` 按当前轮归因精确取消 `stopped`，`clearQueue` 按 `clearedRequestIds` 逐条写 `queue-cleared`；排队中的其他 Assignment 不被误取消；已有终态 Report 不被覆盖；取消只追加/更新取消事实，不删除事实。
  - Attention 创建可选携带 `assignmentId`；未显式携带时优先跟随该 Session 当前未结束 `TURN_STARTED` 的归因，只有完全没有轮次事件时才按当前未终态最新 Assignment best-effort 关联；人类直接轮次不伪造历史关联；读取视图 additive 暴露 `assignmentId`，用它参与 `WAITING_INPUT` 派生。
- **聊天流信封 block 展示层**：`moss-workbench-client` 注册 `uiConversation.userText` rule 与 `conversation.user.text.node` keyed renderer，只把「旧前缀 + 末尾 canonical `moss.agent.v1`」消息渲染为右侧独立彩色卡片（ASSIGNMENT 靛蓝 / REPORT 绿色 / 失败红色），隐藏原始信封与内部 ID（真实 REPORT 旧正文里由发送方生成的头部 ID 行、仅当信封 `artifacts` 非空时的尾部产物生成列表与 `task_get` 提示由展示层剥离，Worker 自带列表保留）；产物路径统一规范化为 `files/...` Session 工作区相对路径，经宿主 `sidebarRight.openResource` 打开右侧文件预览；支持长正文折叠、纯图标复制干净正文、多产物先显示 4 项且最多 20 项；人类/旧消息/损坏信封保持普通文本；只改展示层，不改 DSH 内核、模型输入、JSONL 或 Control/PG；规格见 [`interface.md`](../versions/v37-delegation-core/interface.md)。
- **不做**：不新增 WorkItem/工单目录，不新增模型工具、不改 MAIN 提示词与工具面（仅 WORKER 补一句「新建项目会话」初始任务归属澄清并同步 `prompts.md`），不做任务面改版/Assignment 明细页/通用聊天卡片体系/引用回复（普通消息与 block 统一引用留待后续版本），不做跨节点调度；真实远端信封代理留待 S1/v38 验证。

## 理由

- **持久账本 vs 进程内登记**：幂等与重启对账需要跨 Host 生命周期的事实；把「谁委托了谁、送到了没有、回过什么」放在 Control 才能由系统代码确定性消费。
- **事实表 + 派生阶段**：新增取消、ack、Report、对账都只是追加/更新事实，不需要维护易漂移的状态转换；查询结果始终与事实一致。
- **PG 只放控制事实**：正文留在 DSH JSONL，账本只存引用与小摘要，避免在 Control 复制聊天内容与第二份正文真相。
- **Envelope 放文本 part**：stock DSH prompt 只接受 text/image，不改内核、不 fork；多 text part 保留可读正文同时携带结构化元数据，S1 再验证远端承载。
- **取消是事实不是 Report**：停止/清队/投递失败不是 Worker 的完成结论；写成 cancel 事实与原因，避免向 MAIN 伪造 `failed` 报告。
- **拒绝的替代方案**：在 Host 内存维护完整委托状态（重启即丢）；把 Assignment 做成用户可见工单对象并加 WorkItem 层级（超出 Session-centric 方向）；新增状态机表/列（多份真相）；新增模型工具或通用消息卡片/引用体系（v37 只做账本地基与信封展示层 block）。

## 后果

- 每次派发至少多出 Control 的创建 + delivery 写请求，每次回传多一次 Report 写请求；本地回环开销可接受。
- 同一 Session 可先后/排队有多笔 Assignment；`latestReport` 与阶段按每笔 Assignment 独立计算，互不覆盖。
- `node_id` 目前只有 `server`；delivery lease 过期/失联且未 ack 时读取即派生 `UNKNOWN`，启动/按需 `reconcile` 写 `reconciled_at` 事实，不自动重发或改派。
- Attention 的 `assignmentId` 未显式提供时优先跟随该 Session 当前未结束 `TURN_STARTED` 的事件归因；只有完全没有轮次事件时才回退到当前未终态最新 Assignment 的 best-effort。人类直接轮次不会关联到历史 active Assignment。
- 新增共享 helper `web/src/moss-envelope.mjs`、`web/src/moss-assignment-client.mjs`，由 `install-profile.mjs` 随单文件插件复制到各插件目录。
- 工作台展示层只增加 `moss-workbench-client` 的 rule/renderer/CSS、`package.json` 的 `sidebarRight` 依赖声明与客户端注入；不新增独立插件包、不 fork `@deepseek-ai/*`；产物预览复用宿主右侧文件预览器，文件缺失/越界等异步错误由宿主预览器报错。
- 迁移 `V13__assignments.sql` 为 additive 变更；旧 `SessionEvent`/`AttentionItem`/`Session`/`Task` 构造重载保留，现有接口与 UI 不回归。
