# v34 · 主会话调度升级与会话生命周期修正 · 测试方案

> 状态：第 4 关定稿（2026-12-16，随 [技术设计](technical-design.md) 一并确认）。
>
> 关联：[需求](prd.md)（验收 A1–A12）、[界面说明](interface.md)。

## 1. 验证范围与命令

| 验什么 | 命令 | 期望 |
|---|---|---|
| 文档相对链接 | `python3 scripts/check_docs.py` | 退出 0 |
| Java 构建/测试/架构约束 | `mvn -B -f core/pom.xml verify` | 全绿（无 Docker 时 PG 用例按 profile 如实记未执行） |
| Web 插件与提示词单测 | `node --test web/test/*.test.mjs` | 全绿 |
| 新 ADR 编号 | `python3 scripts/next_number.py` / `python3 scripts/next_number.py --claim 0035` | 定号前 `--claim 0035` 退出 0（可用）；交付落盘后脚本打印下一个空号 0036，`--claim 0035` 报占用并退出 1 |
| 真实 Host 走查 | 本地/预发 profile + API key | 按 §4 记录证据；缺条件如实记未执行 |

> 只验改动面；不跑全量业务回归，除非所有者指令。

## 2. 验收 → 用例映射

| 验收 | 用例 | 层级 | 主要断言 |
|---|---|---|---|
| A1 运行/停止/接续不结束会话 | T1 | Java + Web 单测 + Host 走查 | 正常完成、`session_stop`（含/不含 clearQueue）、`session_continue` 后 `status != ENDED`、`resumable=true`；可再次 `session_continue` |
| A2 Host dispose 可续唤醒 | T2 | Java + Web 单测 + Host 走查 | `session/disposed` → DORMANT + `SESSION_DISPOSED`；`dispatch-context` 返回 dormant/resumable；`session_continue` 成功 resume；重新 `session/created` → adopt → ACTIVE；`disposedRoots` 不再拒绝恢复后 pre-step；历史/结果包/files 可读 |
| A3 真正终态拒绝继续 | T3 | Java + Web 单测 | create-failed 保持 ENDED；`session_continue` 返回 `E_SESSION_ENDED`；prompt 找不到历史调用 `unresumable` → ENDED + `SESSION_ENDED`；详情与结果仍可读；重新 `session/adopted` 不会复活 create-failed（除非 DSH 再次采纳，按既有边界） |
| A4 侧栏全部/活跃切换 | T4 | 前端单测 + 本地 UI 走查 | 切换条位置/显隐、活跃列表替代项目树不重复、needs→running→done 排序、同行 `lastActiveAt` 倒序、行三要素、选中保留状态灯、右键菜单、打开清绿点、归零自动回全部、无活跃隐藏、项目树与顺序不变、无强展开、主会话入口无新增状态 |
| A5 session_overview 筛选与计数 | T5 | Java + Web 单测 | 独立 `SessionStateProjector` 状态判定/计数单测；state 七值筛选、taskId、counts 全量不受 sessions 限制；既有字段不回退；dormant/resumable 字段；attention NEEDS 优先 |
| A6 会话详情与全树只读 | T6 | Java + Web 单测 + Host 走查 | Control detail 鉴权/字段完整；插件合并子代理只读列表与 activity；诊断降级 `subagentsUnavailable`；主会话能读项目会话下子代理但 `subagent_stop` 拒绝孙级 |
| A7 方案级一次确认 | T7 | Web 单测 + Host 走查 | `plan` 不创建/不发送、记录 `DISPATCH_PROPOSED`、返回 limits/warnings/busy 警告；`execute` 单次调用整批创建/发送；拒绝=不调用 execute 无副作用；单条强关联 `session_continue` 仍自动无额外确认；提示词逐字含方案模板 |
| A8 批量结果/上限/失败/审计 | T8、T9 | Web 单测 | 并发上限 1–3；超过 8 目标拒绝；逐目标结果；部分失败不中断；依赖新项目失败 → `E_DEPENDENCY_FAILED`；busy skip/queue；`DISPATCH_EXECUTED` 含 results 与计数；单目标事件带 planId |
| A9 session_stop 清空排队 | T10 | Web 单测 + Host 走查 | live 队列 remove 顺序先清后停；冷队列经 sessionQuery inbox 读取并 remove；`rpcId` 撤销 dispatch 登记；`clearedQueue` 计数准确；不结束会话；不传 clearQueue 返回形状/行为回归一致 |
| A10 直接子代理停止与活动状态 | T11 | Web 单测 | `subagent_list` 返回 activity；`subagent_stop` 允许直接子代理 id/name，拒绝非直接/孙级/子代理调用；`interrupt` 异常映射；主会话不能停 worker 下的孙级 |
| A11 待处理闭环与审批确认 | T12 | Web 单测 + Host 走查 | attention payload interactionId/questions；`attention_answer` 路由到挂起的提问并置 RESOLVED；审批类要求 `attention_decide`；`attention_decide` 在 `allowed-once` 前不路由、非 `allowed-once` 返回 `E_NOT_CONFIRMED` 并写 `ATTENTION_ROUTE_DENIED` 拒绝审计；成功后路由 outcome 并写 `ATTENTION_ROUTED`；模型无法伪造确认 |
| A12 提示词/目录/白名单/回归 | T13 | Web + Java 单测 + 文档检查 | `PROMPT_TEXTS` 与 prompts.md 逐字同步；role tools、tool-catalog、application.yml、两份 workflow 列表含新工具；`mvn verify`、web tests、`check_docs.py` 全绿 |

