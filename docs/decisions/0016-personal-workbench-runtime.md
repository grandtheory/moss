# 0016 · 个人工作台运行模型

- 状态：已接受（2026-12-06）
- 相关：[v14 需求](../versions/v14-personal-workbench/prd.md)、[v14 界面](../versions/v14-personal-workbench/interface.md)、[个人工作台契约](0013-personal-workbench-contract.md)、[Session 与存储](0015-session-and-storage.md)、[安全边界](0001-security-boundary.md)、[Tool Guard 契约](0007-tool-guard-contract.md)

## 背景

v13 已经定下「个人工作台 = HumanPrincipal 的 Runtime」，但没有定「一个人有多个会话时，哪一个负责接活、谁派活、子会话怎么归类、用户怎么看到需要自己决定的事」。v14 要把它落成可实现的运行模型。

现有能力已经足够：

- 每个 HumanPrincipal 一个 DSH Web Host、一个 Workspace、一个 UID；
- DSH 原生 root Session、subagent Session、JSONL、子智能体目录、结果回传、`send_message` 续跑；
- Moss PG 管 Session 归属，Tool Guard 管工具授权/审计；
- DSH Web 已经是完整工作台：聊天、会话列表、子智能体、会话面板、审批卡。

因此 v14 不另造子会话运行时，也不另造一套 Agent Principal。它只补产品语义：**一个主会话、多个任务、多个执行会话、一个决策收件箱**。

## 决定

### 1. MainSession：一个 HumanPrincipal 一个

- `MainSession` 是一条 DSH root Session，Moss ledger 里 `role=MAIN`。
- 一个 Principal 最多一条未结束的 MAIN；由部分唯一索引保证。
- MainSession 是「总台」：接收用户输入、判断直接回答还是立项、创建/派发任务、汇总结果、提出需要用户决定的事项。
- MainSession 不因新建任务而结束；它固定在 Principal 的 Workspace 根。
- v14 **不预创建** DSH Session：第一个被采纳的 root Session 成为 MAIN。没有 MAIN 时，DSH 的空「新会话」就是入口；用户第一次说话后落成 MAIN。
- MainSession 不读 child 的完整 transcript；它读 ResultPack 和事件摘要。

### 2. Task（任务）：归类单位，不是执行单位

- Task 是产品层文件夹：标题、目标、验收、状态、会话、结果包、产物。
- 状态：`INBOX / ACTIVE / WAITING / DONE / ARCHIVED`。
- 一个 Task 对应 `workspace/tasks/<task-id>/`：
  - `files/`：任务存储（输入 / 产物），child 只读输入、只写发布产物；
  - `sessions/<child-name>/`：child 私有工作区，可写。
- Task 没有 TaskStep、TaskRun、工作流引擎；步骤由 Session 内部自己决定。
- Task 不直接执行，也不持有模型/工具/审批策略。

### 3. Worker Session：执行单位

- Worker Session 是一条 DSH subagent Session，`role=WORKER`。
- 每个 Worker 恰好属于一个 Task：`sessions.task_id` 非空；`parent_session_id` 指向 MainSession。
- DSH 元数据 `origin=subagent`、`parentSession`、`delegationDepth=1`、`subagent/descriptor.label` 保留，作为运行事实。
- 一个 Task 可以有 1..N 个 Worker，并行运行；同一 Task 的 Worker 可以互相独立。
- Worker 有独立 JSONL、独立 Session id、独立工作目录 `workspace/tasks/<task-id>/sessions/<child-name>/`。
- Worker 完成时，DSH 把最终回答自动回传 MainSession；产品层同时落 ResultPack。
- 用户可以进入任意 Worker 直接说话；已完成的 Worker 可以 Resume，同一 Session id，不需要审批。

### 4. 创建 Worker 只能走 `task_spawn`

