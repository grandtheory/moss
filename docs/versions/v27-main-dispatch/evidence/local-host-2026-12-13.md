# v27 本地真实 Host 走查（2026-12-13）

> 环境：macOS / JDK 25 / Node 24 / headless Chrome 159 / DSH `0.2.3-alpha.2`。
>
> 实例：本地 `MossWeb`（Control + DSH web 同机回环，内存存储，`--file-isolation off`，Tool Guard 关闭），profile `moss-v27-local`，浏览器入口 `http://127.0.0.1:8092/`。小米 key 从 `~/.config/moss/xiaomi.key` 注入子进程。
>
> 方法：headless Chrome + CDP 操作真实界面；Control API 与 DSH session JSONL（zstd）做旁证。临时脚本在 `/tmp/moss-v27-local/`，不入库。
>
> 数据：MAIN 一条；项目「竞品分析」（两条会话，其中一条结果包带 `openQuestions`）与「渠道复盘」（一条会话）。

## 1. 装配与提示词

| 检查 | 结果 |
|---|---|
| MAIN 首帧 | JSONL 含完整 `## 你的角色：主会话（MAIN）`，含「先判断形态」「接续的硬规则」；工具面含 `session_overview` / `session_continue` / `session_stop` |
| WORKER 首帧 | JSONL 含 `## 你的角色：项目会话（WORKER）` 与「收到以【来自主会话 开头…不属于就回复」；工具面不含三个调度工具 |
| 摘要 | `GET /moss/web/overview` 返回两个项目、三条会话；`routingState` 为 `WAITING_INPUT` / `COMPLETED`，含 `latestResult` 与 `lastAssistantMessage` |
| 上下文 | `GET /moss/web/session/{id}/dispatch-context` 返回 `taskTitle`、`label`、`status=ACTIVE`、`running=false`、`archived=false` |

## 2. 自动接续（T5 / T7）

用户在 MAIN 说：「竞品分析那个会话还差官方价格页，把定价来源补上。」

| 检查 | 结果 |
|---|---|
| 路由 | MAIN 先调用 `session_overview`，再调用 `session_continue`（DSH JSONL `tool/call` 与 `tool/result` 可查，后者含 `requestId`） |
| 关联理由 | `reason` 写明「该会话的结果包待决问题正是『官方价格页待补』…与用户要求补上定价来源完全对应」 |
| 目标消息 | 目标会话首条用户消息为 `【来自主会话｜关联：…】\n\n承接上一轮…` |
| 继续执行 | 目标会话开始执行（`bash` 扫描 `files/`），turn 正常结束，会话仍为 `ACTIVE` |
| 主会话回复 | 「已发给《竞品分析》项目会话 session-…，理由是它的待决问题正是…。不对就说不是这个。」 |
| 事件 | `session_continue` 的 `stopReason=stop` 后进入下一步；插件日志无 `SESSION_CONTINUED` 写入失败告警 |

## 3. worker 自检（T11）

对另一条「改版点草稿完成」的会话发与项目无关的「渠道政策变化」。

| 检查 | 结果 |
|---|---|
| 回复 | 「不属于本会话：本项目是「竞品分析」…「渠道政策变化整理成 files/channel.md」与该项目无关，请主会话重新派给正确的项目。」 |
| 工具 | 该 turn 只有一条 `assistant/message`，没有 `tool/call`；turn 结束后无结果包写入 |
| 会话 | 目标会话仍 `ACTIVE`，消息留在会话里 |

## 4. 发现并修复的问题

- **overview / dispatch-context 在 Tool Guard 关闭时 500**：`MossWeb` 只在 `guardEnabled` 时把 `TurnLedger` 交给 Control；本版新增的摘要与上下文直接调用 `turnLedger.current`，本地（guard 关闭）首次请求就 NPE → `E_INTERNAL`。修复：抽出 `sessionRunning()`，`turnLedger == null` 时恒为 false；`MossWeb` 改为始终注入 `TurnLedger`（Tool Guard 只管工具授权）。新增 `MossWebControlTest.overviewAndDispatchContextWorkWithoutTurnLedger`。真实 Host 复跑后摘要与上下文返回 200，运行中的 worker 显示 `running=true`、`routingState=RUNNING`。
- **`session_stop` 在原设计下停不掉 Web Host 的会话**：`MossServer.stopSession → SessionKernelRegistry.stop` 只覆盖 CLI/DM 拓扑；Web Host 的会话由 DSH 进程执行，registry 里没有 Runtime，`stop` 是空操作。首次本地走查中 `session_stop` 返回 `{"stopped":true}`，worker 却继续 step 15→16。修复：插件先 `GET dispatch-context` 校验，再调用 stock `sessionController.cancel({sessionId})`，把 `stopped` 交给 Control 记账；Control 只在没有该字段时回退 registry。复跑后 worker turn 以 `{"kind":"aborted","reason":{"kind":"user"}}` 结束，overview 回到 `running=false`，Session 仍为 `ACTIVE`。