## 3. 详细用例

### T1 生命周期基本不结束（A1）

- 文件：`core/harness/src/test/java/io/github/grandtheory/moss/harness/MossWebControlTest.java`、`SessionServiceWorkbenchTest.java`、`web/test/moss-session-tools.test.mjs`。
- 控制面：
  - adopt worker → `TURN_ENDED(completed)` 后 `status` 仍 ACTIVE/IDLE、`resumable=true`；`session_continue` 目标 `dispatch-context` 返回 `resumable:true,dormant:false` 并成功 prompt，不返回 `E_SESSION_ENDED`。
  - `POST /session/{id}/stop`（不传 clearQueue）后 `stopped=true`；ledger 状态不变、仍可 `session_continue`；返回仍为 `{stopped:true}`。
  - `session_continue` 完成后再次 continue 成功。
- 插件：`session_stop` 返回形状在 `clearQueue=false` 与旧测试完全一致。

### T2 dispose → DORMANT → resume（A2）

- Java（`MossWebControlTest` / `SessionServiceWorkbenchTest`）：
  - adopt worker/main 后 `POST /moss/web/session/disposed`：`sessionView.status == "DORMANT"`、`resumable=true`、`dormant=true`；DB/内存 `ended_at` 为空；事件表有 `SESSION_DISPOSED` 且无新 `SESSION_ENDED`。
  - `dispatch-context` 对 DORMANT 返回 `resumable:true,dormant:true,status:"DORMANT"`；`session_continue` 不因 DORMANT 拒绝。
  - 再次 `POST /moss/web/session/adopted` → `SessionService.adoptRoot` 把 DORMANT（task worker / main）复活为 ACTIVE（调用 `revive`）；`session_continue` 成功后 `status=ACTIVE`。
  - 已 ENDED 的 session 收到 `session/disposed` 保持 ENDED，不写 `SESSION_DISPOSED`、不复活。
  - 历史/结果包/详情查询不依赖内存 Host，disposed 后仍返回 `latestResult`、`lastAssistantMessage`、`attention`。