- 原始 `subagent` / `subagent_fork` 工具在 v14 工具面禁用；模型只能调用 Moss 的 `task_spawn`。
- `task_spawn` 输入：`task_id`、`label`、`brief`、可选 `name`。
- `task_spawn` 做四件事：
  1. 校验 Task 属于当前 Principal 且未归档；
  2. 创建 child 工作目录；
  3. 通过 DSH `ctx.approval` 请求用户同意（原生审批卡，展示 label + brief）；
  4. 同意后调用 DSH `ctx.subagents.startActivation`，把 `childId`、`task_id`、`parent_session_id` 写入 Moss ledger。
- 用户拒绝 → 不创建；Tool 返回拒绝结果给模型，不重试同一个提案。
- 这样 Task 关联、工作目录、审批三件事在同一个工具里闭环；不依赖模型在 prompt 里写前缀。
- 子会话的 `approval/policy=never`；需要审批的外部动作回到 MainSession/root，不在 child 里弹审批。

### 5. Attention：决策收件箱，不是消息流

- `AttentionItem` 只放需要用户做决定的事：`APPROVAL / CLARIFICATION / REVIEW / BLOCKED`。
- 状态化：`OPEN / RESOLVED / EXPIRED / CANCELLED`；未处理一直存在，处理完才消失。
- 每条带：Task、Session、发生了什么、证据、可选动作。
- 来源：
  - `task_spawn` 的 DSH 审批（APPROVAL）；
  - child 通过 `send_message` 向 MainSession 提问（CLARIFICATION）；
  - child 完成、等待验收（REVIEW）；
  - child 失败、权限不足、审批过期（BLOCKED）。
- Attention 落 PG，不只存在 DSH 会话日志；MainSession 不活跃时事件不丢。
- 用户处理审批时，优先在 DSH 原生审批卡上就地处理；「待处理」页面是聚合入口，不复制审批逻辑。

### 6. ResultPack：child 的收口

- Worker 结束时产生结构化 ResultPack：
  - 一句话结论；
  - 产物（Task `files/` 下的路径/链接）；
  - 证据（来源、命令、文件）；
  - 待决问题；
  - 建议下一步。
- v14 的 ResultPack 从 child 最后一条 `assistant/message` + `turn/end` 提取；固定 schema 由产品层归一化，不要求 child 额外调用工具。
- ResultPack 落 PG；MainSession 读摘要，不读全文。
- Task 的「结果」视图读该 Task 下最新的 ResultPack 集合。

### 7. 焦点归用户

- Agent 没有 `focus / navigate / open / activate` 工具；child 只能发事件，不能发导航指令。
- 「待处理」里的「去处理」是用户点击导航；点之前不切焦点。
- MainSession 可以建议「这件事在另一个会话」，但只能渲染成用户可点的入口，不能自己切。
- 不自动打开/切换主区会话、不自动滚动；任务树可以因状态更新展开/置顶，但这不是焦点切换。

### 8. UI 形态

- 产品界面直接扩展现有 DSH Web，不另做三栏壳。
- 保留 DSH 的聊天、输入框、子智能体、会话面板、审批卡、主题。
- 左栏「工作区」改为「任务」树：任务组下只挂会话；新建会话 / 文件收在任务标题行 hover；默认只展开当前任务；主会话固定在最上面；「待处理」是独立决策收件箱。
- 详细界面见 [v14 界面](../versions/v14-personal-workbench/interface.md)，技术接缝见 [ADR 0017](0017-dsh-web-product-surface.md)。

## 理由

- **复用 DSH 的 subagent，不造第二套运行时。** spike 已证明创建、并行、Resume、双向消息、结果回传都成立；缺的只是产品归属和审批。
- **Task 只是文件夹。** 引入 TaskStep/TaskRun 会把个人助理变成工作流引擎，和「用户直接进 Session 说话」冲突。
- **`task_spawn` 是唯一入口。** 原始 `subagent` 没有 task_id/cwd，靠 label 前缀关联太脆；一个工具把归属、目录、审批闭环。
- **Attention 必须落库。** DSH 会话日志是执行日志，不是产品收件箱；MainSession 休眠时也要能对账。
- **焦点不能交给 Agent。** 用户在多会话并行时，最怕界面被自动切走；导航只能是用户动作。

