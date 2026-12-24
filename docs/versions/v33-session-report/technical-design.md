# v33 · 子会话完成回传主会话 · 技术设计

> 状态：第 3 关定稿（2026-12-15）。
>
> 关联：[需求](prd.md)、[ADR 0034](../../decisions/0034-child-session-completion-report.md)。

## 架构

### 组件与边界

沿用 v27 的三层边界，不新增运行时组件：

- **DSH Web Host**：stock `sessionController`、Agent 运行时、turn 生命周期与 inbox（`@deepseek-ai/dsh-api-session-controller`、`@deepseek-ai/dsh-agent-loop`）；不 fork、不改 DSH 包。
- **Moss 插件**：
  - `web/src/moss-session-tools.mjs`（`session_continue`）与 `web/src/moss-task-tools.mjs`（`session_spawn`）在调用 stock `sessionController.prompt` 前，把本次派发的 `requestId` 登记到 Host 进程内的 `mossMainDispatch` 服务；
  - `web/src/moss-runtime-plugin.mjs` 提供 `mossMainDispatch` 服务，按轮识别主会话触发来源，在可回传的 `turn/end` 上构造简报、投递给主会话并唤醒它，再把 `SESSION_REPORTED` 记到 Control；
  - `web/src/moss-session-prompt.mjs` 更新 MAIN / WORKER 角色提示词，说明 `【来自子会话｜…】` 自动回传的语义。
- **MossWebControl**（`core/harness/src/main/java/io/github/grandtheory/moss/harness/MossWebControl.java`）：继续是项目/会话/结果包/事件的唯一事实源；新增 `report-context` 读接口与 `lastTurn` 派生字段，不直接给 DSH 发消息。

控制面与执行面仍由 stock 接口连接：主会话唤醒走 `sessionController.prompt`，消息进入主会话的 `next-turn` 队列；`mode:'queue'` 在空闲会话上立即唤醒、在运行中的会话上排队到下一轮（DSH `session-controller` 的 `prompt` → `agent.followup` → `ReactLoopInbox`）。

### 数据流

```text
MAIN
  ├─ session_continue / session_spawn（工具）
  │    ├─ 生成 requestId
  │    ├─ ctx.get('mossMainDispatch').register({sessionId, requestId, mainSessionId,
  │    │      tool, taskId, taskTitle, label, reason?, basis?})
  │    └─ stock sessionController.prompt({sessionId: worker, requestId, mode:'queue', ...})
  │         └─ 失败：cancel(sessionId, requestId)
  ▼
WORKER 运行
  ├─ DSH agent/inbox/claimed（inbox claim 时，早于 pre-step 门）
  │    └─ runtime plugin：按 message.source.rpcId 匹配 mossMainDispatch → 记录 turn 来源
  ├─ DSH agent/pre-step（兜底匹配；若被先注册的 stock gate 直接 reject 则不执行）
  ├─ session/event: assistant/message → lastAssistant 缓存（已有）
  └─ session/event: turn/end
       ├─ 既有：post TURN_ENDED / turn/ended、v32 停止后插话接续
       ├─ 若本轮没有 MAIN 来源 → 结束（人触发/无来源）
       ├─ 若 reason.kind 为 aborted / forked → 结束（停止/取消/合成边界）
       └─ 可回传（completed / error / blocked / max-tokens / interrupted 等）
            ├─ await TURN_ENDED 落库（Control deriveWorkerOutcome 已更新 ResultPack / lastTurn）
            ├─ GET /moss/web/session/{worker}/report-context?actorSessionId={main}
            │     report-context 失败或不对应当前 turn 时退回登记 entry 与本地 lastAssistant；
            │     latestResult 只在 RESULT_READY 绑定本轮 turn/resultId 时采信
            ├─ 拼装【来自子会话｜项目：…｜会话：…｜状态：…】简报
            ├─ 按主会话串行队列投递：stock sessionController.prompt({sessionId: main,
            │     requestId: main-report-…, mode:'queue', content:[{type:'text', text: 简报}]})
            │     成功/失败均记录
            └─ POST /moss/web/events {type:'SESSION_REPORTED', ...}
  ▼
MAIN 新一轮：读到【来自子会话｜…】→ 自行回复用户或继续派发；可 task_get / session_overview 拉详情
```

### DSH 行为事实（0.2.3-alpha.3）

以下结论来自本地 upstream `dsh-desktop-upstream` 的已安装版本源码，实现与测试按这些契约写：