- Web（`moss-runtime-plugin.test.mjs` / `moss-session-tools.test.mjs`）：
  - `session/disposed` 仍 post `/moss/web/session/disposed` 并清理 dispatch/turn 状态；
  - 同一 id 恢复时触发 `session/created` → `disposedRoots.delete` → pre-step 不再 `/moss/web/turn/authorize` 被 `disposedRoots` 拒绝（旧 bug 回归）；
  - `session_continue` 目标 `status:'DORMANT'` 时调用 `controller.prompt` 并成功；
  - `controller.prompt` 抛 `session/not-found` → 调用 `/session/{id}/unresumable` → 抛 `E_SESSION_ENDED`。
- Host 走查：启动本地 Host，创建项目会话并完成一轮；触发空闲/重启 dispose（或停 Host 后重启）；主会话 `session_continue` 同一会话成功，历史与结果包仍在；记录证据。

### T3 真正终态与不可续（A3）

- `task/reserve` / `create-failed` / `task/session/discard` / `sessionCreated` 丢弃分支仍写 ENDED 与 `SESSION_ENDED(reason=create-failed)`。
- DORMANT 会话的 prompt 遇历史缺失：调用 `/session/{id}/unresumable`（校验 MAIN、归属、target），记录 ENDED + `SESSION_ENDED(history-unavailable)`；`session_continue` 返回 `E_SESSION_ENDED`；之后 detail/overview 仍可读 `latestResult` 与 `lastAssistantMessage`（历史与产物不删除）。
- MAIN 历史丢失自结束：`POST /moss/web/session/{mainId}/unresumable` `{actorSessionId: mainId}` 结束 MAIN（`SESSION_ENDED`）；随后新 root `/session/adopted` 可成为新 MAIN（`MossWebControlTest.mainSessionCanBeMarkedUnresumableThenNewRootBecomesMain`）。
- prompt admission 附近 Agent 被回收竞态（`session/not-found` + `was disposed during prompt admission`）：`session_continue` / `session_dispatch` 返回 `E_MESSAGE_FAILED`，不调用 `/unresumable`、不结束会话。
- 重启插件对 create-failed ENDED 会话不会因 `session/created` 复活（除非真实 DSH 重新采纳）。

### T4 侧栏切换（A4）

- 文件：`web/test/moss-workbench-client.test.mjs`（使用现有 fake workbench/session status 夹具）。
- 用例：
  1. 有活跃会话时 `.mw-sidebar` 顶部出现 `全部 / 活跃 N`（在 `.mw-group-head` 后、项目树前），`活跃` 的 N 计数与 `has-warn` 样式（仅含 needs 时）。
  2. 默认 `全部`：项目树完整渲染、顺序与开关前后一致；无切换强制展开。
  3. 点击 `活跃`：项目树行消失，出现跨项目平铺 `.mw-flat-session` 行；无重复项目行/会话行。
  4. 排序：needs（黄）→ running（蓝）→ done（绿），同组 `lastActiveAt` 倒序；状态优先级 needs > running > done。
  5. 行内容：会话标题、项目名（带 `title`）、状态点（`title`/`aria-label` 待处理/进行中/本轮完成）；选中行保留 `.selected` 与状态点。
  6. 点击行调用 `openSession`；右键菜单调用同一 `contextMenus.open`（kind session）；归档会话点击给提示。
  7. 打开绿色 done 会话（`openSession` 清除 `seenDone`）后该行消失；最后一条消失时自动回到 `全部` 且切换条隐藏；之后新出现活跃时默认仍为 `全部`。
  8. 无活跃 / loading / error 时切换条不渲染；恢复后按活跃数出现。
  9. 原有项目树测试回归：`groupBy='flat'` 既有单列表行为不变；活跃视图不影响 `groupBy` 设置；主会话按钮仍只有自身灯，无汇总。
  10. 删除强制展开副作用：状态从 idle→running 时不会修改 `snapshot.expanded`。
  11. 可访问性：切换容器 `aria-label="会话视图"`，活跃按钮 `aria-label="活跃会话 {N}"`；`prefers-reduced-motion` 下 `.mw-status-dot.is-ongoing` 关闭呼吸动画。
