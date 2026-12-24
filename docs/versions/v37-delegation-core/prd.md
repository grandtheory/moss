# v37 · Assignment 账本地基（A2A Task 风格 · 单节点）· 需求

> 状态：已锁定（第 1 关，2026-12-24 所有者确认）。
>
> 设计依据：`docs/architecture/multi-node-assignment/` 2026-12-24 修订版（总览页、深潜页与 `ROADMAP.md`）。
>
> 前置：v33 子会话完成回传主会话（ADR 0034）、v34 主会话调度升级与会话生命周期（ADR 0035）、v35 App 通知（ADR 0036）已合并。本单元是「Assignment 账本 + 多节点」四阶段计划的第 1 版：做 Control 持有的 A2A Task 风格委托账本与既有派发路径接入，并在工作台聊天流完成信封消息的展示层 block 适配（详见 [interface.md](interface.md)）；不做节点调度与外部 A2A Gateway。

## 用户与场景

- **谁在用**：Moss Web 里的个人使用者（一个 Principal 的主会话 + 项目会话 owner）；以及负责系统控制面的 Control 代码、后续任务面/通知/多节点适配层。
- **场景**：用户在主会话里把一件工作交给项目会话（已有会话接续、新建项目会话、批量/并行方案派发），然后等待它完成、失败、卡在提问/审批，或需要取消。
- **现在的问题**：
  - 派发关系只存在于 DSH prompt、进程内 `mossMainDispatch` / `turnOrigins` 和 best-effort 的 `SESSION_*` 事件里；没有一条持久化的「这次委托」记录；
  - Host 重启后，进程内登记丢失；重启前未执行的派发不会回传，`session_dispatch` 草稿也随进程丢失；
  - `result_packs` 按 Session 覆盖，无法把「哪次委托」和「哪份结果 / 哪次失败」一一对上；
  - 停止 / 清队 / 取消缺少逐委托事实；
  - 主会话与子会话之间仍是文本前缀约定，没有结构化的 `assignmentId` / `messageId` 归属，后续前端无法可靠区分 Agent 消息与人类消息；
  - 系统代码无法用数据库唯一约束做幂等，也无法在重启后对账。
- **现在用什么替代**：只能从 `session_events`、`lastTurn`、`task_get` / `session_overview` / `session_detail` 拼凑；无法稳定回答「这笔委托现在怎样了」。

## 产品定位（本版必须坚持）

1. **Assignment 是系统内部账本，不是用户明细**。用户继续看会话、待处理、结果和通知；本版不新增 Assignment 明细页，工作台 UI 不展示 `assignment_id`、`lease`、`attempt`。内部 Control API、additive 读摘要（`latestAssignment`、Attention 关联）与既有模型读工具为系统归因与幂等保留 `assignmentId`（A9），不属于用户明细。
2. **Assignment 是 Control 持有的 A2A Task 风格委托账本**。委托方（`dispatcher_session_id`）看状态，被委托方（`target_session_id`）更新进度；双方通过 `assignmentId` 对齐同一份账本。模型本身不写死 MAIN→Worker，但本版只接入现有主会话派发路径，不新增模型工具。
3. **Control 是确定性系统代码，不是 Agent**。它在当前形态对应 `MossWebControl`、应用服务、Control API 与 PG；负责校验归属、幂等落库、投递与路由。幂等、取消、恢复由系统代码完成，不靠模型猜。
4. **账本只记控制事实，不存聊天正文**。完整 prompt、回复、思考、工具输出、完整 Report 正文与产物内容留在节点 DSH JSONL / artifact；PG 只存委托、投递、回执摘要和引用。
5. **事实与状态分离**。持久化的是事实（创建、投递、ack、Report、取消、事件归因）；阶段是读取时派生的只读模型，不落 `status` 状态机。

## 范围

### 做