## 后果

- `sessions` 增加 `role/task_id/parent_session_id/subagent_label`；新增 `tasks`、`attention_items`、`result_packs`、`session_events`。
- 新增 `task_create`、`task_update`、`task_spawn` 三个 Moss 工具；原始 `subagent`/`subagent_fork` 禁用。
- 新增 DSH host 插件与 client 插件；DSH stock session controller 保留，不替换。
- 现有「一个 scope 一个 open Session」的唯一索引要拆成 MAIN / entry 两条；Task Worker 允许多条。
- v14 不做完整 cancel/interrupt、不做每 child 独立模型/persona、不做飞书/移动端。
- 未决：MainSession 是否在 Host 启动时预创建；ResultPack 是否要求 child 输出固定 schema；Attention 的自动归类策略；Task 归档与文件保留期。

## 补记（2026-12-07）

审计后对 v14 的实现口径做了纠偏，详见 [ADR 0018](0018-v14-audit-corrections.md)。本文正文保留历史决定，不重写；以下为更正：

- UI 文案统一为「项目」；本文正文中的「任务」「任务树」「任务组」「新建任务」为历史用词，以项目为准。
- 项目行 `+` 不再直接建会话；它打开 MainSession（标题「让主会话新建会话」）。`/moss/web/task/session` 与 Remote `linkTaskSession` 已移除，Worker 只由 `task_spawn` 创建。
- 工具面实际为 `task_create`、`task_update`、`task_spawn`、`task_list`、`task_get`、`result_get`、`attention_list`、`result_submit`、`attention_ask`；`task_list` / `task_get` / `result_get` / `attention_list` 只读，`result_submit` / `attention_ask` 供 Worker 使用。
- Task 状态：`markActive` 在首次 spawn / reserve；BLOCKED 使 `ACTIVE → WAITING`；REVIEW 置 RESOLVED、有 Worker Session 且无其他 OPEN 项（不计 APPROVAL）才置 DONE；REVIEW 不置 WAITING。
- Worker 结束只有 `task_spawn` 创建（`subagent_label` 非空）、`completed` 且有最终文本才写 ResultPack + REVIEW；其他情况写 BLOCKED，不写也不覆盖 ResultPack。summary 截断 `RESULT_SUMMARY_MAX_CHARS`（2000）字符，artifacts 扫 `files/` 最多 `RESULT_ARTIFACT_MAX`（50）个相对路径。
- 事件覆盖 turn / session / spawn / task / attention / result；Task 级事件用 `task-<taskId>` 作为 `session_id`，该列仍 NOT NULL。
- 不引入 `MOSS_WORKBENCH` feature flag；v14 工作台随 profile 插件启用。
- 安全口径：外部动作审批不在 v14 范围，Tool Guard `ask` 失败关闭并表现为 BLOCKED；项目目录不是安全边界，隔离只靠每 Principal UID。
- 客户端安装 / 构建口径（`index.mjs` + `client.js`、不用 esbuild）见 [ADR 0017](0017-dsh-web-product-surface.md) 补记与 [ADR 0018](0018-v14-audit-corrections.md) §9。

## 补记（v15，2026-12-07）

v15 起，人可以直接从项目行创建 Worker，重新引入 `/moss/web/task/session` 与 Remote `linkTaskSession`，并放宽 ResultPack 派生范围。本补记取代上一节（v14 补记）中「项目行 `+` 只打开 MainSession」「只有 `task_spawn` 创建、`subagent_label` 非空才派生」两条，以及 [ADR 0018](0018-v14-audit-corrections.md) §2/§4；详见 [ADR 0020](0020-human-created-project-worker.md)。`task_spawn` 路径与审批保持不变。