- 本地 UI 走查（evidence）：真实/本地服务中打开工作台，截图 `全部`、`活跃`、无活跃、打开清绿点、移动端抽屉；对照 `interface-preview.html`。

### T5 session_overview（A5）

- Java `SessionStateProjectorTest`（新独立模块）：
  - 七种状态各一例，优先级顺序 ENDED > RUNNING > NEEDS > WAITING_INPUT > DORMANT > COMPLETED_UNREAD > IDLE；`counts` 聚合只返回七键且总数一致；空输入/缺失 lastTurn 的边界。
- Java `MossWebControlTest`：
  - 构造多项目/多状态会话（RUNNING、open Attention、WAITING_INPUT、COMPLETED、DORMANT、ENDED、IDLE），请求 `/overview?state=...` 分别只返回对应会话；`counts` 七键正确且不受 `sessions=1` 截断影响；`taskId` 过滤；非法 `state` 400 `E_OVERVIEW_STATE`；既有 `latestResult`/`lastAssistantMessage`/`lastTurn`/`lastActiveAt` 字段保留；`resumable`/`dormant` 正确；归档过滤仍生效。
- Web `moss-session-tools.test.mjs`：
  - `session_overview` 透传 `state`/`taskId`；非法 `state` 本地 `E_BAD_ARGS` 不发请求；返回结构原样。

### T6 session_detail 与子代理只读（A6）

- Java `MossWebControlTest`：
  - actor 非 MAIN → 403 `E_NOT_MAIN_SESSION`；目标不存在/他人 → 404；目标非项目 worker 且非自己 → 403/409 按约；归档项目可读；返回字段齐全（taskId/taskTitle/archived/sessionId/label/role/status/state/resumable/dormant/running/lastActiveAt/lastTurn/latestResult 完整/ lastAssistantMessage≤2000/attention 仅 OPEN）；无 ResultPack 时 `latestResult:null`；目标为 MAIN 自己也可读。
- Web `moss-session-tools.test.mjs`：
  - 工具注册 `session_detail`；调用 Control detail 后合并 `subagents.listDescendants`：取 child 行映射含 `activity/depth/control:'READ_ONLY'`、diagnostic 进 `subagentsWarnings`；catalog 抛错返回 `subagents:[]` + `subagentsUnavailable:true` 且不失败；信号透传。
- Web `moss-agent-tools.test.mjs`：
  - `subagent_list` 保持只返回直接子级并含 activity；
  - `subagent_stop`：按 name/id 命中直接子级调用 `interrupt(child,{kind:'ancestor',agent})` 返回 accepted；孙级/兄弟/项目会话 id/不存在 → `E_NOT_DIRECT_CHILD`；子代理调用 → `E_SUBAGENT_LEAF`；interrupt 抛错 → `E_STOP_FAILED`；主会话用 worker 子代理 id 调用不命中直接子级。
- Host 走查：主会话 `session_detail` 查看带子代理的项目会话，读到 running/inactive 状态；`subagent_stop` 对孙级失败。

### T7 方案级派发（A7）