- `agent/pre-step` 的 payload 带 `{ agent, messages, turn, step }`（`packages/core/agent/src/runtime-types.ts`）；`messages` 是本步 claim 到的用户消息，带 `source.rpcId`。但 stock `archived-session-gate` 等 pre-step 监听器可能先于 Moss 注册并直接 reject，且 `systemPrompt.assemble` 等异常发生在 waterfall 之前，因此来源匹配的主入口是 `agent/inbox/claimed`（payload `{agent, message, turn}`，在 `ReactLoopInbox.claim` 里同步发出，早于 pre-step），`agent/pre-step` 仅作兜底。
- `ReactLoopInbox.claim('next-turn', turn)` 每次 turn 只消费一个 `next-turn` 消息，并把当前 `next-step` 全部并入（`packages/core/agent-loop/src/inbox.ts`）；`agent.followup` 追加到 `next-turn` 并尝试唤醒（`packages/core/agent-loop/src/agent.ts`）。
- `sessionController.prompt(request, signal)` 构造 `source = {kind:'user', rpcId: request.requestId}`（`packages/api/session-controller/src/index.ts`），`commands.prompt` 用 `requestId` 做接收幂等（`hasPromptRequest`，`commands.ts`）。
- `user/message` 由 `agent-loop` 在 `step()` 里追加（`packages/core/agent-loop/src/agent.ts`）；`turn/end` 的 `reason` 取值见 `TurnEndReasonMap`（`packages/core/session/src/types.ts`）。

### 共享面

- **`web/src/moss-runtime-plugin.mjs`**：所有 profile 共用的运行时插件（v32 之后本次唯一改它的分支）。
- **`web/src/moss-session-prompt.mjs` + `docs/versions/v24-prompt-layers/prompts.md`**：所有会话的提示词及其逐字同步活文档。
- **`core/harness/.../MossWebControl.java`**：Control API 与读模型。
- **`core/domain/.../SessionEventType.java`**：事件白名单（新增 `SESSION_REPORTED`）；不改端口签名，不新增表。
- **`docs/architecture/overview.md`、`code-map.md`**：只改相关指针/职责行。

## 数据模型

### 数据库

**不新增表、不改 Flyway**。`session_events.type` 是 TEXT，新增事件值只需加入 `SessionEventType` 枚举。

新增事件 `SESSION_REPORTED`（记在 worker 会话上）：

```json
{
  "sessionId": "<workerSessionId>",
  "type": "SESSION_REPORTED",
  "eventId": "evt_report_<workerSessionId>_<turn>",
  "payload": {
    "source": "CHILD",
    "mainSessionId": "<actor main session id>",
    "workerSessionId": "<workerSessionId>",
    "taskId": "<taskId>",
    "turn": 3,
    "status": "completed|failed",
    "reason": "completed|error|blocked|max-tokens|interrupted|...",
    "triggerTool": "session_continue|session_spawn",
    "dispatchRequestId": "<MAIN 派发时生成的 requestId>",
    "dispatchReason": "<session_continue 的 reason，可空>",
    "dispatchBasis": "EXPLICIT|STRONG（可空）",
    "reportRequestId": "main-report-<workerSessionId>-<turn>",
    "delivered": true
  }
}
```

- `eventId` 固定按 worker 会话与 turn 生成，Control 依赖 eventId 幂等；重复事件不产生第二行。
- `delivered` 记录向主会话投递是否成功；失败也记一行（`delivered:false`）便于追踪。

### 派生读模型：`lastTurn`

`sessionView`（`MossWebControl.sessionView`）增加可空对象 `lastTurn`，由最近的 `TURN_ENDED` 事件 payload 派生；`session_overview` 与 `task_get` 的会话条目都走它（相关会话接口也一并多出该只读字段）：

```json
"lastTurn": {
  "status": "COMPLETED|FAILED|STOPPED|CANCELLED",
  "reason": "completed|aborted/user|aborted/parent|error|blocked|max-tokens|...",
  "errorCode": null,
  "errorMessage": null,
  "turn": 3
}
```

归一化规则：

| `reason.kind` | `lastTurn.status` | `lastTurn.reason` |
|---|---|---|
| 空 / `completed` | `COMPLETED` | `completed` |
| `aborted` 且 `reason.reason.kind == 'user'` | `STOPPED` | `aborted/user` |
| `aborted` 其他 cause | `CANCELLED` | `aborted/<cause>`（无则 `aborted`） |
| `forked`（合成边界） | `CANCELLED` | `forked` |
| 其他（`error`、`blocked`、`max-tokens`、`interrupted` 等） | `FAILED` | `reason.kind` |

