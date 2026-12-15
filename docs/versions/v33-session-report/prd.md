# v33 · 子会话完成回传主会话（需求）

> 状态：已确认（2026-12-15 所有者确认；第 1 关锁定）。

## 用户与场景

- **谁在用**：Moss Web 里的个人使用者（主会话与项目会话的 owner）。他们在主会话里把任务派给项目会话（或让主会话新建项目会话），然后希望只留在主会话里就完成“派活 → 收结果 → 下一轮”的循环。
- **场景**：主会话通过 `session_continue` 给已有项目会话发下一轮消息，或通过 `session_spawn` 新建项目会话并下发首条说明；项目会话跑完后，用户应当能在主会话里直接收到它的结果并继续操作，不必切到子会话查看状态。
- **现在的问题**：v27 只做了“主会话 → 项目会话”的派发与接续；项目会话完成后只写结果包、收件箱与状态灯，不会主动通知或唤醒主会话。用户必须自己点进项目会话看状态，再回到主会话转述结果。v27 当时明确把“完成后自动唤醒主会话汇报”留到后续版本（见 [v27 需求](../v27-main-dispatch/prd.md)）。
- **现在用什么替代**：主会话调用 `session_overview` / `task_get` 查结果包；或用户手动进入项目会话查看回复，再回到主会话继续。

## 范围

### 做

1. **按轮记录触发来源**：项目会话（WORKER）的每一轮都标明触发来源——主会话派发/创建（`session_continue` / `session_spawn` 的首条说明）还是人在项目会话里直接触发。来源按**轮**精确归属，不把“主会话曾派过一次”泛化成整个会话。
2. **完成/失败回传并唤醒主会话**：主会话触发的轮次结束时——
   - 正常完成（`turn/end` 的 `reason` 为空或 `completed`）：向主会话投递一条自包含简报，并唤醒主会话开始新一轮；
   - 失败（非 `completed` 且不是停止/取消或合成边界的异常终态，如 `error` / `blocked` / `max-tokens` / `interrupted`）：同样回传失败简报（带原因与错误信息）并唤醒主会话；
   - 被用户或主会话停止/取消（`aborted` 各 cause，如 `aborted/user`、`session_stop` 的取消）以及合成边界 `forked`：不回传，也不唤醒主会话。
3. **只做项目会话（WORKER）**：子代理（Subagent）继续走现有 DSH `delivery:'parent'` + `wait_agent` 收件箱回流，不纳入本回传链路。
4. **人触发的轮次不回传**：人在项目会话里直接发消息触发的轮次（无论完成还是失败）不回传主会话，也不唤醒主会话。
5. **回传消息形态**：带固定来源标识（如 `【来自子会话｜项目：…｜会话：…｜状态：…】`），内容自包含：
   - 来源：项目名、会话名/标识、必要时任务/会话 id；
   - 状态：已完成 / 失败（失败带 `reason` 与错误码/错误信息）；
   - 摘要：**以该轮最终助手回复为准**（截断上限在技术设计定）；若该会话有 ResultPack 的待决问题/下一步/产物，也一并带出；失败时带最后助手输出（如有）；
   - 主会话不调工具即可决定如何向用户回复；需要完整细节时仍可 `task_get` / `session_overview` 拉取。
