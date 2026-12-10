# v16 待处理 Inbox 与项目元数据 · 测试方案

> 状态：本地大部分执行完成（2026-12-10）；T11 用临时 PostgreSQL 手工跑通、T12 已本地 UI 走查但未自动化、T13 部分通过；预发 T1/T12 待补。
>
> 输入：[需求](prd.md)、[技术设计](technical-design.md)、[界面](interface.md)、[ADR 0021](../../decisions/0021-attention-inbox.md)。

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 任意工具用标准信封投递 | T1 |
| A2 dedupe 只在 OPEN 内唯一 | T2 |
| A3 transition 合法性与审计 | T3 |
| A4 expiresAt 到期 | T4 |
| A5 默认策略 | T5 |
| A6 事件 producer 开关 | T6 |
| A7 审批 producer 与关闭 | T7 |
| A8 默认不产生轮次回执 | T8 |
| A9 项目归档取消事项 | T9 |
| A10 Task 去工作流状态 | T10 |
| A11 旧 REVIEW / BLOCKED 迁移 | T11 |
| A12 前端通用渲染 | T12 |
| A13 构建、文档、审计 | T13 |
| A14 用户插件服务接入 | T14 |
| A15 工具 / 沙箱审批桥接 | T15 |

## 用例

### T1 · 标准信封投递与列表

- 前置：`MossWebControl` 测试装配；一个 Principal、一个 Task、一个 Session；默认策略允许 `moss.test/REVIEW`（测试里显式开启）。
- 步骤：
  1. `POST /moss/web/attention`，信封 `{producer:"moss.test", kind:"REVIEW", title:"…", refs:{taskId,sessionId}, actions:[{id:"open",label:"去查看",target:"session"}], dismissible:true}`。
  2. `GET /moss/web/attention?state=OPEN`。
  3. 用另一个 Principal 的 token 重复步骤 1 的 refs。
- 期望：步骤 1 返回 201，`state=OPEN`，`producer/kind/refs/actions/dismissible` 回显；步骤 2 列表含该事项；步骤 3 返回 403 `E_ACCESS_DENIED`。非法 `producer` / `kind` / `actions` 返回 400。

### T2 · dedupe

- 前置：同 T1。
- 步骤：
  1. 同一 `producer + kind + dedupeKey` 连续投递两次。
  2. `POST /{id}/transition {to:"RESOLVED"}`。
  3. 用同一 key 再投递一次。
- 期望：步骤 1 第二次返回 200，`attentionId` 相同；步骤 2 后列表不含；步骤 3 返回 201，新 `attentionId`。

### T3 · 状态迁移与审计

- 前置：一条 OPEN 事项。
- 步骤：
  1. `transition {to:"RESOLVED", by:"user", reason:"answered"}`。
  2. 再 `transition {to:"CANCELLED"}`。
  3. 对另一条 OPEN 事项 `transition {to:"OPEN"}`。
  4. 查询 `session_events` / 内存事件流。
- 期望：步骤 1 返回 200，`state=RESOLVED`，`resolvedAt/resolvedBy` 正确；步骤 2 返回 409 `E_ATTENTION_TRANSITION`；步骤 3 返回 400 `E_ATTENTION_STATE`；步骤 4 有 `ATTENTION_RESOLVED`，payload 含 `by/reason`。

### T4 · 到期

- 前置：可控时钟；一条 `expiresAt=now+1m` 的 OPEN 事项。
- 步骤：
  1. 时钟推进到 `expiresAt` 之后，调用 `AttentionService.expire(principal, now)`。
  2. 再调用一次。
  3. `GET /attention?state=OPEN`。
- 期望：步骤 1 事项变 `EXPIRED`，写 `ATTENTION_EXPIRED`；步骤 2 无变化、无重复事件；步骤 3 列表不含该事项。

### T5 · 默认策略

- 前置：全新 Principal，没有策略覆盖。
- 步骤：
  1. 用 `moss.approval/APPROVAL`、`moss.tools/ASK_QUESTION`、`moss.tools/TOOL_APPROVAL` 投递。
  2. 用 `moss.core.events/TURN_ERROR` 和已移除的 `TURN_COMPLETED` 投递。
  3. `GET /moss/web/attention/policies`。
- 期望：步骤 1 成功；步骤 2 均返回 403 `E_ATTENTION_POLICY`；步骤 3 返回四条核心默认策略：APPROVAL / ASK_QUESTION / TOOL_APPROVAL enabled=true，TURN_ERROR false，且没有 TURN_COMPLETED。