- `errorCode` / `errorMessage` 取 `reason.error.code` / `reason.error.message`，兼容旧 `reason.message`；无则 null。
- 没有 `TURN_ENDED` 事件或 payload 非法时 `lastTurn` 为 `null`。
- 正常完成仍写 ResultPack（`deriveWorkerOutcome` 既有逻辑，summary = 本轮最终助手回复，≤2000 字）；失败不写 ResultPack，只看 `lastTurn`。
- `routingState` 保持既有语义，不因新增 `lastTurn` 改变。

### 进程内派发来源：`mossMainDispatch`

由 `moss-runtime-plugin` 在 `ctx.provide('mossMainDispatch', ...)` 提供，只活在 Host 进程中，不落库：

```text
entry = {
  sessionId: worker session id,
  requestId: session_continue/session_spawn 传给 sessionController.prompt 的 requestId,
  mainSessionId: actor (MAIN) session id,
  tool: 'session_continue' | 'session_spawn',
  taskId?, taskTitle?, label?,
  reason?, basis?          // session_continue 审计字段，可选
}
Map<sessionId, Map<requestId, entry>>
```

- 服务方法：`register(entry)`、`cancel(sessionId, requestId)`、`match(sessionId, requestIds[])`、`remove(sessionId, requestId)`、`clearSession(sessionId)`。
- `match` 按 `requestIds` 顺序返回第一个命中的 entry，不删除；`remove` 在可回传轮次处理完后删除；`cancel` 在 prompt 失败时删除；`clearSession` 在 `session/disposed` 时清空。
- 插件内另有 `turnOrigins: Map<"sessionId:turn", entry>`：在 `agent/inbox/claimed` 命中后写入（首步 `agent/pre-step` 保留为兜底），在 `turn/end` 处理时读取并清理；`handledTurns` 在入队前同步登记，防止同一 `sessionId:turn` 重复处理；`startedTurns` 记录已见 `step/start` 的轮次，用于判断未启动 `error` 终态是否已消费消息（未启动时 DSH 会把 claim 退回 inbox，保留登记供重放轮命中）；`reportQueues: Map<mainSessionId, Promise>` 按主会话串行化投递，保证多条回传按完成/触发顺序到达，队列清理用 `then(cleanup, cleanup)` 避免派生未处理拒绝。
- 内存态限制：Host 重启后 `mossMainDispatch` 清空；重启前尚未被消费的主会话派发消息（已持久化在 DSH inbox）重启后执行时不会回传（见开放问题 Q1）。

## 接口

### 1. 内部服务 `mossMainDispatch`（Host 插件间）

`moss-runtime-plugin` 提供；`moss-session-tools.mjs` 与 `moss-task-tools.mjs` 在 `ctx.get('mossMainDispatch')` 拿服务（拿不到时 `ctx.logger.warn` 并照旧投递，不阻塞派发）。

- `session_continue`：在 `controller.prompt` 前 `register`，entry 来自 `dispatch-context` 返回的 `taskId/taskTitle/label`、`actorOf(exec)`、`reason`、`basis`；`prompt` 抛错时 `cancel`。
- `session_spawn`：审批通过、子会话创建成功后、`controller.prompt` 前 `register`，entry 带 `taskId`、`task.title`、`label`、`parent.id`；首条说明投递失败时 `cancel`。
- 两处都先 `const requestId = randomUUID()`，再 `register`，再 `prompt({..., requestId})`；`prompt` 的 `requestId` 与登记一致。

### 2. Control 新接口：读回传上下文

`GET /moss/web/session/{id}/report-context?actorSessionId={mainSessionId}`

- 鉴权与校验复用 `requireMainSession` + `requireDispatchTarget`（`MossWebControl.java`）：`actorSessionId` 必须是当前 Principal 的 MAIN，目标必须是该 MAIN 的项目会话且项目存在；否则按既有错误码 `E_NOT_MAIN_SESSION` / `E_ACCESS_DENIED` / `E_SESSION_NOT_FOUND` / `E_SESSION_UNASSIGNED` / `E_TASK_NOT_FOUND` 返回。
- 成功响应（200）：

