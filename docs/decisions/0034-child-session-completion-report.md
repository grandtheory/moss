# 0034 · 子会话完成回传主会话与按轮来源归属

- 状态：已接受
- 日期：2026-12-15

## 背景

v27（[0029](0029-light-projects-and-session-continuation.md)）建立了主会话 → 项目会话的派发与接续：MAIN 用 `session_continue` 给已有项目会话发下一轮，用 `session_spawn` 新建项目会话并下发首条说明。项目会话完成后只写结果包、收件箱与状态灯，不会通知主会话；v27 明确把「完成后自动唤醒主会话汇报」列为不做，留待后续。

现在用户希望只在主会话里完成“派活 → 收结果 → 下一轮”的闭环；人直接在项目会话里发起的对话不应触发主会话回传与唤醒。难点有两个：

1. 需要按**轮**区分触发来源（MAIN 派发/创建 vs 人直接触发），而不是按会话一概而论——同一会话可能既有人聊过、也被主会话派发过。
2. 需要把结果以主会话可直接使用的形态送入主会话并唤醒它，同时主会话仍能按需查到完整结果与失败状态。

## 决定

- 只对**项目会话（WORKER）**做回传；子代理继续按 DSH `delivery:'parent'` + `wait_agent` 收件箱回流。
- 主会话用 `session_continue` / `session_spawn` 投递时，把一个按 worker session + `requestId` 的登记（`sessionId, requestId, mainSessionId, tool, taskId, taskTitle, label, reason?, basis?`）写进 Host 进程内的 `mossMainDispatch` 服务；`moss-runtime-plugin` 在 `agent/inbox/claimed`（`message.source.rpcId`；`agent/pre-step` 兜底）匹配登记，判定该 turn 是 MAIN 触发。
- 对 MAIN 触发的 turn：`completed` 与失败终态（`error` / `blocked` / `max-tokens` / `interrupted` 等）向主会话投递**自包含简报**并唤醒它；`aborted`（用户/主会话停止、取消等）以及合成边界 `forked` 不回传、不唤醒；人触发的 turn 不回传。
- 简报内容：固定来源前缀 `【来自子会话｜项目：…｜会话：…｜状态：…】`、项目/会话标识、状态与原因、摘要（以本轮最终助手回复为准，≤2000 字）、ResultPack 的待决问题/建议下一步/产物（如实有）、`session_continue` 派发时的关联 `reason`（如实有，剪报头下 `关联：…`）。通过 stock `sessionController.prompt(..., mode:'queue')` 投递到主会话并唤醒；主会话运行时排队不打断当前轮；按主会话串行投递、固定 `requestId` 与进程内 turn 去重保证只唤醒一次。
- 详情仍走既有拉取面：`task_get`（完整 ResultPack）与 `session_overview`；同时在 Control 的会话视图（`sessionView`）派生 `lastTurn`（状态 + reason + 错误码/信息），补上失败态可查，不新增读 transcript 的工具。
- 新增 `SESSION_REPORTED` 事件做审计/指标（含 `delivered`）；不新增表、不改端口、不新增模型工具、不改 DSH、不改界面。

## 理由

- **按轮来源用 `requestId` 登记 + DSH inbox claim 匹配**：`sessionController.prompt` 由 stock 生成的 `MessageSource` 都是 `kind:'user'`，无法从来源字段区分人与插件；但 `requestId` 会被 DSH 持久化到 `user/message.source.rpcId`，并在 `ReactLoopInbox.claim` 发出的 `agent/inbox/claimed`（及首步 `agent/pre-step`）中作为 `message.source.rpcId` 出现，能精确归属到具体一轮，且不受排队先后影响，也不会被更早的 pre-step 门直接 reject 吞掉。
- **不做内容前缀识别**：`【来自主会话】` 签名可以被人类输入伪造、也无法覆盖 `session_spawn` 的原始 brief；`requestId` 匹配是真实身份。
- **不自建工作队列 / 新表**：唤醒主会话复用 stock `sessionController.prompt` 与 DSH inbox，空闲即起新轮、运行中自然排队，避免第二套消息真相。
- **简报自包含 + 现有拉取面**：主会话不先调工具就能判断并向用户汇报；完整结果包/失败原因仍由 `task_get` / `session_overview` 提供，避免把整段 transcript 塞进上下文。
- **不把子代理纳入**：子代理已有 stock 父级回流；把项目会话与子代理再次混在一起会重蹈 v27 之前的对象混淆。
- **拒绝的替代方案**：所有 worker 完成都唤醒主会话（用户触发也唤醒，噪音与误派）；只靠结果包/待处理不唤醒（无法闭环，仍是 v27 的状态）；新增 UI 卡片或外部推送（超出本单元）；fork DSH 给消息加来源（部署 stock DSH 的约束）。

## 后果

- 每个 MAIN 触发的完成/失败会多一次主会话模型轮次（token 成本）；这是闭环的已知代价，v27 曾以此推迟。
- `mossMainDispatch` 是进程内状态：Host 重启后，重启前排队未执行的主会话派发消息执行时不回传（v33 技术设计 Q1 接受）；`SESSION_REPORTED` / `SESSION_CONTINUED` 事件保留审计足迹。
- 回传消息经 stock prompt 以 `kind:'user'` 进入主会话对话流，无专门 UI 样式；提示词层负责让 MAIN 识别 `【来自子会话】` 是自动简报而非用户新指令。
- 失败态仅通过 `lastTurn` 派生字段暴露，不写 ResultPack；历史多轮失败只保留最近一轮。
- 共享面影响：`moss-runtime-plugin.mjs`、`moss-session-prompt.mjs`、`MossWebControl.java`、`SessionEventType.java`、`README.md`、架构文档与提示词活文档；无数据库迁移、无部署白名单变更。
- 来源登记在未越过 `step/start` 的 `error` 终态后保留（DSH 会把 claim 退回 inbox），供同一 requestId 重放轮再次匹配；`result_submit` 写入的 ResultPack 不绑定轮次，`report-context` 仅在最新 `RESULT_READY`（自动派生时带 `turn`）与当前 `lastTurn`/Pack `resultId` 匹配时返回 `latestResult`。