### T6 · 事件 producer 开关

- 前置：一个 Worker Session；`TURN_ERROR` 默认关闭。
- 步骤：
  1. 上报一轮 completed，有最终文本。
  2. 上报一轮异常（如 max-tokens）。
  3. `PUT /policies` 开启 `moss.core.events/TURN_ERROR`，再上报异常。
  4. 再上报一轮 completed。
  5. 关闭 `TURN_ERROR`，再上报异常。
- 期望：步骤 1、2 无事项且 ResultPack 存在；步骤 3 出现一条 `TURN_ERROR`，`refs` 指向 task/session；步骤 4 仍不出现 `TURN_COMPLETED` / 「会话完成」；步骤 5 不再新增。

### T7 · 审批 producer

- 前置：MainSession、Task；`task_spawn` 路径可执行。
- 步骤：
  1. 触发 `task_spawn` 的审批创建。
  2. 模拟原生审批允许 / 拒绝。
  3. `GET /attention`。
- 期望：步骤 1 出现 `moss.approval/APPROVAL`，`dismissible=false`，动作 `去审批`；步骤 2 允许后 `RESOLVED`，拒绝后 `CANCELLED`；步骤 3 列表不含已关闭项。

### T8 · 默认不产生轮次回执

- 前置：人创建 Worker，策略保持默认。
- 步骤：
  1. 上报 3 轮 `TURN_ENDED` completed + 最终文本。
  2. 上报一轮 interrupted。
  3. 读取 ResultPack 和 Task。
- 期望：待处理始终为 0 条 REVIEW / BLOCKED / TURN_*；ResultPack 为最新一轮摘要；Task 没有 WAITING，仍可创建新会话。

### T9 · 项目归档

- 前置：Task 下有一条 OPEN 事项（APPROVAL 与 ASK_QUESTION 各一条）。
- 步骤：
  1. `PATCH /moss/web/tasks/{id} {archived:true}`。
  2. `GET /attention`；`POST /moss/web/task/session`。
  3. `PATCH {archived:false}`。
- 期望：步骤 1 返回 200，`archived=true`；步骤 2 两条事项均 `CANCELLED`，新建会话返回 409 `E_TASK_ARCHIVED`；步骤 3 取消归档后可新建，历史会话与结果仍可读。

### T10 · Task 去工作流状态

- 前置：一个普通 Task。
- 步骤：
  1. `GET /moss/web/tasks`。
  2. `PATCH /moss/web/tasks/{id} {status:"DONE"}`。
  3. `PATCH {archived:true}`、`{archived:false}`。
- 期望：步骤 1 的 `taskView` 没有 `status`，有 `archived`；步骤 2 返回 400 `E_TASK_FIELD`；步骤 3 归档/取消归档幂等，内容在归档态只读。

### T11 · 迁移

- 前置：V7 数据库副本，含 OPEN 的 REVIEW / BLOCKED、APPROVAL / CLARIFICATION、不同 `tasks.status`。
- 步骤：
  1. 跑 V8。
  2. 查 `attention_items`、`session_events`、`tasks`。
- 期望：OPEN REVIEW/BLOCKED 变 CANCELLED，`resolved_by=system:v16`，写 `ATTENTION_CANCELLED`（`event_id` 前缀 `evt-v16-`，payload `producer` 为旧行 producer，无 session 时按 `task-<id>` / `principal-<id>` 分流）；APPROVAL/CLARIFICATION 保留且 producer 为 `moss.task-tools`，其余旧行 producer 为 `moss.core`；旧 `evidence` 重命名为 `payload` 且内容保留；`tasks.status` 列不存在，ARCHIVED 行 `archived_at` 非空；`attention_items` 有 `producer/payload/dismissible/expires_at`；旧唯一约束换成 OPEN 部分索引 `attention_open_dedupe_idx`。

### T12 · 前端通用渲染

- 前置：`web/test` 的 fake `h` / hooks 渲染。
- 步骤：
  1. 渲染带 `actions` / `dismissible` / `body` / 未知 `kind` 的待处理列表。
  2. 渲染 `dismissible=false`。
  3. 模拟 transition 失败。
  4. 渲染项目行与项目详情（`archived`）。
- 期望：主操作取 `actions[0]`，无 actions 时按 session/task 兜底；`dismissible=false` 无「标记已处理」；失败显示行内提示且保留事项；项目树所有未归档项目有 `+`；项目详情无状态、无完成按钮。

### T13 · 构建与审计

