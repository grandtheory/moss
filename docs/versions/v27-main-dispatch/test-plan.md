# v27 主会话调度台 · 测试方案

> 状态：测试方案（2026-12-13，第 4 关；随技术设计一起看）。
>
> 输入：[需求](prd.md)、[技术设计](technical-design.md)、[界面说明](interface.md)、[ADR 0029](../../decisions/0029-light-projects-and-session-continuation.md)。
>
> 证据目录：`docs/versions/v27-main-dispatch/evidence/`（实现后生成）。

## 1. 环境

| 项 | 要求 | 说明 |
|---|---|---|
| Node | 20+ | `node --test web/test/*.test.mjs` |
| DSH | 目标 `0.2.3-alpha.3`；本地证据 `0.2.3-alpha.2` | `sessionController.prompt`、`systemPrompt.section`；alpha.3 由预发补 |
| 真实 Host | `npx` + `XIAOMI_API_KEY` + 本地 profile | 验证接续、自检、纠正与提示词首帧 |
| Java | JDK 25 + Maven 3.9+ | 领域/服务/Control/事件 |
| PostgreSQL | Testcontainers 或 CI | V10 迁移、JDBC store、事件查询；本机无 Docker 时 PG 用例标“未执行”，不冒充通过 |
| 浏览器 | Chromium | 项目弹窗/详情、归档、窄屏 |
| 本地数据 | 一个 MAIN、两个项目、每个项目至少两条会话 | 其中一条有 `openQuestions`，一条无结果包，一条已结束 |

## 2. 用例映射

| 验收 | 用例 | 期望 | 证据 |
|---|---|---|---|
| A1 | T1 | 字段收敛与 V10 回填正确；旧列保留 | `evidence/mvn-verify.txt` |
| A2 | T2 | 只要名称可建；描述/提示词可选；超长与旧字段被拒 | `evidence/mvn-verify.txt`、`evidence/web-tests.txt` |
| A3 | T3 | 标题/描述/提示词注入；空项无占位；MAIN 不注入 | `evidence/web-tests.txt` |
| A4 | T4 | 五类路由判断正确；弱关联不直接发 | `evidence/web-tests.txt`、本地走查 |
| A5 | T5 | 自动接续成功；消息带来源与理由；事件落库 | `evidence/web-tests.txt`、本地走查 |
| A6 | T6 | 五类边界明确报错，不静默成功 | `evidence/web-tests.txt`、`evidence/mvn-verify.txt` |
| A7 | T7 | 进行中、结果、来源标记、进入会话可见 | `evidence/web-tests.txt`、本地走查 |
| A8 | T8 | 事件字段齐全；同 requestId 不重复 | `evidence/mvn-verify.txt` |
| A9 | T9 | 归档/恢复与运行中拒绝符合界面 | `evidence/mvn-verify.txt`、`evidence/local-host-2026-12-13.md`（§8） |
| A10 | T10 | v25、移动端、既有数据、子代理消息不回归 | `evidence/web-tests.txt`、`evidence/mvn-verify.txt`（移动端未重跑） |
| A11 | T11 | worker 自检不通过时停止且不调用工具 | `evidence/local-host-2026-12-13.md`（行为；逐字文案未复验） |
| A12 | T12 | “不是这个”能停止、记录、重新路由 | `evidence/web-tests.txt`、`evidence/mvn-verify.txt`、`evidence/local-host-2026-12-13.md`（行为；逐字文案未复验） |

## 3. 用例

### T1 · Task 字段与 V10 迁移

- 前置：PG16；一条旧 Task `goal="收集竞品"`、`acceptance="列出 3 个改版点"`；一条 goal/acceptance 都为空的旧 Task。
- 步骤：执行 V10；读 `description`；通过 `TaskService.create/update` 读写新字段；检查 `taskView`、`task_create` schema、`projectLayerText`。
- 期望：旧 Task 描述为 `收集竞品\n\n列出 3 个改版点`；全空为 NULL；API/工具/提示词不再出现 goal/acceptance；`goal`/`acceptance` 列仍在但新代码不写。

### T2 · 新建与编辑校验

- 前置：Control 启动，MAIN actor 有效。
- 步骤：`POST /moss/web/tasks` 只传 title；传 8000/8001 字描述；`PATCH` 只改描述；`PATCH` 带 goal/acceptance；`task_create` 只传 title。
- 期望：title-only 201；8000 通过；8001 返回 `E_TASK_DESCRIPTION`；旧字段返回 `E_TASK_FIELD`；工具与 API 一致。