6. **唤醒语义**：主会话空闲时，回传消息立即作为新输入唤醒主会话开新一轮；主会话正在运行时，回传消息排队到下一轮，不打断当前轮、不丢消息；同一主会话的多条回传按完成/触发顺序投递。每条主会话触发的终态只回传、只唤醒一次；重复事件不重复唤醒（Host 重启丢失进程内来源、唤醒失败不重试等已声明降级见技术设计 Q1/Q3）。
7. **失败态读模型**：`session_overview` 与 `task_get` 的会话视图补上 `lastTurn`：`status`（`COMPLETED` / `FAILED` / `STOPPED` / `CANCELLED`）、`reason`（如 `completed`、`aborted/user`、`error`、`blocked`）、`errorCode`、`errorMessage`、`turn`；正常完成结果仍从 ResultPack 读取，不改变既有字段语义。
8. **提示词同步**：`moss-session-prompt.mjs` 的 MAIN / WORKER 提示词说明回传消息语义（MAIN 收到 `【来自子会话】` 时这是自动回传，应据此答复用户或决定下一步；WORKER 知道自己的最终回复会作为回传摘要）；与 `docs/versions/v24-prompt-layers/prompts.md` 逐字同步。
9. **测试与文档**：补齐插件 / Control / 提示词测试；新增本交付单元三份文档、必要的 ADR 0034；同步 `docs/architecture/overview.md` 与 `code-map.md` 的相关指针。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 子代理（Subagent）完成后回传/唤醒主会话 | 用户已确认“子会话”只指项目会话；子代理已有 stock `delivery:'parent'` + `wait_agent` 收件箱回流 | 需要主会话空闲时也自动唤醒子代理完成时另立交付单元 |
| 人在项目会话里触发的轮次同步给主会话 | 用户明确排除；本闭环只覆盖主会话派发/创建触发的轮次 | 产品需要“全局活动汇总”时另设计 |
| 主会话读取项目会话完整 transcript / 新增会话消息查询工具 | 自包含简报 + 现有 ResultPack / `task_get` / `session_overview` 已够主会话决策；控制上下文成本与实现面 | 简报字段被证明不够用时 |
| 改变回传摘要来源为 result_submit 优先 | 用户已确认“最终回复为准”；与当前自动派生 ResultPack（summary = 本轮最终回复）一致 | 需要明确结构化结论优先时 |
| 自动重试、自动续派、自动替用户回复 | 回传只触发主会话按现有提示词判断；不改变既有 `session_continue` 证据门槛与用户决策 | 有明确自动化策略需求时 |
| 专有回传卡片、新 UI 面板、状态灯改造、飞书等外部渠道推送 | 回传消息复用现有主会话对话流即可呈现；本次验收在 Web 主会话 | 需要更强视觉区分或跨渠道通知时 |
| 失败写 ResultPack 或改动结果包覆盖语义 | 失败只进回传简报与读模型；正常结果仍走 ResultPack | 需要结构化失败结果包时 |
| 对历史轮次补发回传 | 只对新产生的轮次生效，避免上线时批量唤醒主会话、产生意外成本 | 有明确补发需求时 |
| 多主会话 / 跨 Principal 支持 | 现有模型每个 Principal 至多一条未结束 MAIN | 多主会话模型落地时 |
| Host 重启后对重启前已排队的主会话派发补报；唤醒主会话失败时自动重试或改投别的会话 | 进程内来源登记不持久化、唤醒失败只记录 `SESSION_REPORTED(delivered:false)`；所有者已接受 Q1/Q3 倾向 | 需要跨重启对账或可靠投递时（见 v33 技术设计 Q1/Q3） |
| 改 DSH 核心 / fork DSH | stock `sessionController.prompt` 与事件已足够，Moss 插件 + Control 落地 | 上游缺必要 seam 时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| [`web/src/moss-runtime-plugin.mjs`](../../../web/src/moss-runtime-plugin.mjs) | **是**（所有 profile 共用的运行时插件；本次改它的分支） | root 会话事件、turn 审计、v32 停止后接续、偏好/项目 Remote |
| [`web/src/moss-session-tools.mjs`](../../../web/src/moss-session-tools.mjs) | 否 | MAIN 工具面 `session_continue` / `session_stop` |
| [`web/src/moss-task-tools.mjs`](../../../web/src/moss-task-tools.mjs) | 否 | MAIN 工具面 `session_spawn` |
| [`web/src/moss-session-prompt.mjs`](../../../web/src/moss-session-prompt.mjs) | **是**（所有会话提示词装配） | MAIN / WORKER 提示词 |
| [`docs/versions/v24-prompt-layers/prompts.md`](../v24-prompt-layers/prompts.md) | **是**（提示词活文档，与 `moss-session-prompt.mjs` 逐字同步） | 提示词源 |
| [`core/harness/src/main/java/io/github/grandtheory/moss/harness/MossWebControl.java`](../../../core/harness/src/main/java/io/github/grandtheory/moss/harness/MossWebControl.java) | **是**（Control API） | Host 插件、工作台、CLI |
| [`core/domain/src/main/java/io/github/grandtheory/moss/domain/SessionEventType.java`](../../../core/domain/src/main/java/io/github/grandtheory/moss/domain/SessionEventType.java) | **是**（domain 事件白名单，如新增事件类型） | runtime 插件、Control、测试 |
| `core/application` 相关服务/端口（如技术设计需要查询最近轮次；改端口签名先走 ADR） | **是**（若触及） | Control、adapters |
| [`web/test/moss-runtime-plugin.test.mjs`](../../../web/test/moss-runtime-plugin.test.mjs)、[`web/test/moss-session-tools.test.mjs`](../../../web/test/moss-session-tools.test.mjs)、[`web/test/moss-task-tools.test.mjs`](../../../web/test/moss-task-tools.test.mjs)、[`web/test/moss-session-prompt.test.mjs`](../../../web/test/moss-session-prompt.test.mjs) | 否 | 插件与提示词单测 |
| [`core/harness/src/test/java/io/github/grandtheory/moss/harness/MossWebControlTest.java`](../../../core/harness/src/test/java/io/github/grandtheory/moss/harness/MossWebControlTest.java) | 否 | Control 测试 |
| [`docs/versions/v33-session-report/`](.) | 否 | 本交付单元 |
| `docs/decisions/0034-*.md` | **是**（决策记录；若技术设计需要新增） | 所有人 |
| [`docs/architecture/overview.md`](../../architecture/overview.md)、[`docs/architecture/code-map.md`](../../architecture/code-map.md) | **是**（架构文档；只改相关行/指针） | 所有人 |
| [`README.md`](../../../README.md) | **是**（状态段落；补当前交付链接） | 所有人 |

