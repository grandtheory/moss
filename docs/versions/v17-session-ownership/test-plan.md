# v17 会话归属与工作台收口 · 测试方案

> 状态：已确认（C4，2026-12-11）；本地实现与证据已回填（2026-12-11），预发 T13 待 PR 分支部署。
>
> 输入：[需求](prd.md)、[技术设计](technical-design.md)、[界面](interface.md)、[ADR 0022](../../decisions/0022-session-ownership.md)。
>
> 环境：本地 JDK 25 / Maven 3.9+；本地 DSH + PostgreSQL（v16 本地 `moss_local` 可复用）；Docker 当前不可用，PG 契约用例在 CI / 预发跑，本地以真实 DSH + 本地 PG 走查为主。

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 项目会话 fork 按源会话项目归属 | T3、T4、T7、T12 |
| A2 主会话 fork 被拒绝 | T4、T7、T9 |
| A3 新标签页永远主会话 | T2、T6、T12 |
| A4 首启 root 成为主会话 | T1、T2、T6 |
| A5 项目行 `+` / `task_spawn` 不变 | T5、T12 |
| A6 收件箱消失 | T10、T12 |
| A7 `task_spawn` 只允许 MAIN | T5 |
| A8 `subagent` / `subagent_fork` 不落 Moss | T2、`web/test/moss-runtime-plugin.test.mjs`、`web/test/moss-tool-guard.test.mjs` |
| A9 重启 / resume / 父会话结束 | T4、T12、T13 |
| A10 既有链路回归 | T11 |
| A11 原生右键 / 置顶 / 归档 | T8、T12 |

## 用例

### T1 · SessionService：首启 MAIN 与空白 root pending

- 前置：内存 SessionStore；无 MAIN。
- 步骤：
  1. `adoptRoot(scope, "s_main")`。
  2. 再 `adoptRoot(scope, "s_blank")`。
  3. 同一 scope 下两个新 sessionId 并发 `adoptRoot`（线程池）。
- 期望：步骤 1 返回 MAIN；步骤 2 抛 `SessionPendingException`，ledger 无 `s_blank`；步骤 3 一个 MAIN、一个 pending，不产生 entry。`SessionServiceWorkbenchTest` 覆盖。

### T2 · Control：session/created 采纳

- 前置：`MossWebControlTest` 两套装配（无 MAIN / 已有 MAIN）；一个 Principal；一个 MAIN；一个 Task。
- 步骤：
  1. `POST /moss/web/session/adopted {sessionId:"s_root"}`（无 MAIN 的装配）。
  2. 已有 MAIN 时 `{sessionId:"s_blank"}`。
  3. `{sessionId:"s_child", parentSessionId:"s_main"}`。
  4. `{sessionId:"s_sub", origin:"subagent"}`。
  5. 已有项目会话行再 POST。
- 期望：步骤 1 200 MAIN 且返回 `role/taskId`；步骤 2 409 `E_SESSION_UNASSIGNED`，无行；步骤 3 409 `E_SESSION_UNASSIGNED`（分支 child 在 link 前不落库，parent 不参与归属）；步骤 4 200 `{accepted:false, reason:"subagent"}`，无行；步骤 5 200 幂等：分支 child 仍只有 1 条 `SESSION_ADOPTED(BRANCH)`，项目行 `+` / `task_spawn` Worker 为 0 条（只有 `WORKER_CREATED`）。

### T3 · Control：源会话项目查询

- 前置：MAIN、项目会话 A（task t1）、另一个 Principal 的会话。
- 步骤：
  1. `GET /moss/web/session/{A}/project`。
  2. `GET .../{main}/project`。
  3. 用另一个 Principal 的 token 查 A。
  4. 归档 t1 后再查 A。
- 期望：步骤 1 `taskId=t1`、`archived=false`；步骤 2 `taskId=null`；步骤 3 404；步骤 4 `archived=true`。`SessionServiceWorkbenchTest.sourceProjectRejectsMissingTaskAndForeignScope` 覆盖 scope / Task 缺失。

### T4 · Control：分支 link