1. **Assignment 账本数据模型与持久化**
   - 新增 3 张表（名字以技术设计为准）：
     - `assignments`：`assignment_id`、`tenant_id`、`principal_id`、`workspace_id`、`node_id`、`dispatcher_session_id`、`target_session_id`、`request_id`、`mode`、`title`、`brief_message_id`、`created_at`、`cancel_requested_at`、`cancelled_at`、`cancel_reason`；`UNIQUE(tenant_id, principal_id, request_id)`；**不存 `status` / `stage`**。
     - `assignment_deliveries`：`delivery_id`、`assignment_id`、`node_id`、`attempt_no`、`lease_id`、`dispatched_at`、`acked_at`、`lease_expires_at`、`failed_at`、`failure_code`、`reconciled_at`；`UNIQUE(assignment_id, attempt_no)`。v37 内置 `server` 节点一条记录、可立即 ack；结构为后续多节点留出 attempt。
     - `assignment_reports`：`report_id`、`assignment_id`、`kind`、`summary`、`artifact_refs`、`reported_at`、`source_session_id`、`source_turn_id`、`message_id`；`UNIQUE(assignment_id, message_id)`；按 Assignment 存，不按 Session 覆盖。`kind` 支持 `progress / waiting / ready / blocked / failed / dropped`；`ready / blocked / failed / dropped` 为终态 Report。
   - 修改 2 张既有表：
     - `attention_items` 增加可空 `assignment_id`（关联 Assignment；不另建 Attention 表）。
     - `session_events` 增加受信任归因元数据：`assignment_id`（可空）、`source`（`HUMAN | MAIN_ASSIGNMENT | CHILD_REPORT | SYSTEM`）、`message_id`（可空）；具体列化或在 payload 中落库由技术设计决定，但必须可按 Assignment 查询/审计。
   - Node-aware 最小模型：内置 `server` 节点；Project（现有 Task）/ Session / Assignment 增加 `node_id` 默认 `server`；本版不做节点注册与本地节点。
   - PG 为控制事实权威（新增 Flyway 迁移 `V13__assignments.sql`）；提供内存实现用于无数据库/测试；PG 与内存 store 跑同一契约测试。
   - 保留 `session_events` 旧事件与 `SESSION_CONTINUED` / `SESSION_REPORTED` / `ResultPack` / `lastTurn` 既有语义，不删除、不改写。

2. **`Moss Agent Envelope v1`（内部 A2A 风格结构化消息）**
   - 定义内部结构化信封：`schema = moss.agent.v1`、`messageId`、`kind = ASSIGNMENT | REPORT`、`parts`（模型可读文本/数据块）、`artifacts`（可选引用）、`metadata`（`assignmentId`、`requestId`、`fromSessionId`、`toSessionId`、`nodeId`、`source`）。
   - Agent 消息走结构化信封；系统侧的归属、幂等与受信任元数据不再依赖「【来自子会话】」等正文前缀（可读正文为兼容模型与既有提示词仍保留旧前缀，但不作为可信依据）。人类消息保持普通文本，不带信封。
   - 信封元数据由受信任的插件 / Control 写入；不能把用户或模型随手写的 JSON 当成 Agent 消息。技术设计需明确在 stock DSH 上承载信封的方式（不改 DSH 内核、不 fork DSH）；不得只在内存中保留。
   - `session_events` 的 `TURN_STARTED` / `TURN_ENDED` 等事件带上 `assignmentId`、`source`、`messageId` 归因；不复制 turn 正文。
   - 本版只做信封消息在聊天流中的展示层 block（ASSIGNMENT / REPORT 卡片、折叠、复制正文、产物预览与多产物折叠），不做通用聊天卡片体系或任务面改版；交互与样式以 `interface.md` 为权威。

3. **派发前落账与幂等**
   - `session_continue`、`session_spawn`、`session_dispatch execute` 的每个目标在调用 stock DSH prompt **之前**先向 Control 创建 Assignment；`requestId` 与 prompt/信封使用同一个值。
   - 重复提交同一 `requestId`：返回已有 Assignment，不再发第二次 prompt；同一 `requestId` 指向不同目标/参数时返回明确冲突错误。
   - 创建 Assignment 后写 `assignment_deliveries`（v37 内置 server 节点一条）；prompt 发出/成功/失败按事实记录（`dispatched_at` / `acked_at` / `failed_at` + `failure_code`）。
   - 同一 Session 可以先后或排队收到多笔 Assignment；上下文不拆，Session 仍是上下文容器。
   - 主会话触发的 Project Session（WORKER）轮次才创建 Assignment；人类直接从项目会话聊天、子代理（Subagent）不创建 Assignment。