## 多面对应

| 操作 | 界面（Web 主会话对话） | 模型工具 / Control |
|---|---|---|
| 主会话创建/派发项目会话 | 主会话对话与审批；项目会话开始执行 | `session_spawn` / `session_continue`；来源标记由插件/Control 记录 |
| 项目会话完成或失败回传 | 主会话出现 `【来自子会话｜…】` 消息并自动开始新一轮 | 运行时插件监听 `turn/end` → 投递回传并唤醒主会话；Control 记录事件/读模型 |
| 主会话醒来后查详情 | 回传消息本身自包含；工作台现有项目树/结果包不变 | `task_get`（完整 ResultPack）、`session_overview`（状态与最近摘要/失败态） |
| 人在项目会话直接对话 | 项目会话正常对话，不触发主会话消息/唤醒 | 无回传；来源为 HUMAN 的轮次不进入回传链路 |
| 停止/取消子会话轮次 | 停止按钮 / 主会话 `session_stop` 后子会话保持静止 | `sessionController.cancel`；不回传、不唤醒 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | 主会话用 `session_spawn` 创建项目会话并下发首条说明；该轮正常完成 → 主会话收到一条带来源标识的自包含简报并被唤醒开新一轮，摘要以本轮最终助手回复为准 | 插件/Control 单测：spawn 后伪造 worker `turn/end(completed)` 触发回传与 MAIN `prompt`；本地真实 Host 走查 | T1 |
| A2 | 主会话用 `session_continue` 派发到已有项目会话；该轮正常完成 → 回传并唤醒主会话，带关联信息与来源标识（含派发时的 `reason`）；若存在 ResultPack 的待决问题/下一步/产物则一并带出 | 插件/Control 单测：continue 后 worker `turn/end(completed)` 的回传内容字段断言 | T2 |
| A3 | 主会话触发的轮次以失败终态结束（如 `error` / `blocked` / `max-tokens`）→ 回传失败简报（状态失败、原因与错误码/信息、最后输出如有）并唤醒主会话 | 插件/Control 单测：worker `turn/end` 各失败 reason；断言消息含原因字段 | T3 |
| A4 | 人在项目会话里直接发消息触发的轮次（完成或失败）→ 不回传、不唤醒主会话 | 插件单测：无 MAIN 来源标记的 worker `turn/end` 不触发回传；Control 测试确认来源 | T4 |
| A5 | 被用户或主会话停止/取消的轮次（`aborted/user`、`session_stop`）→ 不回传、不唤醒主会话 | 插件单测：worker `turn/end(aborted/user)` 不触发；`session_stop` 路径不触发 | T5 |
| A6 | 每个主会话触发的终态恰好回传/唤醒一次；重复事件/重放不重复；主会话运行中回传消息排队，不打断当前轮，之后自动处理（主会话当前轮出错/被停止时按技术设计 Q7 已知限制）；多条回传按完成/触发顺序不丢（Host 重启与唤醒失败按技术设计 Q1/Q3 已声明降级） | 插件/Control 单测：重复 `turn/end`、主会话 running 时排队、多条完成顺序与慢 context 串行断言 | T6、T7 |
| A7 | 回传消息自包含：含项目/会话来源标识、状态、摘要（完成时为最终回复摘要；失败为原因），带 ResultPack 的关键字段（如实有）；主会话不需要先调工具就能决定答复用户；细节仍能通过 `task_get` / `session_overview` 拉到 | 单测断言消息结构；本地真实 Host 走查主会话收到后直接回复或继续 | T8 |
| A8 | `session_overview` 与 `task_get` 的会话视图能读到 `lastTurn`：`status`（`COMPLETED` / `FAILED` / `STOPPED` / `CANCELLED`）、`reason`、`errorCode`、`errorMessage`、`turn`；正常完成结果仍从 ResultPack 读取，既有字段不回退 | Control 单测：写入不同 `TURN_ENDED` 终态后断言两个接口字段；既有 overview/task_get 用例回归 | T9 |
| A9 | 子代理（Subagent）行为不变：其完成仍按现有 `wait_agent` / 收件箱回流，不触发项目会话回传链，也不唤醒主会话 | 既有子代理/运行时插件用例回归；新增用例断言 subagent `turn/end` 不触发回传 | T10 |
| A10 | MAIN / WORKER 提示词与 `docs/versions/v24-prompt-layers/prompts.md` 同步，包含 `【来自子会话】` 语义与回传摘要说明；提示词测试通过 | 提示词单测/文本断言；`grep` 核对两份文本一致 | T11 |
| A11 | 既有 `session_spawn` / `session_continue` / `session_stop`、ResultPack 自动派生、审批/收件箱、人工创建会话不回退；构建与检查全绿 | `mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`、`python3 scripts/check_docs.py` 全绿 | T12 |

