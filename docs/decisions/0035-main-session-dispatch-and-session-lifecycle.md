# 0035 · 主会话调度升级：休眠可续会话与方案级一次确认

- 状态：已接受
- 日期：2026-12-16

## 背景

v27（[0029](0029-light-projects-and-session-continuation.md)）把主会话变成项目会话的调度入口，v33（[0034](0034-child-session-completion-report.md)）补上了子会话完成/失败自动回传主会话。实际使用暴露出三个缺口：

1. **生命周期语义有缺陷**：DSH 在 Host 优雅停机、空闲回收（默认 8h）或重启时会对所有 root 会话发 `session/disposed`。插件上报后，Control 把 Moss ledger 写成 `ENDED`，主会话再 `session_continue` 被 `dispatch-context` 的 `status === 'ENDED'` 挡回 `E_SESSION_ENDED`，尽管历史 JSONL 与产物仍在、stock `sessionController.prompt` 可以 resume 同一会话。安静/休眠被误判成“离职”。
2. **状态看不清、派发做不到**：活跃会话呼吸灯已有，但藏在项目树；`session_overview` 只能按项目读有限摘要，不能跨项目按状态筛选、读单会话完整详情或下属子代理；新建/批量/并行派发要逐条弹 `session_spawn` 原生审批；`session_stop` 不能清空已排队消息；待处理只能看，不能在主会话闭环。
3. **主会话调度缺少闭环工具**：没有方案级确认的批量派发、没有会话详情、没有直接子代理停止、没有待处理回答/审批的有据路由。

## 决定

### 0. 扩展方式：只注入 Moss 插件，不改 DSH 核心

- 不修改、不 fork `@deepseek-ai/*` 任何 DSH 包，不替换 stock `sessionController`；所有 DSH 能力通过 Cordis 插件注入面使用：`inject`/`ctx.get` 取 stock 服务（`sessionController`、`agents`、`subagents`、`approval`、`userQuestions`、`sessionQuery`、`workspaceRegistry`），`ctx.on`/`tools.register` 注册监听与工具，`approval/request`、`user-questions/request` 用公开 waterfall 参与，`ctx.provide` 暴露 Moss 进程内服务。
- 新能力按独立模块落地，不塞进既有巨型插件：
  - `web/src/moss-main-dispatch.mjs`：方案级派发（`session_dispatch` plan/execute、plan 草稿、并发池、审计）。
  - `web/src/moss-pending-interactions.mjs`：待处理转达/审批桥 `mossPendingInteractions` 与 `attention_answer` / `attention_decide`。
  - `core/domain/.../SessionState.java` + `core/application/.../SessionStateProjector.java`：会话状态分桶与计数独立模块，Control 只传事实并委托。
  - 两个新 Host 插件加入 `install-profile.mjs` 与 `cordis.patch.yml`，由平台拷贝/装配，后续可独立演进与测试。

### 1. 会话生命周期：`DORMANT` 与真正的 `ENDED` 分离

- `SessionStatus` 增加 `DORMANT`；Host `session/disposed` 把 ACTIVE/IDLE 会话转为 `DORMANT`（`resumable=true`，`ended_at` 为空），记 `SESSION_DISPOSED`，不再写 `SESSION_ENDED`。
- 只有显式创建失败（`create-failed`）与历史不可恢复（`history-unavailable`）等真正终态才写 `ENDED` 与 `SESSION_ENDED`。
- `session_continue` 接受 ACTIVE/IDLE/DORMANT，只拒绝 ENDED；冷会话由 stock `sessionController.prompt` 恢复，恢复时 `session/created` 再次触发采纳，ledger 从 DORMANT 复活为 ACTIVE。插件在 `session/created` 清除 `disposedRoots`，避免恢复后的 pre-step 被旧标记拒绝。
- `V11` 迁移：`V11__session_dormant.sql` 仅扩展 `sessions.status` CHECK 约束；不新增表，不改部分唯一索引（已以 `status <> 'ENDED'` 包含 DORMANT）。
- 读模型新增 `resumable` / `dormant`（`sessionView`）、`state` 七分桶与 `counts`（overview）。

### 2. 方案级一次派发：`session_dispatch`（plan → 用户对话确认 → execute）

- 单条强关联接续仍按 v27 自动 `session_continue`，不额外确认。
- 新建项目 / 新建项目会话 / 批量 / 并行派发改用新工具 `session_dispatch`：
  - `action:'plan'` 只校验形状与目标（读取项目、`dispatch-context`）并登记进程内草稿（TTL 30 分钟），写 `DISPATCH_PROPOSED`；不创建、不发送。
  - 主会话在对话中列出方案（目标、brief、关联理由、交付、边界、上限：最多 8 目标、最多并行 3），等用户明确确认后才调用 `action:'execute'`。
  - `action:'execute'` 按并发上限整批执行三类目标（`create_project` / `new_session` / `continue_session`），逐目标返回结果（CREATED/SENT/QUEUED/SKIPPED_BUSY/FAILED），部分失败不中断；写 `DISPATCH_EXECUTED` 与逐目标事件（带 `planId`）；批次内 `new_session` 不再逐条请求 DSH 原生审批。
  - 忙碌目标默认 `skip`，可按方案 `queue`；不打断正在跑的轮次。
- `session_spawn` 保留为单条兼容入口与既有测试回归，不再作为 MAIN 新建派发的默认路径。

### 3. 看见与管住