4. **Report 归属、幂等与消费**
   - 子会话回传 `REPORT` 信封时带 `assignmentId`、`messageId`；Control 校验 Assignment 存在且来源 Session 等于目标 Session 后写入 `assignment_reports`（v37 仅内置 `server` 节点，node 匹配恒真；显式 node 校验留给多节点版本）。
   - 同 `(assignment_id, message_id)` 重复提交幂等；不因重试/重连重复写 Report 或重复触发既有主会话唤醒。
   - Report 按 Assignment 保存，不覆盖同 Session 其它委托；`result_packs` / `lastTurn` 继续作为 Session 级读缓存，不作为 Assignment 权威。
   - Report 存 `kind`、短 `summary`、`artifact_refs`、`source_turn_id` 等；完整正文/产物仍在 DSH JSONL / artifact。
   - 保留 v33/v34 既有完成回传与主会话唤醒路径；Report 先生效再触发既有唤醒。**本版不承诺跨重启的 exactly-once 唤醒**（Outbox 落库与 drain 放 v39）。
   - 失败/取消语义：`aborted/user`、`session_stop` 取消、`forked` 仍不产生正常完成 Report；取消写 cancel 事实，不伪装成 FAILED Report。

5. **取消 / 停止 / 清队落账**
   - `session_stop` 停当前轮：对当前 active Assignment 写 `cancel_requested_at` / `cancelled_at` 与 `cancel_reason=stopped`；不产生 Report。
   - `session_stop clearQueue`：逐条对排队中/未完成的对应 Assignment 写取消事实（如 `queue-cleared`），并可在查询中逐笔看到；已终态（有终态 Report 或已取消）的不受影响。
   - 派发 prompt 失败/超时/参数失败：写 `cancel_reason=delivery-failed` 与错误事实，不留下永远无法解释的排队项。
   - 取消只追加/更新取消事实，不删除 Assignment、Delivery、Report 或事件。

6. **Attention 关联**
   - Project Session 在主会话触发的轮次中创建提问/审批 Attention 时，尽量把 `assignment_id` 写入 `attention_items`（或 payload；以技术设计为准）；对应 Assignment 的可读阶段派生为等待人工。
   - Attention 被回答/审批后，后续轮次/报告继续归到同一 Assignment；停止/取消时关联保留；不引入新的待处理 UI 或新模型工具。

7. **派生阶段与读取/消费**
   - Control 提供统一派生函数，从上述事实计算只读阶段（不落库）：
     - 无 delivery：`QUEUED`
     - delivery 已 dispatched、无 ack：`DISPATCHING`
     - delivery 已 acked 且无终态 Report：`RUNNING`（turn 事件只做归因，不单独驱动阶段）
     - waiting Report 或 Open Attention 且无终态 Report：`WAITING_INPUT`
     - 存在终态 Report：`REPORTED`
     - `cancelled_at` 非空：`CANCELLED`
     - delivery lease 过期/失联且无 ack、终态 Report 或取消证据：`UNKNOWN`（待 probe，不自动重试）
   - `session_events` 的 `source` 归因允许区分人类、主会话派发、子会话报告与系统事件；人类直接聊天不建 Assignment。
   - 新增 Control 读接口：按 `assignmentId`、`requestId`、发起 Session、目标 Session / 项目列出 Assignment 与最新 Report 摘要；现有 `session_overview` / `session_detail` / `task_get` 可加 additive 的当前/最近 Assignment 摘要（以技术设计为准），不改变既有字段语义。
   - **消费边界**：Control 系统代码是账本主消费方（幂等、投递、取消、对账）；MAIN 只通过 Control 读取摘要，不直接查 PG；前端仅做信封 block 展示层适配，聊天内容/消息事实源仍是 DSH JSONL，任务面聚合留 v39。
   - 人工直接推进不建 Assignment；人工活动摘要（best-effort 通知 MAIN）不在本版范围，不把内容写入 PG。

8. **重启对账与可观测**
   - Host 重启后重新读取 Assignment / Delivery / Report / `session_events`：
     - 已终态（终态 Report / 已取消）不重复写、不重复报告；
     - 无法确认是否送达或结束的，派生为 `UNKNOWN`，可查询、可等待 probe/迟到报告对账，**不自动重发、不改派**；
     - 迟到 Report 按 `assignmentId` 对账，幂等写入；重启前后不静默丢失、不自动重试。
   - 记录结构化日志（id、阶段、原因、计数；不含声明全文/密钥）；旧数据/旧会话继续可读，不回填上线前历史派发。
   - 现有 v27/v33/v34/v35 行为与测试回归通过。