观测指标（不设数字门槛，只看可追踪）：每轮回传记录事件/日志，可查来源会话、目标主会话、终态（completed/failed）、是否唤醒；失败回传数；被跳过（人触发/停止）的轮次不产生回传事件。

## 依赖与前置

- 基于 `origin/main` `5be7151`（v31 出口/搜索、v32 停止后插话接续已合并且工作树干净）；本次版本号取 **v33**，新 ADR 取 **0034**。
- 依赖 v27 已有的 `session_continue` / `session_spawn`、`SESSION_CONTINUED` 事件、`TURN_ENDED` payload 的 `lastAssistantMessage` 与 `reason`；以及正常完成后 Control 自动派生 ResultPack 的既有行为。
- 依赖 stock DSH `sessionController.prompt` 可向主会话投递并唤醒新轮次；主会话标识由 Control `/moss/web/session/main` 提供。
- 若新增事件类型，写入 `SessionEventType`（共享面）；`session_events.type` 是 TEXT，无需 Flyway 迁移。
- 不新增模型工具：`tool-catalog.json`、`moss-role-tools.mjs` 与部署工具白名单预期不变；若技术设计证明需要新工具，重新评估共享面与白名单。
- 真实 DSH 走查需要可用 API key 与 DSH 运行环境；本机条件在第 4/6 关按 `profile.md` 核对，缺条件时以单测/集成测试为主证据并如实记为未执行。