- Web `moss-main-dispatch.test.mjs`（新独立模块插件）：
  - 插件名/ inject 注册、`install-profile.mjs` 包含新插件；工具注册包含 `session_dispatch`；`action:'plan'`：
    - 校验 1–8 目标、ref 唯一、引用存在、字段上限；
    - 只调用只读 preflight（tasks / dispatch-context）与 `POST /events DISPATCH_PROPOSED`，断言无 `task/reserve`、无 `controller.create/prompt`、无 `POST /tasks`；
    - busy continue 返回 warning，不失败；归档/ENDED/不存在 plan 整体失败并指明目标 index；
    - 返回 `planId/limits/targets/warnings`；MAIN 的 `DISPATCH_PROPOSED` payload 完整。
  - `action:'execute'`：
    - plan 缺失/过期/其他主会话/已执行 → 对应错误码，无副作用；
    - 单次 execute 完成 create_project + new_session（含 taskRef）+ continue_session 三类目标；分别调用 `/tasks`、`/task/reserve`、`controller.create/prompt`、`SESSION_CONTINUED`；不调用 `ctx.approval.request`；`mossMainDispatch.register` 带 `planId`；写 `DISPATCH_EXECUTED`；
    - 用户拒绝场景 = 只调用 plan 不调用 execute，断言无创建/发送请求；
    - `session_continue` 单条强关联路径不调用 plan/execute，仍按 v27 自动执行。
  - 边界：依赖项目失败的新建会话不调用 `/task/spawn-failed`；聚合审计 payload 超过 200 KiB 的 plan 返回 `E_BAD_ARGS` 且不写 `DISPATCH_PROPOSED`；create_project 的 `planId/batchId/index` 随 `/tasks` 交给 Control 写入唯一 `TASK_CREATED`（插件不重复写）。
- 提示词测试：`moss-session-prompt.test.mjs` 断言 MAIN 层包含方案级派发/确认/拒绝/上限/忙碌边界与单条自动接续边界，且与 prompts.md 逐字同步。
- Host 走查：主会话对话里给方案 → 用户确认 → 整批执行 → 逐目标回执（evidence）。

### T8/T9 批量结果、上限、部分失败、audit（A8）

- `moss-main-dispatch.test.mjs`：
  - 目标数 0/9 → `E_BAD_ARGS`；`concurrency` 0/4 → `E_BAD_ARGS`；
  - 并发池上限：用可控制的 pending promises 证明同时在跑目标数 ≤ concurrency（1 与 3 两档）；
  - 部分失败：一个 create_project 失败 → 其 taskRef 的新会话结果 `FAILED E_DEPENDENCY_FAILED`，其他目标成功；一个 continue prompt 失败不影响其他；`summary` 计数准确；
  - busyPolicy：running + skip → `SKIPPED_BUSY` 且不 prompt；running + queue（全局或单目标）→ prompt 且结果 `QUEUED`；
  - 逐目标事件带 `planId`；`DISPATCH_EXECUTED` 含 results/success/failure/skipped 与固定 eventId；重复 execute 返回已执行错误；
  - Host 重启（清除插件上下文）后 execute 旧 planId → `E_DISPATCH_PLAN_EXPIRED`。
- Control `MossWebControlTest`：`DISPATCH_PROPOSED`/`DISPATCH_EXECUTED` 事件可写入并幂等；`deriveWorkerOutcome` 不处理它们。

### T10 session_stop 清空排队（A9）

- `moss-session-tools.test.mjs`：
  - live：`controller.state` 返回 `{active:true,running:true,queue:[{id:'q1',placement:'queued',rpcId:'r1'},{id:'q2',placement:'steering'},{id:'q3',placement:'context'}]}`；`clearQueue:true` 只 remove q1/q2，先 remove 后 cancel（断言调用顺序），取消 `mossMainDispatch` r1；Control `/stop` 请求 body `{stopped:true,clearQueue:true,clearedQueue:2}`；返回 `{stopped:true,clearedQueue:2}`。
  - 冷/DORMANT：`state` `{active:false,running:false,queue:null}`；`sessionQuery.observeSession` 返回 inbox `next-turn:[userA, contextB], next-step:[userC]`；remove userA/userC 计 2；observation dispose 被调用；清队列前不在跑 → 不调用 cancel，`stopped:false`，返回 `{stopped:false,clearedQueue:2}`。
  - live 空闲但有排队：`state.running=false`；清队列成功但 `stopped:false`、不调用 cancel（DSH 对空闲 Agent 的 cancel 也返回 accepted，不能用它判断停了当前轮）；回复使用 `已清空《{会话}》的 {N} 条排队消息；当前没有运行中的轮次。`。
  - 无 sessionQuery 且 queue null → `E_QUEUE_UNAVAILABLE`，不调用 Control `/stop`。
  - 单项 `session/queue-item-not-found` 忽略不计数；其他 remove 失败记 warn 继续并只计成功项。
  - 不传 `clearQueue`：不调用 state/updateQueue/sessionQuery，返回旧形状 `{stopped}`，Control body 不带新字段（或 false 一致）。
  - 归档项目拒绝；ENDED 不 clear/cancel，只按既有 stop 返回。