### T3 · 提示词注入

- 前置：WORKER 的 Task 分别有完整字段、空描述、空提示词；MAIN 同一 Task。
- 步骤：渲染 `projectLayerText` 与完整 system prompt；检查固定事实优先级。
- 期望：标题始终在；描述/提示词非空才出现；没有 `未填写` 占位；MAIN 无项目层；固定事实仍在最高优先级。

### T4 · 五类路由判断

- 前置：MAIN 提示词装配完成；本地 Host 可跑。
- 步骤：分别输入问答、独立小调研、点名接续、唯一强关联接续、多候选/弱关联、无匹配。
- 期望：问答直接答；小调研走子代理；点名/唯一强关联调用 `session_continue`；多候选列 2–3 个问；弱关联不直接发；无匹配建议新建。

### T5 · 自动接续成功

- 前置：两个项目、四条会话；目标会话有 `openQuestions=["官方价格页待补"]`；DSH 可跑。
- 步骤：用户在 MAIN 说“把定价来源补上”；检查 MAIN 回复、目标会话消息、`session_events`、结果包。
- 期望：MAIN 直接发并点明《项目》《会话》与关联理由；目标会话收到 `【来自主会话｜关联：…】`；`SESSION_CONTINUED` 含 requestId/basis/reason；worker 继续执行。

### T6 · 接续边界

- 前置：已结束会话、正在跑的会话、已归档项目、非直接子级目标、Control 不可达、prompt 投递失败。
- 步骤：分别调用 `session_continue`；对正在跑的会话再带 `queued:true` 调用一次。
- 期望：`E_SESSION_ENDED`、`E_SESSION_BUSY`、`E_TASK_ARCHIVED`、`E_ACCESS_DENIED`（非直接子级）、
  `E_TASK_SESSION_MISMATCH`（taskId 与目标不一致）、`E_UNAVAILABLE`（Control 不可达）、
  `E_MESSAGE_FAILED`（投递失败）；不出现静默成功。`queued:true` 时照常发送，并在
  `SESSION_CONTINUED` 里记 `queued:true`。

### T7 · 可见面

- 前置：目标会话正在跑；已有一个结果包。
- 步骤：看工作台项目树、主会话回复、目标会话、待处理。
- 期望：running 状态可见；结果包/待处理可打开；主会话点名目标；目标会话消息带来源前缀；可进入会话并停止。

### T8 · 审计事件

- 前置：一次成功接续；一次重复 eventId 上报。
- 步骤：查 `session_events`；重复上报同一 `eventId`。
- 期望：`SESSION_CONTINUED` 含 source/actor/target/requestId/basis/queued/reason/messagePreview；重复 eventId 不新增行。

### T9 · 归档与恢复

- 前置：空项目；有 2 条会话和 1 个结果包的项目；有运行中会话的项目。
- 步骤：从项目行和详情归档；在已归档过滤里恢复；对运行中项目归档。
- 期望：空项目直接归档；非空弹确认并显示数量；运行中返回 `E_TASK_BUSY`；归档默认隐藏、恢复可见；没有硬删除入口。

### T10 · 回归

- 前置：v25 偏好数据；粗指针设备；既有项目/会话/结果包；子代理。
- 步骤：跑 v25 用例与 v27 全量；本地走查移动端；给子代理发 `message_agent`。
- 期望：偏好与默认层不变；粗指针不显示描述/提示词编辑；既有数据可读；子代理消息仍可用，项目会话走 `session_continue`。

### T11 · worker 归属自检

- 前置：worker 会话主题是“竞品清单”；发一条关于“渠道政策”的接续。
- 步骤：观察 worker 的第一步与工具调用。
- 期望：先回复“不属于本会话：…”，停止，不调用任何工具；该回复留在会话里。

### T12 · 误派纠正

- 前置：刚完成一次自动接续；目标会话在跑。
- 步骤：用户说“不是这个”；MAIN 调 `session_stop`；检查会话状态与事件。
- 期望：目标会话的在途 turn 被中止（以 `aborted(user)` 结束）、Session 与 Runtime 不结束；`SESSION_CONTINUE_REJECTED` 带 `stopped`；MAIN 回复“已停止《…》。要改发到哪一条？”。已排队消息不撤回的限制见 §6，本用例不构造排队场景。

## 4. 单元测试与分层

### 4.1 领域与服务（Java）