- 前置：工作区干净。
- 步骤：`mvn -B -f core/pom.xml verify`；`python3 scripts/check_docs.py`；`skmr skill invoke lijinzhao/code-audit`。
- 期望：Maven 全绿；文档链接通过；code-audit 无 blocker / high。

### T14 · 用户插件服务接入

- 前置：加载 `moss-attention` 服务插件与一个 fixture 消费者插件（`inject: ['tools','mossAttention']`）。
- 步骤：
  1. 消费者 `ctx.get('mossAttention')` 并 `register({producer:'moss.test', kinds:[{kind:'REVIEW', defaultEnabled:true}]})`。
  2. 消费者用 `forProducer(...).withAttention(...)` 执行一个假工具。
  3. 用未注册的 producer 投递。
- 期望：服务可用，注册写策略；事项出现并在工具成功后 RESOLVED；未注册 producer 返回 403；消费者没有 import 相对路径，也没有全局映射。

### T15 · 工具 / 沙箱审批桥接

- 前置：加载 `moss-attention` 与 `moss-attention-approvals`；一个 fake `approval/request` waterfall。
- 步骤：
  1. `task_spawn` 以外的审批请求进入瀑布，返回 `allowed-once`。
  2. 同一条路径返回 `rejected` / `cancelled` / `unavailable`。
  3. 发一条 `toolName=task_spawn` 的审批请求。
  4. 让 `attention.emit` 失败，再走原生审批。
- 期望：步骤 1 投递 `moss.tools/TOOL_APPROVAL`，`dismissible=false`，动作「去审批」，原生允许后 RESOLVED；步骤 2 均 CANCELLED；步骤 3 不投递，只调用 `next()`；步骤 4 原生审批不受影响，不产生事项。

## 环境与数据

- JDK 25 + Maven 3.9.16；`mvn -B -f core/pom.xml verify`。
- Node 与 `node --test web/test/*.test.mjs`；插件加载测试用 fake `ctx`（`provide/get/inject/tools.register/on`）或真实 DSH profile（预发）。
- PG 用例：Docker 29+ / Testcontainers；本机 Docker 不可用时记「未执行」，在 CI 或预发补跑。
- 迁移数据：从 V7 schema 造一个 Principal、两个 Task（ACTIVE / ARCHIVED）、两条 OPEN REVIEW/BLOCKED、一条 APPROVAL、一条 CLARIFICATION。
- 预发：staging 实例 + fake OIDC；用测试 Principal 走 T1–T9 的手动用例；清理测试数据。
- 所有测试数据只在本机临时目录或测试 schema；不碰生产。