```json
{
  "taskId": "t_1",
  "taskTitle": "竞品分析",
  "sessionId": "s_2",
  "label": "定价收集",
  "status": "ACTIVE",
  "running": false,
  "archived": false,
  "lastTurn": { "status": "COMPLETED", "reason": "completed", "errorCode": null, "errorMessage": null, "turn": 3 },
  "lastAssistantMessage": "……（截断至 2000 字，可空）",
  "latestResult": {
    "resultId": "rp_1", "taskId": "t_1", "sessionId": "s_2",
    "summary": "……", "artifacts": [], "evidence": [],
    "openQuestions": [], "nextSteps": [], "createdAt": "…"
  }
}
```

- `latestResult` 只在会话最新 `RESULT_READY` 事件的 `payload.resultId` 等于当前 ResultPack 的 `resultId` 且 `payload.turn` 等于 `lastTurn.turn` 时返回（`deriveWorkerOutcome` 自动派生时写 `turn`；`result_submit` 没有 turn）；否则为 `null`，避免把下一轮中途 `result_submit` 或派生失败留下的旧包归到当前轮。`label` 缺省回退 `sessionId`。
- 无副作用、只读；不要求项目未归档（归档后仍可读回传上下文）。

### 3. Control 既有接口变化

- `POST /moss/web/events`：接受新事件值 `SESSION_REPORTED`，落库并原样返回 `{accepted:true}`；`deriveWorkerOutcome` 对其不处理。
- `GET /moss/web/overview`、`GET /moss/web/tasks/{id}`（经 `sessionView`）的会话对象增加 `lastTurn`；既有字段与含义不变。
- 不新增模型工具；`tool-catalog.json`、`moss-role-tools.mjs`、部署工具白名单不变。

### 4. 回传消息与唤醒

**终态分类**（`turn/end` 的 `reason`）：

| reason.kind | 处理 |
|---|---|
| 空 / `completed` | 回传「已完成」并唤醒主会话 |
| `aborted`（含 `aborted/user`、`parent`、`disposed` 等）与 `forked` | 不回传、不唤醒 |
| 其他（`error`、`blocked`、`max-tokens`、`interrupted` 等） | 回传「失败」并唤醒主会话 |

**消息模板**（固定前缀，便于 MAIN 提示词识别；`{}` 为填充值）：

```text
【来自子会话｜项目：{taskTitle}｜会话：{label}｜状态：已完成】
项目 id：{taskId}；会话 id：{sessionId}
[关联：{reason}]

结论：
{summary}

待决问题：
- {openQuestions[0..2]}

建议下一步：
- {nextSteps[0..1]}

产物：
- {artifacts[0..9]}

完整结果可用 task_get 查看项目 {taskId}。
```

失败时：

```text
【来自子会话｜项目：{taskTitle}｜会话：{label}｜状态：失败｜原因：{reason}】
项目 id：{taskId}；会话 id：{sessionId}
[关联：{reason}]

失败原因：{[errorCode] }{errorMessage | reason}
最后输出：
{lastAssistantMessage}

完整结果可用 task_get 查看项目 {taskId}。
```