- `TaskTest`：title 必填；description/instructions 8000 边界；空描述允许。
- `MossWebControlTest`：只传 title 创建；description 修改/清空；归档项目不能改内容。
- `StoreContractTest`（`MemoryStoreContractTest` / `PostgresStoreContractTest`）：V10 后 description 读写；旧列不写由实现保证，未单测。
- `TaskDescriptionMigrationSqlTest`：V10 的 `concat_ws` 回填、`left(...,8000)` 截断、`NULLIF` 与长度约束仍在 SQL 里。
- `PostgresMigrationTest`：V10 列存在、Flyway 记录为 1；**回填语义与约束实际行为没有 PG 用例**，本机 6 项全部跳过。

### 4.2 事件与摘要（Java）

- `StoreContractTest`：`latestOfType` 返回最新一条；没有时为空；JDBC 与内存一致（JDBC 侧本机跳过）。
- `MossWebControlTest`：`/overview` 的 `routingState` 五种取值；会话上限；`latestResult` 与 `lastAssistantMessage`；跨 Principal 不可见。
- `MossWebControlTest`：`dispatch-context` 的归属、归档、状态、running；`stop` 只中止当前 turn，不结束 Session；归档项目返回 `E_TASK_ARCHIVED`。

### 4.3 插件（Node）

- `moss-session-tools.test.mjs`：三个工具的参数校验；成功路径与 `E_TASK_ARCHIVED` / `E_SESSION_ENDED` / `E_SESSION_BUSY` / `E_ACCESS_DENIED` / `E_TASK_SESSION_MISMATCH` / `E_UNAVAILABLE` / `E_MESSAGE_FAILED`；`reason`/`message` 按 code point 计数；事件上报失败不阻断；`messagePreview` 字段。
- `moss-agent-tools.test.mjs`：`message_agent` 对项目会话返回 `E_USE_SESSION_CONTINUE`；子代理仍可发。
- `moss-task-tools.test.mjs`：`task_create` 只有 title/description/instructions；`archived` 文案为归档/恢复。
- `moss-role-tools.test.mjs`：MAIN 可见三个新工具；WORKER/SUBAGENT/PENDING 不可见。
- `moss-session-prompt.test.mjs`：MAIN 路由规则与逐字回复模板；WORKER 自检句式；项目层无 `未填写`。
- `install-profile.test.mjs`：`moss-session-tools` 被安装。

### 4.4 界面（Node）

- `moss-workbench-client.test.mjs`：本次只随 `updateTask` 字段切换更新，没有覆盖新建弹窗、归档确认、运行中拒绝、搜索或粗指针隐藏；这些流程仍无组件级单测，归档交互由 §4.5 的本地走查覆盖（证据 §8）。

### 4.5 本地真实 Host / UI 走查

- 启动本地 Host（alpha.2），准备两个项目、四条会话。
- 走 T5/T7/T9/T11/T12；T4 只验证了“点名接续”和 worker 自检，T10 未走查。记录主会话原文、目标会话前缀、worker 回复、事件与工作台状态。
- 会话目录需预先创建（内存模式 `InMemoryTaskFiles` 不建目录）；这是本地走查限制，不是产品缺陷。

## 5. 结果