- Control `MossWebControlTest`：`/stop` 接受 `clearQueue/clearedQueue`，事件 payload 记录；不结束时 ledger 仍可续。
- Host 走查：目标运行中排队两条，主会话停止并清队列 → 当前轮停止、两条不再启动、随后可继续派发下一轮（evidence）。

### T11 子代理（A10）

- 见 T6 的 `moss-agent-tools.test.mjs` 子代理用例；`subagent_list` 对 activity 字段 schema 断言；`subagent_stop` 工具已加入 `MOSS_AGENT_TOOLS`（PENDING/SUBAGENT deny，MAIN/WORKER 可见）由 `moss-role-tools.test.mjs` 覆盖。

### T12 待处理闭环（A11）

- `moss-pending-interactions.test.mjs`（新独立模块插件） / `moss-attention-hooks.test.mjs` / `moss-attention-approvals.test.mjs` / `moss-attention.test.mjs`：
  - **新模块装配**：`moss-pending-interactions` 提供 `mossPendingInteractions` 并注册 `attention_answer`/`attention_decide`；`install-profile.mjs` 与 `cordis.patch.yml` 包含该插件且在 hooks/approvals 之前；
  - **桥**：question open → user-questions/request 到达 attach → 外部 answer resolve → handler 返回 `AskUserQuestionAnswer`；原生先答则 bridge 条目关闭、外部 `E_INTERACTION_CLOSED`；取消/abort 清理；approval open → 外部 outcome 与原生 outcome race；两个并发条目互不串；`complete` 后 map 清空。
  - **attention payload**：ASK_QUESTION 含 `interactionId/tool/questions`；TOOL_APPROVAL 含 `interactionId/tool/toolName/callId/reason`；`moss-attention-approvals` 跳过 `session_spawn` 与 `attention_decide` 不产生嵌套项。
  - **attention_answer**：GET attention 校验 actor/OPEN/kind；审批意图问题拒绝 `E_APPROVAL_REQUIRES_CONFIRMATION`；answers 形状校验；成功调用 bridge 并写 `ATTENTION_ROUTED`（route answer）；无挂起交互 `E_INTERACTION_CLOSED`；非 OPEN `E_ATTENTION_NOT_OPEN`。
  - **attention_decide**：
    - 原生确认流程：`ctx.approval.request`（`signal` 放在请求对象内）返回 `allowed-once` 才 resolve bridge（approve→allowed-once / reject→rejected）；返回 `rejected`/`cancelled`/`unavailable` → 写 `ATTENTION_ROUTE_DENIED` 拒绝审计后 `E_NOT_CONFIRMED`，不调用 bridge、不写 `ATTENTION_ROUTED`；
    - `attention_decide` 的 approval request 被 `moss-attention-approvals` 跳过；
    - ASK_QUESTION approval intent：approve 映射到 `intent.approve` 选项标签、reject 映射 `intent.reject`；
    - 审计 payload 含 `confirmedBy:'user-native-approval'`；
    - 模型无法伪造：测试只提供 `ctx.approval.request` stub 返回 `allowed-once` 时才路由，说明没有参数开关可绕过。
  - **attention 状态**：目标 hook 在外部 resolve 后按既有 `withAttention` 将 Attention 置 RESOLVED/CANCELLED；面板刷新回退为无项。