- `[关联：{reason}]` 仅在 `session_continue` 登记了 `reason` 时出现（≤200 字）；`失败原因` 的 errorCode/errorMessage 都为空时回退 `reason.kind`；`taskTitle`/`label` 名称缺失时回退 entry，再缺失时 `taskTitle` 用 `未知项目`、`label` 用 `sessionId`；`taskId` 缺省时输出 `（未知）`。
- 空数组节（待决问题/建议下一步/产物）整节省略；摘要为空输出固定占位 `（无最终回复）`，最后输出为空输出 `（无）`；`摘要` 与 `最后输出` 截断到 2000 字符（与 `RESULT_SUMMARY_MAX_CHARS` 一致）；`openQuestions` 最多 3 条、`nextSteps` 最多 2 条、`artifacts` 最多 10 条，每条截断 200 字符。
- `report-context` 是会话级最新读模型；插件只采信 `lastTurn.turn === 当前 turn` 的上下文（`freshContext`），否则退回本地 `lastAssistant` / 登记 entry；`latestResult` 还要求 `freshContext` 存在且本轮 `lastAssistantMessage` 非空，同时 Control 只在该 ResultPack 由本轮 `TURN_ENDED` 派生（最新 `RESULT_READY` 的 `resultId` 与 `turn` 双向匹配）时返回它，否则返回 `null`。Control 在一次 `report-context` 请求内用同一条 `TURN_ENDED` 事件派生 `lastTurn` 与 `lastAssistantMessage`。
- `summary` 取 `freshContext.latestResult.summary`（正常完成时即本轮最终助手回复，≤2000 字）；没有当前轮结果包时退回本地 `lastAssistant`（空则 `（无最终回复）`）；失败时 `lastAssistantMessage` 取本轮报告上下文的最后助手回复，若上下文不可用则退回本地本轮最后助手回复。
- `taskTitle`/`label`/`taskId` 优先 `freshContext` 的 `report-context`（仅当前 turn 对得上时），否则回退登记 entry；再不行回退 `taskId ?? '未知项目'` / `label ?? sessionId`。
- 唤醒调用：`sessionController.prompt({ sessionId: mainSessionId, requestId: 'main-report-' + workerSessionId + '-' + turn, mode: 'queue', content: [{type:'text', text: 模板}] }, signal)`；`signal` 用 `AbortSignal.timeout(5000)`。`mainSessionId` 取登记 entry 的 `mainSessionId`；空闲立即起新轮，运行中排队，不打断当前轮。同一主会话的回传按 `reportQueues` 串行投递。
- 幂等：同一 `sessionId:turn` 在入队前同步记入 `handledTurns`，只处理一次；同一 turn 的 `reportRequestId` 固定，DSH `hasPromptRequest` 再兜一层去重。
- 投递失败降级：`report-context` 失败/返回非对象/非当前 turn → 用登记 entry + 本地最后助手回复继续拼简报；`sessionController` 缺失或 `prompt` 抛错 → 记 `ctx.logger.warn`，仍写 `SESSION_REPORTED`（`delivered:false`），不抛进事件监听器；不自动重试。队列中前一条报告异常拒绝时只记 warn，后续报告继续执行。
- 成功后写 `SESSION_REPORTED`：`eventId = evt_report_<workerSessionId>_<turn>`（字符规范化后），payload 见数据模型（含 `dispatchReason`/`dispatchBasis` 如实有）；失败只记日志，不影响已完成的派发。

### 5. 提示词文本（与 `prompts.md` 同步）

`moss-session-prompt.mjs` 的 `MAIN_TEXT` 增加：

```text
- 收到以【来自子会话 开头（形如【来自子会话｜项目：…｜会话：…｜状态：…】）的消息时，这是子会话完成或失败后系统自动回传的简报，不是用户新指令：先判断它对应的项目和会话，据简报向用户汇报结论、失败原因或待决问题；需要继续安排再按形态判断调用 session_continue / session_spawn，需要完整结果或状态时调用 task_get / session_overview。
```

`WORKER_TEXT` 增加：

```text
- 被主会话派发或创建的这一轮完成或失败时，系统会把本轮最终回复作为摘要自动回传主会话并唤醒它；结论写在最终回复，待决问题、建议下一步和产物通过 result_submit 提供；被用户或主会话停止时不回传。
```

`docs/versions/v24-prompt-layers/prompts.md` 的 MAIN / WORKER 代码块同步上述原文（并加 v33 更新说明）；`web/test/moss-session-prompt.test.mjs` 的逐字同步断言保持通过。

## 分期

第 5 关按顺序实现，每步带测试；验收编号对应 [prd.md](prd.md)：

1. **Control 读模型与事件**（A8、A11）：
   - `SessionEventType` 加 `SESSION_REPORTED`；
   - `MossWebControl.sessionView` 加 `lastTurn` 派生（`lastTurnView`），覆盖 `overview` / `task_get` 响应；
   - `GET /moss/web/session/{id}/report-context`（`reportContext` + 路由）；
   - `workbenchEvents` 接受新事件；
   - `MossWebControlTest`：`lastTurn` 各 reason 映射、overview/task_get 字段、report-context 鉴权/404/200、SESSION_REPORTED 落库与幂等。
2. **插件回传链路**（A1–A7、A9、A11）：
   - `moss-runtime-plugin`：提供 `mossMainDispatch`、`agent/inbox/claimed`（+ pre-step 兜底）来源匹配、`turn/end` 回传与按主会话串行唤醒、`SESSION_REPORTED`、`session/disposed` 清理；
   - `moss-session-tools` `session_continue`、`moss-task-tools` `session_spawn` 登记/取消；
   - `moss-runtime-plugin.test.mjs`：来源匹配（continue/spawn、人触发、排队先后）、终态分类、简报内容、主会话 prompt 参数、幂等/重复事件、主会话 running 仍以 queue 投递、report-context 失败回退、prompt 失败 delivered:false、子代理不触发；
   - `moss-session-tools.test.mjs` / `moss-task-tools.test.mjs`：登记与失败 cancel 断言、服务缺失时不阻塞。