9. **聊天流信封 block 展示层（界面定稿）**
   - 在 `moss-workbench-client` 注册 `uiConversation.userText` rule 与 `conversation.user.text.node` keyed renderer；只匹配「旧前缀 + 末尾 canonical `moss.agent.v1`」的用户消息，其他人类/旧消息/损坏信封保持普通文本。
   - ASSIGNMENT 与 REPORT 在会话右侧渲染为类型色独立卡片（靛蓝 / 绿色 / 失败红色），保持助手左侧与普通人类右侧气泡；不展示原始信封 JSON 与内部 ID。
   - 支持：长指派/长回报折叠与展开、纯图标复制干净正文、产物点击打开宿主右侧文件预览、产物超过 4 项先折叠且最多展示 20 项、长指派案例；不新增引用回复控件。
   - 仅改展示层：不改 DSH 内核、模型输入、DSH JSONL、Control/PG；布局、文案、样式与交互以 [`interface.md`](interface.md) 与 [`interface-preview.html`](interface-preview.html) 为准；[`interface-prototype.html`](interface-prototype.html) 仅作交互演示，数值与实现以 `interface.md` 为准。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| Assignment 明细页、任务面聚合改版、通用聊天卡片体系、引用回复（普通消息与 block 统一引用） | 本版 UI 只做信封消息的展示层 block；避免扩大到任务面与输入区改造；聊天事实源仍是 DSH JSONL | v39 任务面聚合 / 后续统一引用版本 |