- 前置：MAIN、项目会话 A（t1）、子会话 child（尚未入 ledger）。
- 步骤：
  1. `POST /moss/web/session/branch {sourceSessionId:A, childSessionId:child}`。
  2. 重复步骤 1。
  3. source 是 MAIN。
  4. child 已归 t2。
  5. source t1 归档后再 link。
  6. 同一 Store 重读 child（跨重启持久化由 T13 覆盖）。
- 期望：步骤 1 child 为 `WORKER + taskId=t1 + parent=MAIN`，写 `SESSION_ADOPTED(source=BRANCH, sourceSessionId=A)`；步骤 2 幂等、不重复事件（确定性 eventId）；步骤 3 409 `E_SESSION_IS_MAIN`；步骤 4 409 `E_SESSION_LINKED_OTHER`；步骤 5 409 `E_TASK_ARCHIVED`；步骤 6 同一内存 Store 重读归属不变（真正重启的持久化归属由 T13 预发覆盖）。`SessionServiceWorkbenchTest.linkBranchRejectsChildInAnotherProjectAndSurvivesSourceEnd` 覆盖 child 他项目与 source 结束；`MossWebControlTest.branchGateReadsSourceProjectAndLinksChild` 断言 BRANCH payload 且迟到补采纳不再写 ROOT。

### T5 · `task_spawn` 仅 MAIN

- 前置：MAIN、Worker；Task。
- 步骤：
  1. Worker 调 `task_spawn`。
  2. MAIN 调 `task_spawn`，审批允许。
  3. MAIN 审批拒绝。
- 期望：步骤 1 `E_NOT_MAIN_SESSION`，无审批项、无 `SPAWN_PROPOSED`；步骤 2 Worker 创建；步骤 3 不创建。

### T6 · 新标签页回主会话

- 前置：真实 DSH 本地走查；MAIN；一个 `blank=true` 的未入 ledger 会话；一个项目会话；DSH localStorage 上次选中项目会话。
- 步骤：
  1. 首次加载，DSH 恢复 focused=blank。
  2. 首次加载，DSH 恢复 focused=项目会话。
  3. 首次加载，focused=MAIN。
  4. 首次加载后用户再手动打开项目会话。
- 期望：步骤 1 调 `archiveSession(blank)` + `openMain`；步骤 2 调 `openMain`（不归档项目会话）；步骤 3 不动；步骤 4 保持用户选择，不被拉回。UI 行为靠 `T12` 本地走查，自动化不覆盖。

### T7 · fork 门禁与 link

- 前置：workbench fake remote；项目会话 A、MAIN、归档项目会话 B、DSH 已归档会话 C。
- 步骤：
  1. `sessions.fork({sessionId:A})`。
  2. `sessions.fork({sessionId:main})`。
  3. `sessions.fork({sessionId:B})`。
  4. `sessions.fork({sessionId:C})`（`archivedSessionIds` 命中）。
  5. 原 `sessions.fork` 返回 `{sessionId}` 对象。
  6. link 返回 409。
- 期望：步骤 1 先 `GET source/project`，再原 fork，再 `POST session/branch`；步骤 2/3/4 抛错且不调用 fork；步骤 5 归一化后 link；步骤 6 child 归档、错误上抛。

### T8 · 原生右键 / 置顶 / 归档

- 前置：本地真实 DSH；一个项目、至少两条项目会话；分别置顶 / 归档一条。无组件级 fake 用例，全部靠 T12 走查。
- 步骤：
  1. 右键项目会话行。
  2. 键盘 `ContextMenu` / `Shift+F10` 项目会话行。
  3. 右键主会话。
  4. 在原生菜单把 s1 置顶、把 s2 归档。
  5. 视图选项开启「显示已归档会话」。
  6. 点击 s2 行；再对 s2 打开原生菜单并选择取消归档。
- 期望：步骤 1/2 打开与原生一致的共享菜单；步骤 3 不打开；步骤 4 s1 排前、s2 默认不显示；步骤 5 s2 显示为已归档并排在末尾；步骤 6 点击只提示、不打开，原生 unarchive 后 s2 回到普通列表。全部靠 T12 本地走查。

### T9 · 主会话按钮隐藏 / 快捷键