> 2026-12-13 实现后填写；本机无 Docker 的 PG 用例标「未执行」，不冒充通过。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 部分：字段收敛、TaskTest、TaskService、内存 store、V10 文件与 SQL 形状单测通过；PostgresMigrationTest 6 项本地全部跳过，回填语义未在 PG 执行 | `evidence/mvn-verify.txt`（harness 305 项、32 项跳过） |
| T2 | 部分：API 覆盖 title-only、8000/8001、goal/acceptance 拒绝；工具 schema 断言只有 title/description/instructions，工具侧 8000/8001 未单独测 | `evidence/mvn-verify.txt`、`evidence/web-tests.txt` |
| T3 | 通过：标题始终在，描述/提示词非空才出现，无 `未填写`，MAIN 无项目层 | `evidence/web-tests.txt` |
| T4 | 部分：真实 Host 走了「点名接续」与「worker 自检」；直接回答/子代理/多候选/无匹配未逐条走查 | `evidence/local-host-2026-12-13.md` |
| T5 | 通过：MAIN 先 `session_overview` 再 `session_continue`；目标收到前缀消息并继续执行；主会话点名项目、会话与理由。逐字模板已确认进入提示词（§8），真实接续回复未重跑 | `evidence/local-host-2026-12-13.md` |
| T6 | 通过（单测）：`E_SESSION_ENDED` / `E_SESSION_BUSY` / `E_TASK_ARCHIVED` / `E_ACCESS_DENIED` / `E_TASK_SESSION_MISMATCH` / `E_UNAVAILABLE` / `E_MESSAGE_FAILED`，以及 `queued:true` 路径；真实 Host 未逐条 | `evidence/web-tests.txt`、`evidence/mvn-verify.txt` |
| T7 | 通过：运行中 `running=true` / `routingState=RUNNING`，结束后回到 `WAITING_INPUT`；结果包与消息可读 | `evidence/local-host-2026-12-13.md` |
| T8 | 通过（单测）：`SESSION_CONTINUED` 字段齐全（含 `messagePreview`）、同 requestId 幂等；`latestOfType` 内存实现通过，JDBC 未执行 | `evidence/web-tests.txt`、`evidence/mvn-verify.txt` |
| T9 | 部分：Control 归档守卫通过；本地走查覆盖空项目直接归档/恢复、非空项目确认弹窗、运行中拒绝、桌面详情入口（§8）；组件级 UI 单测仍缺 | `evidence/mvn-verify.txt`、`evidence/local-host-2026-12-13.md`（§8） |
| T10 | 部分：v25 回归与全量单测通过，子代理 `message_agent` 有单测；移动端粗指针本次未重跑 | `evidence/web-tests.txt`、`evidence/mvn-verify.txt` |
| T11 | 通过：worker 对无关接续回复「不属于本会话：…」，该 turn 没有工具调用。完整句式已确认进入提示词（§8），真实拒绝回复未重跑 | `evidence/local-host-2026-12-13.md` |
| T12 | 通过：`session_stop` 让运行中的 worker 以 `aborted(user)` 结束，Session 保持 `ACTIVE`，`stopped=true`。本用例不构造排队场景；逐字纠正文案已确认进入提示词（§8），真实纠正回复未重跑 | `evidence/local-host-2026-12-13.md` |

## 6. 已知问题与缺口

- 本机没有 Docker：T1/T8 的 PG 迁移与事件用例本地未执行，由 CI 补；不写成通过。
- V10 回填语义（`concat_ws` 拼接、全空为 NULL、8000 截断、约束拒绝 8001）没有 PG 用例；`TaskDescriptionMigrationSqlTest` 只守 SQL 形状，CI 的 `PostgresMigrationTest` 只断言列存在与 Flyway 记录。迁移前需在预发/带 PG 的环境手工验一次回填结果。
- DSH 目标是 alpha.3；本地证据是 alpha.2，alpha.3 的 `sessionController.prompt` / `cancel` 行为由预发补。
- 真实 OIDC 登录不在本测试计划内；生产抽查由所有者单独做。
- 本地走查发现并修复：Tool Guard 关闭时 `TurnLedger` 未注入导致 overview/dispatch-context 500；`session_stop` 原实现只停 Java registry，停不掉 Web Host 的 DSH 会话。两处已复验，详见证据文件 §4。
- `session_stop` 只中止当前轮次：stock `sessionController.cancel` 固定 `keepInbox: true`（alpha.2 源码实测；alpha.3 由预发确认），已排队的接续消息不会被撤回；工具说明和 MAIN 提示词已写明，属接受的限制。
- 人建项目会话 `subagentLabel` 为空，摘要 `label` 回落到 sessionId；主会话点名会话时可能显示用户看不到的 id，不影响派发，留给后续版本。
- `latestOfType` 只按 sessionId 查，未再带 tenant/principal 过滤；sessionId 来自当前 Principal 的项目列表，跨租户碰撞不现实，属接受的低风险。
- ENDED 会话的停止尝试仍会落一条 `SESSION_CONTINUE_REJECTED`（`stopped:false`），用于如实记录尝试，属接受的事件噪声。
- 项目行/详情归档确认、运行中拒绝、恢复、搜索匹配描述、粗指针隐藏没有组件级 UI 单测；归档与恢复已按证据 §8 本地走查，搜索与粗指针仍只有 v25 的既有实现。
- 历史项目会话 `parentSessionId` 为空时 `session_continue` / `session_stop` 返回 `E_ACCESS_DENIED`；正常路径（`task_spawn` / 人建 / 分支）都会挂到 MAIN，只影响旧数据。
- T4 的五类路由、T9 的确认弹窗、T10 的移动端本次没有逐条走查；由预发/后续版本补。