## 5. 误派停止（T12）

对被误派且正在 sleep 600 的 worker 说「不是这个，停掉它」。

| 检查 | 结果 |
|---|---|
| MAIN | 直接调用 `session_stop`，tool result 为 `{"stopped":true}`；回复「已停止…要改发到哪一条？」 |
| 目标 turn | worker JSONL：`turn/end` 的 `reason.kind=aborted`、`reason.reason.kind=user` |
| 会话 | `dispatch-context` 仍返回 `status=ACTIVE`；overview `running=false`、`routingState` 回到 `WAITING_INPUT` |
| 记账 | `POST /moss/web/session/{id}/stop` 返回 `{stopped:true}`，Control 记录 `SESSION_CONTINUE_REJECTED`（单测断言 payload 含 `user-correction` 与 `stopped`） |

## 6. 未覆盖

- 真实 OIDC 登录与生产环境不加盖；本地是固定身份。
- 移动端粗指针本次未重跑（v25 已覆盖同一隐藏规则）。
- 会话没有自定义 label（人建会话 `subagentLabel=null`），摘要里的 `label` 回落到 sessionId；不影响派发，但界面上不美观，留给后续版本。

## 7. 审计后变更（未重跑真实 Host）

第 2 轮循环审计后补了以下改动，均只做了单测/语法检查，没有重新跑真实 Host：

- MAIN 提示词加入接续成功/多候选/无匹配/纠正/失败的逐字回复模板；WORKER 自检改为「不属于本会话：这条消息要处理的是 {请求主题}，我这边在做 {当前主题}。」；`moss-session-prompt.test.mjs` 覆盖。
- 项目行归档改为运行中前置拒绝 + 与详情页一致的确认弹窗；详情加载失败时不再按空项目直接归档。
- 客户端描述/提示词计数改为 code point；`preview()` 同步改为按 code point 截断；`SESSION_CONTINUED` 事件不再借用工具调用的 abort signal。

## 8. 审计后本地复测（2026-12-13 10:35–10:40）

> 环境同上；新实例 `MossWeb` + DSH `0.2.3-alpha.2`，storage `storage4`、profile `moss-v27-local2`、端口 8094。只用 headless Chrome 操作真实界面，未改代码。

| 检查 | 结果 |
|---|---|
| 空项目归档 | 详情点 `归档项目` 直接归档，无确认框；提示「已归档，可在“已归档”里恢复。」 |
| 空项目恢复 | 已归档详情点 `恢复项目`，项目回到默认列表，提示「已恢复。」 |
| 非空项目归档（项目行） | 行 `…` → `归档项目` 打开自定义 Modal：标题 `归档项目？`、正文「这个项目有 2 条会话、0 个结果包…」、按钮 `取消` / `归档`；取消后不归档，确认后归档并提示 |
| 运行中拒绝 | 项目会话真实执行 `bash sleep 120` 时，从项目行点 `归档项目`：直接提示「有会话正在运行，先等它结束或停止后再归档。」，没有确认框、没有归档 |
| 桌面详情入口 | 详情顶部直接显示 `编辑配置` / `归档项目`，与 interface 一致 |
| MAIN 提示词 | MAIN 会话 JSONL 含「接续相关回复（逐字使用）」全部模板与「选排队 → session_continue 并传 queued:true」 |
| WORKER 提示词 | 项目会话 JSONL 含「不属于本会话：这条消息要处理的是 {请求主题}，我这边在做 {当前主题}。」；工具面没有 `session_overview` / `session_stop`，`session_continue` 只出现在 `message_agent` 的说明文字里 |

本地限制（与 §4.5 一致）：内存 `InMemoryTaskFiles` 不建项目会话目录。第一次在任务目录不存在时创建会话，打开后停在「选择工作区」；补建 `workspace/tasks/<taskId>/files` 后，新开的会话正常显示输入框并执行。这不是 v27 代码回归。