- 前置：真实 DSH 本地走查；MAIN 聚焦；项目会话聚焦；DSH 语言 zh / en 各一次。
- 步骤：
  1. MAIN 聚焦，检查 `html[data-moss-no-branch]` 与全 locale 分支按钮选择器。
  2. 项目会话聚焦。
  3. MAIN 聚焦按 `session.fork` 绑定。
- 期望：步骤 1 属性存在，中文与英文 `aria-label` 的按钮都被 CSS 隐藏；步骤 2 属性不存在；步骤 3 捕获 preventDefault/stopPropagation，不调用 fork。CSS 多语言选择器由 `web/test` 静态断言，运行时靠 T12。

### T10 · 收件箱移除

- 前置：workbench 渲染 fake。
- 步骤：
  1. getWorkbench 返回 `{mainSessionId, tasks, attention}`（无 inbox）。
  2. 搜索会话标题 / 内容。
  3. 单列表视图。
  4. `GET /moss/web/session/entry`。
- 期望：侧栏无「收件箱」、无 `errors.entry`；搜索副标题只有项目名；单列表无收件箱占位；步骤 4 返回 404（旧路由已删除）。

### T11 · 构建、文档、回归

- 前置：工作区干净。
- 步骤：
  1. `mvn -B -f core/pom.xml verify`。
  2. `node --test web/test/*.test.mjs`。
  3. `python3 scripts/check_docs.py`。
  4. `skmr skill invoke lijinzhao/code-audit`。
- 期望：Maven 全绿；文档链接通过；audit 无 blocker / high。Docker 不可用时 PG 契约用例在 CI / 预发跑，并在 PR「证据」注明。

### T12 · 本地真实 DSH 走查

- 前置：本地 PostgreSQL + DSH 18080/18082；v17 构建；一个项目、一个主会话。
- 步骤：
  1. 在项目会话里工作后打开根地址 / 新标签页 → 主会话，无空白会话、不恢复上次项目会话。
  2. 项目会话 A 点聊天尾部「分支」→ 项目下多一条平铺会话；历史前缀存在；刷新后仍在。
  3. 主会话尾部无分支图标；快捷键无动作。
  4. 项目会话右键 → 原生菜单；分叉 / 置顶 / 归档 / 显示已归档 / 取消归档。
  5. 侧栏、单列表、搜索无「收件箱」。
  6. 项目行 `+`、`task_spawn` 仍能创建项目会话。
- 期望：以上全部通过；截图存 `docs/versions/v17-session-ownership/evidence/`（本地目录，不强制入库）或 PR 附件。

### T13 · 预发

- 前置：staging 部署 v17 PR 分支。
- 步骤：
  1. 新标签页回主会话。
  2. 项目会话分支 + 刷新 / resume。
  3. 主会话 fork 入口不可用。
  4. 原生右键 / 置顶 / 归档。
- 期望：与本地一致；记录 URL、时间、账号。

## 证据

| 用例 | 证据 |
|---|---|
| T1–T4 | `MossWebControlTest` / `SessionServiceWorkbenchTest` / `StoreContractTest` 绿；branch 用例断言 BRANCH payload 与迟到补采纳不写 ROOT |
| T5 | `web/test/moss-task-tools.test.mjs`（既有用例，v17 未改） |
| T6–T10 | UI 契约以本地真实 DSH 走查为主（见 [local-2026-12-11](evidence/local-2026-12-11.md)）；`web/test/*` 覆盖 fork 门禁 / link / 创建 / 无 MAIN / side 放行 / 8 语言 CSS 选择器，不覆盖 React 渲染副作用；T8 无组件级用例 |
| T11 | Maven / docs / audit 输出；audit 结论见同一证据页 |
| T12 | 本地真实 DSH 走查与 Control 日志；见同一证据页 |
| T13 | 预发 URL 与截图（待 PR 分支部署） |

## 不跑的检查

- 全量回归：默认只验改动面；所有者要求时补。
- 跨仓集成：本仓目前只有 core。
- Docker PG 用例：本机 Docker 不可用；由 CI / 预发补，PR 证据注明未本地执行。