| 外部完整 A2A（AgentCard、HTTP/gRPC、streaming、远程认证、A2A Gateway） | 内部先对齐 Task 语义；跨边界互操作是另一个复杂度 | 需要对外暴露 Moss Agent 时 |
| 多节点 / Node Registry / 配对 / 出站 WSS / Node Agent / 本地节点 / Node Bridge / DSH Proxy | 本版只跑内置 `server` 节点；节点入网属于下一阶段 | v38 · M2 |
| 持久化队列、槽位、优先级、lease 调度、Outbox 落库唤醒、exactly-once 跨重启投递 | 本版先把 Control 事实、幂等和恢复做对；调度与可靠唤醒单独成版 | v39 · M3 / v40 · M4 |
| 自动重试 / 重试工具 / attempt 上限 / 熔断 | 先做事实与恢复；自动重试需要明确授权与成本策略 | 后续单独评估 |
| 新增模型工具、改 MAIN 提示词与工具面、`dispatch_reject` | 保持工具面与 MAIN 提示词兼容；仅 WORKER 补一句「新建项目会话」初始任务归属澄清（同步 `prompts.md`）；结构化消息先落在内部信封/事件 | 有产品需求时另立 |
| 人工活动摘要 / 新的人工推进通知 / 通知策略 | 与 Assignment 账本解耦；人工直接聊天保持不进账本 | v39 通知与总台收口 |
| Android 壳、v35 通知二阶段（dismiss、需要输入通知、隐私模式、免打扰） | 与 Android 发布解耦 | v39/v40 |
| 回填上线前的历史派发 / 会话为 Assignment | 历史没有 requestId 级完整绑定，回溯会制造错误归属与额外唤醒 | 有明确审计需求时另行设计 |
| 替换 / 删除 `SESSION_CONTINUED` / `SESSION_REPORTED` / `ResultPack` / `lastTurn` | 既有读面与测试依赖；本版 additive，兼容优先 | 读模型收敛时再评估 |
| 把 Subagent 纳入 Assignment、让主会话直接控制孙级子代理 | 保持 v20/v34 责任链：项目会话是委托对象，子代理是会话内部执行细节 | 多级编排成为主场景时另立 |
| WorkItem 层级、工单级工作区、DAG、Decision Gate、跨 Principal / 多 MAIN | 与委托账本解耦，范围过大；worktree 仍由 coding skill 按需启用 | 后续按真实需求 |
| 新消息队列 / 调度器 | DSH inbox + `sessionController.prompt` 仍是唯一投递执行面；Assignment 只记事实，不做第二套执行队列 | 不引入第二事实源 |
| 主会话读取完整 transcript、聊天正文 / 报告全文入库、长期保留 | 账本只存控制事实、摘要与引用；全文在 DSH JSONL / artifact | 摘要字段不足时另立 |
| 清理 / 归档 / 硬删除 Assignment 历史 | 本版不引入生命周期清理与破坏性操作 | 有容量/合规需求时再加 |
| 持久化 `status` / 单一 FSM 状态机 | 事实 + 派生阶段足够；避免双方写状态冲突与第二套状态机 | 若外部 A2A 需要 TaskState，映射派生阶段即可 |
| 使用 v36 编号 | 本地已有 `feat/v36-workspace-files-export` 空分支占用 v36；本单元顺延 v37 | 不适用 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/domain/.../domain/`：新增 Assignment、AssignmentDelivery、AssignmentReport 等值对象与事件类型；读取时派生阶段；`Moss Agent Envelope` 相关契约 | **是**（domain / 事件白名单） | Control、适配器、测试、插件 |
| `core/application/.../application/`：新增 AssignmentService 与 `port/AssignmentStore`（或等价命名）；不修改既有端口签名，除非技术设计明确 | **是**（application / port） | Control、PG/内存 store、测试 |
| `core/adapters/postgres/`：JdbcAssignmentStore、新 Flyway 迁移 `V13__assignments.sql` | **是**（PG 存储/迁移） | 生产/预发部署、契约测试 |
| `core/harness/.../MossWebControl.java`、`MossAssembly`：Assignment Control API、幂等创建/投递/报告/取消/查询、派生阶段、事件归因、重启对账、内存 store | **是**（Control API / 组合根） | Host 插件、工作台、后续节点 |
| `core/portal/.../DshHostLauncher.java`：生产 Host 装配同步注入 `assignmentService()` | **是**（生产 Host 装配） | 所有生产/预发 Host |
| `web/src/moss-runtime-plugin.mjs`：信封发送/接收、按 assignmentId/messageId 绑定、Report 写 Control、事件 source 归因；`moss-main-dispatch.mjs`、`moss-session-tools.mjs`、`moss-task-tools.mjs`：派发前创建 Assignment、停止/清队列取消落账；新增共享 helper `moss-envelope.mjs` / `moss-assignment-client.mjs` 与 `install-profile.mjs` 随插件复制 | **是**（共享 Host 插件面 / 共享 helper） | 所有 Principal 的 Host |
| `web/src/moss-session-prompt.mjs`、`docs/versions/v24-prompt-layers/prompts.md` | **是**（仅 WORKER 补「新建项目会话」初始任务归属澄清并逐字同步；MAIN/SUBAGENT 与工具面不变） | 所有角色提示词装配与测试 |
| `web/src/moss-pending-interactions.mjs`、`moss-attention-hooks.mjs`、`moss-attention-approvals.mjs` | **否，本版不改**；Attention 的 `assignment_id` 由 Control 按当前轮事件归因/显式 `assignmentId` 关联 | 待处理、MAIN 工具 |
| `web/test/*.test.mjs`、`core/**/src/test/**` | 否 | CI |
| `docs/versions/v37-delegation-core/{prd,technical-design,test-plan,interface}.md`、`interface-preview.html`、`interface-prototype.html`、新 ADR、`docs/architecture/overview.md`、`docs/architecture/code-map.md`、`docs/architecture/multi-node-assignment/`（ROADMAP 与两份架构 HTML 的 v37 状态同步）、`README.md` | 是（架构/决策/交付文档） | 所有人 |
| `web/src/moss-workbench-client/` | **是**（仅信封 block 展示层：rule、renderer、样式与测试，见 `interface.md`） | 所有 Principal 的 Web 工作台 |
| `web/src/moss-notifications-client/`、Android overlay、`deploy/android-twa/` | 否，**本版不改** | v39/v40 |

## 多面对应

本版 GUI 改动仅限聊天流信封 block 展示层（详见 [`interface.md`](interface.md)）；多面对应如下：

| 操作 | Control API（回环） | DSH 工具 / Host 插件 | 工作台/其他界面 |
|---|---|---|---|
| 主会话派发前创建 Assignment | 新增创建接口（按 `requestId` 幂等；`POST /moss/web/assignments`） | `session_continue` / `session_spawn` / `session_dispatch execute` 先调用再发 prompt；带 Envelope v1 | 项目会话聊天流显示 ASSIGNMENT 卡片（折叠/复制/产物预览） |
| 投递 / ack / 事件归因 | 新增 delivery 记录/更新接口 | runtime plugin 写 dispatched/acked/failed；监听 claim/turn start/turn end 并带 `assignmentId` / `source` / `messageId` | 本版无变化 |
| 子会话 Report | 新增 Report 写入/查询接口 | runtime plugin 发送 `REPORT` 信封并写 Control；保留既有主会话唤醒 | 主会话聊天流显示 REPORT 卡片（成功/失败、折叠/复制/产物预览） |
| 取消 / 停止 / 清队列 | 新增取消事实接口 | `session_stop`、`clearQueue`、派发失败路径写 cancel 事实 | 本版无变化 |
| Attention 关联 | `attention_items.assignment_id` | 最小关联改动，不改待处理 UI；`attentionView` 仅 additive 返回 `assignmentId`（不新增工具参数/schema） | 本版无变化 |
| 查询 Assignment / 摘要 | `GET` 按 id / requestId / 发起 Session / 目标 Session / 项目 | 现有 `session_overview` / `session_detail` / `task_get` 可加 additive 字段（`latestAssignment` 含 `assignmentId`、`nodeId`、摘要）；`attention_list` 透传 `assignmentId` | 本版不新增 Assignment 明细 UI |
| 重启对账 | 启动/按需 reconcile 读取事实 | runtime plugin 上报迟到 Report / turn 事件 | 本版无变化 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | PG 迁移新增 `assignments` / `assignment_deliveries` / `assignment_reports`；`attention_items` 增加 `assignment_id`；`session_events` 可记录 `assignment_id` / `source` / `message_id`；Project（Task）/ Session / Assignment 带 `node_id` 默认 `server`；空库与已有库迁移通过；PG/内存 store 跑同一契约；`ArchitectureTest` 通过 | PG 契约测试 + 内存契约测试 + 迁移测试 + `mvn verify` | T1、T1b、T1c、T1d、T12 |
| A2 | `session_continue` / `session_spawn` / `session_dispatch execute` 每次派发都在 DSH prompt 前创建 Assignment（含 requestId、dispatcher/target、node、mode、brief_message_id）；同一 requestId 重试返回同一条、不重复发 prompt；同 requestId 不同目标返回冲突；同 Session 两笔派发各自独立 | 插件单测 + Control/PG/内存契约测试 | T1b、T2、T14、T15、T16 |
| A3 | 内部 `Moss Agent Envelope v1` 字段与校验完整；Agent 消息带信封、人类消息无信封；系统归因与幂等使用的信封元数据来自受信任插件/Control，不靠正文前缀（可读正文为兼容模型仍保留既有前缀，但不作为可信依据）；`session_events` 的 turn 事件带 `assignmentId` / `source` / `messageId` 且不复制正文 | 插件单测 + 事件契约测试 | T3、T14、T15、T17 |
| A4 | 每条 Report 按 `assignmentId` 归属；重复 `messageId` / 重放幂等；同 Session 两笔 Assignment 的 Report 互不覆盖；`progress / waiting / ready / blocked / failed / dropped` 可区分；Report 摘要与 artifact 引用落库，完整正文仍在 DSH/artifact；`result_packs` / `lastTurn` 既有语义不变 | 插件/Control 单测 + PG 幂等用例 | T1c、T4、T5、T18 |
| A5 | `session_stop` 停当前轮、`clearQueue`、派发失败、用户取消分别写对应取消事实与原因；已终态 Report 或已取消的 Assignment 不被重复影响；取消不删除事实；停止/取消不伪装成 FAILED Report；取消后同 Session 可新建 Assignment | 插件/Control 单测 + 真实 Host 走查（环境允许时） | T6、T14、T16、T18、T20 |
| A6 | 主会话触发的轮次中产生提问/审批 Attention 时关联 `assignment_id`，读模型可派生等待人工；回答/审批后继续归到同一 Assignment；人类直接聊天的 turn 带 `source=HUMAN` 且不建 Assignment；Subagent 不建 Assignment；不新增待处理 UI | 插件/Control 单测 | T7、T17、T19 |
| A7 | 派生阶段覆盖七种条件且读取时计算，不写 `status`/`stage` 列：QUEUED / DISPATCHING / RUNNING / WAITING_INPUT / REPORTED / CANCELLED / UNKNOWN；同一事实变化后阶段重算；不存在非法状态转换写入路径；终态与取消优先级明确 | Control 单测（事实组合用例） | T8 |
| A8 | Host 重启后，已终态不重复处理；已投递/未确认的 Assignment 派生 UNKNOWN 且可查询；迟到 Report 按 assignmentId 幂等对账；无自动重发/改派；无静默丢失；重复 turn/end、重复事件不重复报告/重复唤醒 | Host 重启/对账测试 + Control 单测 | T9、T18 |
| A9 | Control 读接口可按 id、requestId、发起 Session、目标 Session / 项目查询 Assignment 与最新 Report 摘要；`session_overview` / `session_detail` / `task_get` 可添加 additive 字段（`latestAssignment` 含 `assignmentId` 与摘要，`nodeId`），`attentionView` additive `assignmentId`，旧字段语义不变；MAIN 通过 Control 摘要消费，不直接查 PG；本版无 Assignment 明细 UI | Control/插件/读面契约测试 | T5、T10、T19 |
| A10 | PG 只存控制事实、摘要与引用：不存 prompt/回复/思考/工具输出/完整 Report 正文；聊天内容与消息卡仍来自 DSH JSONL；`session_dispatch` 临时 plan 不落账本；无 `assignment_events` 新表（复用 `session_events`） | 契约测试 + 代码/迁移审查 | T11 |
| A11 | 旧 v27/v33/v34/v35 派发、回传、`session_dispatch`、DORMANT、待处理、通知行为回归通过；无数据库模式不回归；无 WorkItem、无工单目录；日志不含声明全文/密钥；文档与 ADR 同步 | 全量 `mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`、`python3 scripts/check_docs.py` | T12、T13、T21 |
| A12 | 本版 UI 改动仅限信封 block 展示层；无 Android、通知、节点注册、调度器、外部 A2A Gateway 改动；未新增模型工具、未修改 MAIN 提示词与工具面；WORKER 提示词仅补「新建项目会话」初始任务归属澄清并与 `prompts.md` 逐字同步；`v37` 编号/`V13`（人工核对）/ADR 编号（`next_number.py`）符合仓库约定 | 代码审查 + 文档审查 + `next_number.py` | T13、T22 |
| A13 | 聊天流仅对「旧前缀 + 末尾 canonical `moss.agent.v1`」消息渲染 ASSIGNMENT/REPORT block；隐藏原始信封与内部 ID；卡片支持长正文折叠、纯图标复制干净正文、产物预览与多产物折叠；人类/旧消息/损坏信封保持普通文本；既有正常消息与助手布局不回归 | `web/test/moss-workbench-client.test.mjs` + `node --test web/test/*.test.mjs` + 预发 UI 走查（环境允许时） | T22、T23 |

观测指标（不设数字门槛，只看可追踪）：Assignment 创建数、派生阶段分布、重复 requestId 命中数、重复 messageId 命中数、取消原因分布、Report 写入/唤醒成功失败数、`UNKNOWN` 数、重启对账结果。

## 依赖与前置

- 基于 `origin/main`（v35 已合并；v33/v34 的回传、DORMANT、`session_dispatch`、`session_detail`、`clearQueue`、Attention 桥均已存在；2026-12-24 多节点 A2A 设计修订随本分支同步，来自本地设计分支 `docs/multi-node-a2a-ledger`）。
- 现有 `mossMainDispatch`、`turnOrigins` 见 `web/src/moss-runtime-plugin.mjs`；现有派发来源工具见 `web/src/moss-session-tools.mjs`、`web/src/moss-task-tools.mjs`、`web/src/moss-main-dispatch.mjs`；Control 读模型见 `core/harness/.../MossWebControl.java`。
- Flyway 最新为 `V12__android_notifications.sql`；本版新增 `V13__assignments.sql`（已落地）。
- 新 ADR 编号由 `python3 scripts/next_number.py` 确认（本单元已占用 `0038`，后续候选 `0039`）。
- 版本编号说明：`v36` 已被本地分支 `feat/v36-workspace-files-export` 占用（无独有提交、无 PR、无远端分支）；本单元使用 `v37`。
- 不改 DSH 核心、不 fork `@deepseek-ai/*`；不引入第二套队列/执行器；不新增模型工具；除 `web/src/moss-workbench-client/` 的信封 block 展示层外，不修改 `web/src/moss-notifications-client/` 与 Android 壳。
- 关键实现决策已由技术设计定案：`Moss Agent Envelope v1` 以多个 text part 由 stock DSH JSONL 持久化（技术设计 §5.2）；`session_events` 归因字段列化（§3.4）；`UNKNOWN` 由过期 lease / 未对账事实派生，不引入 `status` 字段（§7.4）。
- 本机环境：JDK 25 / Maven 3.9.16 / Docker 可用；`XIAOMI_API_KEY` 未设置，真实 DSH 模型走查按实际条件记录为未执行或由所有者提供环境。