## 结果

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 标准信封 | 部分通过 | `MossWebControlTest.workbenchEndpointsCreateTaskAttentionAndWorker`：POST 201、refs/producer/dismissible 回显、GET 列表；非法字段由 `AttentionEnvelope`/`envelope` 校验覆盖，跨 Principal refs 的 403 未单测 |
| T2 dedupe | 通过 | 同上第二次 POST 200 且 attentionId 相同；`AttentionServiceTest.dedupesOpenItemsAndWritesTransitionEvents`；`StoreContractTest.attentionDedupeScopedToOpen` |
| T3 transition | 通过 | 控制测试 `to:"OPEN"` 400、二次迁移 409；`AttentionServiceTest` 断言 `AttentionTransitionException`，并检查审计 payload 的 `by/reason` |
| T4 到期 | 通过 | `AttentionServiceTest.expiresByExplicitTtl`：到期、二次 expire 幂等；`usesPolicyTtlWhenEnvelopeHasNoExpiry`：信封无 `expiresAt` 时回填策略 TTL |
| T5 默认策略 | 通过 | 控制测试 `moss.approval` / `moss.tools/ASK_QUESTION` / `moss.tools/TOOL_APPROVAL` 默认成功、`acme.review` 403、`GET /policies` 断言四条默认规则及各自 kind、没有 `TURN_COMPLETED`；`AttentionServiceTest` 覆盖注册但 `enabled:false` 仍 403、注册不覆盖显式策略、策略 TTL 回填 |
| T6 事件 producer | 通过 | 控制测试正常完成始终不产生待处理；`TURN_ERROR` 默认静默，开启后异常出现，关闭后同一会话下一轮不再出现 |
| T7 审批 producer | 通过 | `web/test/moss-task-tools.test.mjs`：APPROVAL 投递、`transition RESOLVED/CANCELLED` |
| T8 默认无轮次回执 | 通过 | 控制测试 completed 始终不进 inbox，interrupted 默认不进；ResultPack 仍写入 |
| T9 项目归档 | 通过 | 控制测试 APPROVAL + ASK_QUESTION 两条 OPEN 均 `CANCELLED`，归档后历史结果与会话仍可读，reserve 返回 409 `E_TASK_ARCHIVED`；取消归档后可继续 |
| T10 Task 去状态 | 通过 | 控制测试 `taskView` 无 `status`、PATCH `status` 返回 400、`archived` 往返 |
| T11 迁移 | 通过 | 本机 Docker 不可用；用临时 PostgreSQL 16 新库顺序执行 V1–V8，并用 V7 造数验证：`tasks.status` 列不存在，旧 ARCHIVED 回填 `archived_at`；`evidence` 重命名为 `payload` 且内容保留；OPEN REVIEW / BLOCKED 变 CANCELLED（`system:v16`），APPROVAL / CLARIFICATION 保留且 producer 为 `moss.task-tools`，普通旧行 producer 为 `moss.core`；空白 title 回填 `迁移事项`，超长 title/body/dedupeKey 截断到 200/4000/200；审计事件 `evt-v16-*` 按 `s_task` / `principal-p_t11` 分流；旧唯一约束消失、`attention_open_dedupe_idx` 存在。`PostgresMigrationTest` 的索引/表断言已同步，CI 仍需跑一次 |
| T12 前端通用渲染 | 通过（本地 UI） | 本机 18080 + 系统 Chrome：待处理 3 条时 ASK_QUESTION 有「去回答」「标记已处理」，APPROVAL / TOOL_APPROVAL 只有「去审批」、无「标记已处理」；项目详情无状态 / 完成按钮；归档后项目从普通树隐藏、详情显示「已归档」；通过项目行「更多」菜单「取消归档」后恢复，归档按钮回来 |
| T13 构建与审计 | 部分通过 | `mvn -B -f core/pom.xml verify` 全绿；`check_docs.py` 通过；`lijinzhao/code-audit` 跑了一轮，增量审计修复了审批桥接 prepend / dedupe、`ask_user_question` allowlist、Task 审批主会话校验与归档分页等问题；预发仍需补跑 |
| T14 用户插件服务接入 | 通过 | `web/test/moss-attention.test.mjs`、`moss-attention-hooks.test.mjs`；`web/test/moss-task-tools.test.mjs` 用真实服务插件 |
| T15 审批桥接 | 通过（本地真实 DSH） | `web/test/moss-attention-approvals.test.mjs`：允许 / 拒绝 / 取消 / 不可用、`task_spawn` 跳转、emit 失败不阻塞原生审批、`prepend` 注册、按 session 去重、abort 收口；2026-12-10 用本地新构建跑真实模型 `write` 越界审批：待处理从 2 变 3，`TOOL_APPROVAL` 为 OPEN，原生「允许一次」后 item RESOLVED、待处理回到 2，文件写入成功 |

Web 测试合计 52 个全部通过（`node --test test/*.test.mjs`）。核心默认策略是四条：APPROVAL / ASK_QUESTION / TOOL_APPROVAL 默认开启，TURN_ERROR 默认关闭；正常完成不提供 `TURN_COMPLETED` producer。

## 已知问题

- 本机 Docker 不可用，Testcontainers 的 PG/迁移用例未执行；T11 已用本机临时 PostgreSQL 16 手工跑通，`PostgresMigrationTest` 目前只断言表 / 索引，数据级断言仍需 CI 或预发补跑。
- T12 已用本机 18080 + 系统 Chrome 走查通过（待处理动作、项目详情、归档 / 取消归档），但仍没有自动化 DOM 测试；预发需再走一遍。
- Host 崩溃 / 插件卸载时，未收口的 `TOOL_APPROVAL`（`dismissible=false`、无 TTL）可能留在 OPEN；本期没有启动对账，需在 V17 补 reconciliation 或手工清理。
- `ask_user_question` 的 `exec.arguments` 形状以 DSH 实际版本为准；hook 对 `question` / `questions[0].question` 做了兜底。
- 真实 DSH 插件加载不在单元测试里；`moss-attention` / `moss-attention-approvals` 的加载顺序和真实审批链路已在本机验证，预发仍需补一次。
- `TOOL_APPROVAL` 桥接用 `ctx.on(..., {prepend:true})` 固定在原生 answerer 之前；本机已验证，其他 DSH 版本 / profile 仍需回归。
- 未归类会话（新浏览器上下文 / 分叉）不在 v16 收口，已记录到 [v17 需求](../v17-session-ownership/prd.md)。