- Host 走查：项目会话触发 `ask_user_question` → 主会话 `attention_list` 看到 → 用户回答 → 主会话 `attention_answer` → 目标会话继续/收口；触发工具审批 → `attention_decide` 弹原生确认 → 批准后目标继续、待处理消失（evidence）。

### T13 提示词、目录、角色、白名单与回归（A12）

- `moss-session-prompt.test.mjs`：PROMPT_TEXTS 与 `docs/versions/v24-prompt-layers/prompts.md` 逐字同步；MAIN/WORKER 新增要点断言；FACTS_TEXT 工具清单含 5 个新工具。
- `moss-role-tools.test.mjs`：MAIN_ONLY 包含 `session_detail/session_dispatch/attention_answer/attention_decide`；`MOSS_AGENT_TOOLS` 包含 `subagent_stop`；WORKER 看不到 MAIN_ONLY，SUBAGENT/PENDING 看不到上述；fix 测试夹具的 MAIN_ONLY 列表。
- `core/harness/src/test/.../ToolCatalogBaselineTest.java`：读取 `tool-catalog.json` 含 5 个新工具且 enabled/risk 合理。
- 静态断言：`web/test/v34-config-sync.test.mjs` 检查 `application.yml` 默认 `tool-guard-allow`、`.github/workflows/staging-deploy.yml`、`.github/workflows/online-deploy.yml` 补全列表含 5 个新工具名。
- 回归：`mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`、`python3 scripts/check_docs.py`；v14–v33 既有测试保持通过（尤其 v27 session_overview/continue/stop、v33 report/回传、v20 子代理）。

## 4. 真实 Host 走查证据

实现后写入 `docs/versions/v34-main-session/evidence/`（txt 记录 + PNG 截图；本地走查见 [local-service-2026-12-16.txt](evidence/local-service-2026-12-16.txt) 与截图，验证命令/审计结果见 [verification-2026-12-16.txt](evidence/verification-2026-12-16.txt)）：

1. **生命周期**：本地或预发 Host 创建主会话与项目会话 → 完成一轮 → 停 Host/触发回收 → 重启 → 主会话 `session_continue` 同一会话成功；记录 dispose 后 `status=DORMANT/resumable=true`、恢复后 ACTIVE 与历史保留。
2. **侧栏**：真实 Web UI（`全部`、`活跃 N`、打开绿色清除、无活跃隐藏、移动端抽屉）截图与 `interface-preview.html` 对照。
3. **方案派发**：主会话对话给出调度方案 → 用户拒绝无副作用 → 再确认一次 → 整批 3 目标执行 → 逐项目结果与 `DISPATCH_EXECUTED` 记录。
4. **停止清队列**：运行中目标排队两条 → 主会话要求停止并清空 → 当前轮停止、排队不再启动、随后继续一轮成功。
5. **待处理闭环**：提问转达与审批原生确认各一条，目标会话继续并刷新待处理面板。
6. **详情**：主会话 `session_detail` 读到子代理活动状态；对孙级 `subagent_stop` 被拒。

环境不足（无 API key、无真实 Host profile、无 Docker）时在证据文件如实注明未执行项与原因。

## 5. 第 4 关结论

1. 每条验收 A1–A12 均映射到 T1–T13 与具体测试文件/断言，无遗漏。
2. 新工具 5 个（`session_detail`、`session_dispatch`、`attention_answer`、`attention_decide`、`subagent_stop`）的目录、角色可见性、部署白名单均有测试或静态断言；新独立模块（`moss-main-dispatch.mjs`、`moss-pending-interactions.mjs`、`SessionStateProjector`）各有独立测试；不修改任何 DSH 包。
3. V11 迁移只扩展 status CHECK 约束，不新增表；测试覆盖 DORMANT 约束、ended_at 约束和部分唯一索引。
4. 真实 Host 走查覆盖生命周期、侧栏、派发、清队列、待处理、详情六类；缺条件如实记录。