- `session_overview` 增加 `state` / `taskId` 筛选与 `counts`、`state`、`resumable`、`dormant`。
- 新增 `session_detail`：Control `GET /moss/web/session/{id}/detail` + Host 插件合并 DSH 子代理目录只读列表（含 activity、depth、`control:'READ_ONLY'`）；主会话能读项目会话下的子代理，但不能控制孙级。
- `session_stop` 增加可选 `clearQueue`：先清 `queued`/`steering` 排队消息（live 用 `sessionController.state/updateQueue`，冷会话用 `sessionQuery` inbox 投影；撤销对应 `mossMainDispatch` 登记），以清队列前的 `state.running` 判断是否真的在跑当前轮（避免冷会话被 `updateQueue` 恢复成空闲 Agent 后 `cancel` 返回 accepted 导致误报 `stopped=true`），再决定是否取消；不结束会话；不传 `clearQueue` 保持旧行为与旧返回形状。
- 新增 `subagent_stop`：只允许父会话（含主会话）停止自己的直接子代理。

### 4. 待处理闭环

- 独立插件 `moss-pending-interactions` 提供进程内 `mossPendingInteractions` 桥；`moss-attention-hooks`（`ask_user_question`）与 `moss-attention-approvals`（`approval/request`）把挂起交互的 `interactionId` 写入 Attention payload，并允许主会话转达答案/决定（与原生客户端答案先到先得；原生先答则桥关闭）。
- 新增 `attention_answer`（提问转达）与 `attention_decide`（审批决定）。审批类必须经过主会话的 DSH 原生确认（`ctx.approval.request`，`toolName:'attention_decide'`，`signal` 放在请求对象内）；只有用户原生确认 `allowed-once` 才路由，模型无法伪造确认。成功路由写 `ATTENTION_ROUTED`；未获确认的尝试写 `ATTENTION_ROUTE_DENIED`（不调用桥、不路由）。
- 提问里带 `intent.kind==='approval'` 的按审批处理，不能走 `attention_answer`。

### 5. 侧栏「全部 / 活跃 N」切换

- 复用前端既有 `useSessionStatus` 状态、`snapshot.attention`、`seenDone`、`.mw-status-dot`、`.mw-flat-session`、原生会话菜单；不新增后端状态。
- 选「活跃」用跨项目平铺列表替代项目树（不重复），顺序 needs → running → done，同组 `lastActiveAt` 倒序；无活跃隐藏切换；活跃归零自动回全部；原项目树不变且取消状态变化强制展开。
- 不在主会话入口新增全局状态；不新增独立调度页面。

### 6. 工具目录与部署白名单

新工具 5 个：`session_detail`、`session_dispatch`、`attention_answer`、`attention_decide`、`subagent_stop`，同步 `tool-catalog.json`、`moss-role-tools.mjs`、`application.yml` 默认 allow、staging/online workflow 补全列表、提示词与 `prompts.md`。

## 理由

- **把“是否还在岗”与“现在是否在内存”分开**：Host 回收是运行环境释放，不是产品终态；ledger 的 DORMANT 让主会话可续、界面/读模型可区分，而无需改 DSH 或另建会话。`session_continue` + stock resume 复用唯一执行面。
- **进程内 plan 草稿 + 事件审计而非新表**：方案确认是对话级 UX；plan 校验与 `DISPATCH_PROPOSED/EXECUTED` 提供可追踪审计；plan 失活只需重新 plan，不引入第二套持久化队列。
- **主会话原生确认作为审批硬门**：`attention_decide` 若只靠模型自述“用户已同意”，等于没有确认；复用 DSH 原生 `approval/request` 提供不可伪造的用户显式确认，同时不新增自定义卡片。
- **直接子级控制 + 全树只读**：避免绕过父会话的第二控制面，保持责任链与既有 v20 子代理语义。
- **不复制 DSH 状态**：侧栏活跃视图完全由既有状态派生，避免后端第二事实源与轮询同步。
- **拒绝的替代方案**：给 `session/disposed` 继续写 ENDED 再靠 reopening 特判（状态语义仍然错）；新增独立“调度台”页面或新状态色（重复与认知成本）；引入完整 Ticket/Assignment 模型（超出本版范围）；每次完成都自动唤醒主会话（噪音与 token 成本）；让主会话直接读取完整 transcript（上下文成本高，已有摘要/详情/lastTurn）。

## 后果

- 共享面影响：`MossWebControl.java`、`SessionService`/`TenancyService`、`SessionStatus`/`SessionEventType`、新增 `SessionState`/`SessionStateProjector`、`moss-runtime-plugin.mjs`、`moss-session-prompt.mjs`、`prompts.md`、`moss-role-tools.mjs`、`tool-catalog.json`、`application.yml`、部署 workflows、`moss-workbench-client/client.js`、`moss-attention*.mjs`、新增独立插件 `moss-main-dispatch.mjs` / `moss-pending-interactions.mjs`、`install-profile.mjs`、`cordis.patch.yml`；新增 Flyway `V11__session_dormant.sql`。DSH 包零修改。
- 需要更新旧测试：v27 `session_disposed → E_SESSION_ENDED` 的断言改为 DORMANT/可续；v27 `session_stop` 返回/事件形状保持兼容。
- `session_overview.state=COMPLETED_UNREAD` 在服务端是对 `lastTurn=COMPLETED` 的近似（无服务端已读游标），侧栏界面仍用前端精确 `completionUnread`/`seenDone`。
- 主会话先决定审批/提问时，转发给目标浏览器客户端的 pending waterfall 可能残留到点击或刷新（技术设计 Q4）；plan 草稿在 Host 重启后失效（Q2）；不新增数据库表。
- 恢复冷会话或清除冷队列会触发 DSH resume，可能把 DORMANT 拉回 ACTIVE（仍空闲，不自动起轮次）。
- 批次内新建会话不再逐条弹原生审批，依赖对话内方案确认（提示词约束 + 审计）；权限与归属仍由 Control 逐目标校验。