3. **提示词与文档**（A10）：
   - `moss-session-prompt.mjs` + `prompts.md` 同步 + 提示词测试；
   - `docs/architecture/overview.md`、`code-map.md` 指针更新；
   - ADR 0034、`docs/versions/v33-session-report/test-plan.md`、证据文件。
4. **收口**：`mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`、`python3 scripts/check_docs.py`、`code-audit`；真实 Host 走查（有 API key 时）覆盖主会话派发 → worker 完成 → 主会话自动回传并回复，缺条件如实记未执行。

## 开放问题

1. **Q1**：Host 重启会清空进程内 `mossMainDispatch`；重启前已排队的主会话派发消息在重启后执行，本轮不会回传主会话。当前倾向：v1 接受，不新增持久化表；把 `SESSION_CONTINUED` / `SESSION_REPORTED` 事件作为审计面，后续若需要跨重启对账，再在技术设计里补 MAIN_DISPATCHED 事件与启动对账。
2. **Q2**：被 `aborted` 或合成边界 `forked` 结束的主会话派发轮次按「不回传」处理，且保留登记直到 `session/disposed`；若 `error` 终态发生在 `step/start` 之前（如 `systemPrompt.assemble` 抛错），DSH 会 `returnClaims` 把消息退回 inbox，本轮仍发失败简报但保留登记供重放轮再次命中，因此后续重放完成会按新轮再回传一次。当前倾向：接受小量内存残留与重放多一次回传；若以后出现长生命周期大量中断/失败，再按观测做精确回收与去重。
3. **Q3**：主会话唤醒失败（主会话已结束/被处置、`sessionController` 缺失、5s 超时）只记日志与 `SESSION_REPORTED(delivered:false)`，不重试、不改投别的会话。当前倾向：接受；主会话是每 Principal 唯一活跃 MAIN，若需可靠性再加重试/通知。
4. **Q4**：主会话派发的一轮中，用户中途在 worker 里 `steer` 插话，本轮仍按主会话触发回传（来源由该 turn 首步 claim 的主会话消息决定，插话不改变来源）。当前倾向：接受；若产品希望「用户一插话就当成用户触发」，需要 DSH 在 claim 上暴露更细来源。
5. **Q5**：回传简报只带摘要与结果包关键字段（≤2000 字 + 各列表上限），不带子会话完整 transcript；主会话需要更多细节走 `task_get` / `session_overview` 或由用户打开会话。当前倾向：接受，符合 PRD A7；只有在真实使用中主会话频繁信息不足时再考虑读消息工具。
6. **Q6**：回传消息经 stock `sessionController.prompt` 进入主会话，`MessageSource` 是 `kind:'user'`，在 UI 里显示为用户侧消息（与 worker 里的 `【来自主会话】` 一致），无专门样式。当前倾向：接受，不改 DSH UI；若视觉区分成为问题再另立界面单元。
7. **Q7**：主会话当前轮若以 `error` 结束或被用户/主会话停止，DSH 不会自动消费已经排进 `next-turn` 的回传消息来开下一轮（消息不丢，等用户下一次发消息时先执行）。当前倾向：接受 stock DSH 行为并记录为已知限制，v1 不额外监听主会话 turn/end 补唤醒；若产品要求主会话出错后仍自动处理排队回传，另立修复。
8. **Q8**：`sessionController.prompt` 只在入口检查 `AbortSignal`，之后 `commands.prompt` 的 admission/resume 不再受该 signal 中断；若一次唤醒长期不 settle，同一主会话的 `reportQueues` 后续回传会排在后面。当前倾向：接受低概率限制并记录；正常 admission 很快，后续若出现卡死再给队列加整体兜底超时与告警。
9. **Q9**：同一 worker 的较早 MAIN 派发轮次若排在慢回传之后，且下一轮在该轮 `report-context` 读取前已结束，Control 的最新读模型已是下一轮，`freshContext` 校验失败，较早轮次退回本地摘要但可能丢失该轮的 ResultPack 关键字段（待决/下一步/产物）。当前倾向：接受该并发边界；回传与摘要不丢，若要保真需按 turn 查询 report-context 或在入队时快照上下文，另立改进。
