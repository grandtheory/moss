# v15 人创建项目会话 · 测试方案

> 状态：测试方案确认中。
>
> 前置：[PRD](prd.md)、[界面](interface.md)、[技术设计](technical-design.md)、[ADR 0020](../../decisions/0020-human-created-project-worker.md)。
>
> 用例按验收编号映射；每条写明层次、前置、步骤与证据位置。命令与仓库的模块结构以 `.dev-sop/profile.md` 为准。

## 1. 层次

| 层 | 命令 | 覆盖 |
|---|---|---|
| 应用契约 / 存储契约 | `mvn -B -f core/pom.xml -pl harness -am test` | `SessionService.adoptWorker`、`SessionStore.adoptRoot` 不覆盖已链接 Worker、事件枚举 |
| Control / Harness | 同上（`MossWebControlTest`） | `/task/session`、`/task/session/discard`、`taskView.cwd`、ResultPack 派生 |
| Web 插件 | `node --test web/test/*.test.mjs` | Remote 方法与参数、client 创建动作、连点、失败清理、无 MAIN |
| 全量 | `mvn -B -f core/pom.xml verify` + `python3 scripts/check_docs.py` | 收口 |
| 预发 | 预发实例（`https://moss-preview.staging.grandtheory.cn`）手动用例 | 真实 DSH 会话创建、目录、ResultPack |

`core/application` 没有独立测试模块；`adoptWorker` 的契约测试在 `core/harness`。`core/adapters/dsh` 本次未改。

## 2. 用例

### T1 · 人在项目内创建 Worker（A1）

- 前置：已登录，存在 INBOX/ACTIVE 项目 P，已有 MAIN。
- 步骤：hover P → 点 `+`。
- 期望：DSH 创建空白会话；ledger `role=WORKER`、`task_id=P`、`parent_session_id=MAIN`、`subagent_label=null`；cwd 为 `<workspace>/tasks/P`；项目树出现「新会话」并打开；`WORKER_CREATED` payload 含 `actor=HUMAN`、taskId、sessionId、cwd。
- 证据：`MossWebControlTest.humanCreatesProjectWorkerWithoutApprovalAndFeedsResultPack`、client 单测、真实界面截图。

### T2 · 归档 / 已完成 / 等待中 / 不存在 / 跨 Principal 拒绝（A2）

- 步骤：分别对归档、DONE、WAITING、伪造 taskId、另一个 Principal 的 task 调 `/task/session`。
- 期望：409 / 409 / 409 / 404 / 404；不产生 ledger 归属与项目树行；若 DSH 会话已建则由客户端归档或结束。
- 证据：`MossWebControlTest.humanWorkerCreationRequiresMainAndActiveTask` 覆盖无 MAIN、伪造 taskId、DONE、ARCHIVED；`humanCreatesProjectWorkerWithoutApprovalAndFeedsResultPack` 覆盖 WAITING 与 `sessions:[]` 断言；`linkCannotTouchAnotherPrincipalsSession` 用第二 Principal 的 MAIN 验证 404 且该会话保持 MAIN/ACTIVE。

### T3 · 无 MAIN（A2）

- 前置：Principal 没有 MAIN。
- 期望：409 `E_NO_MAIN_SESSION`；客户端在无 `mainSessionId` 时不发起创建。
- 证据：`MossWebControlTest.humanWorkerCreationRequiresMainAndActiveTask`、client 单测 `does not create a session without a main session`。

### T4 · 不产生 APPROVAL（A3）

- 步骤：人创建后查询 attention 与事件。
- 期望：没有 APPROVAL；`WORKER_CREATED` actor=HUMAN；INBOX 项目另有 `TASK_UPDATED`；真实 DSH 流程还会有正常的 `SESSION_ADOPTED`。
- 证据：Control 测试断言、预发事件查询。

### T5 · `task_spawn` 回归（A4）

- 步骤：主会话 `task_spawn` 创建 Worker。
- 期望：仍弹 DSH 审批；approve 后创建；`SPAWN_*` 事件与 payload 不变（无 actor 字段）；`subagent_label` 非空；ResultPack 正常。
- 证据：v14 既有用例。

### T6 · 人创建 Worker 的结果派生（A5）

- 步骤：人创建后正常完成带最终文本；另一条中断结束；另建一条 entry Worker 完成。
- 期望：完成 → ResultPack + REVIEW；中断 → BLOCKED；entry Worker 不派生。
- 证据：`MossWebControlTest.humanCreatesProjectWorkerWithoutApprovalAndFeedsResultPack`（completed / interrupted / entry 三段）。

### T7 · 角色边界回归（A6）

- 步骤：人创建的 Worker 调 `task_spawn` / `task_create`。
- 期望：`E_NOT_MAIN_SESSION`，不创建。
- 证据：`moss-task-tools.test.mjs` + Control 测试。

### T8 · 连点、无 MAIN、失败与对账（A7）

- 步骤：连续调用两次创建；模拟 link 失败；模拟 link 已提交但响应丢失；模拟 `E_SESSION_BECAME_MAIN`。
- 期望：只创建一个会话；真正失败时 discard 后归档并显示错误；`E_SESSION_LINKED` 先用 `getTask` 确认本 Task 包含该会话才按成功处理；`E_SESSION_IS_MAIN` 与 discard 网络错误不归档；MAIN 不被归档；`creatingTaskId` 一定复位。discard 早于 `session/created` 时由墓碑在迟到采纳时结束会话，迟到 link 被 `E_SESSION_DISCARDED` 拒绝。
- 证据：client 单测 `repeated clicks create only one session`、`archives and discards...`、`treats a linked session as success...`、`does not create a session without a main session`、`does not archive a session that became the main session`、`does not archive when discard itself fails`；Control 的 `s_late_entry` 墓碑段与 `s_no_main` 重试段。

### T9 · 目录（A9）

- 步骤：预发创建后看主机目录。
- 期望：`workspace/tasks/<task>/` 存在；Agent 工作文件落在该 cwd；DSH 会话 JSONL 仍在 `<principal>/sessions`；旧 `<principal>/tasks` 不新增。
- 证据：SSH 目录树。

### T10 · 标题与状态点（A8）

- 步骤：创建后不输入 → 项目树「新会话」；输入第一句后 DSH 自动标题；运行/完成状态点。
- 期望：标题同步、状态点规则与 v14 一致；主会话入口与 Worker 排序不回归。
- 证据：真实界面操作（本地 DSH + 预发手动）+ v14 状态点回归。

### T11 · 文档与全量（A10）

- 步骤：`mvn -B -f core/pom.xml verify`；`python3 scripts/check_docs.py`；`git status`。
- 期望：全绿；无 `target/` 等生成物入库；无新增密钥或跨 Principal 路径。
- 证据：CI 日志与命令输出。

## 3. 不测

- 审批卡视觉（v14 已测，本次不改）。
- DSH 原生会话 UI（不重画）。
- 文件隔离跨 UID（v4 范围，本次不改）。
- PostgreSQL 契约测试需要 Docker；本机没有 Docker 时按 skip 处理，由 CI 覆盖。

## 4. 证据位置

- Maven 报告：`core/**/target/surefire-reports/`
- Web 测试输出：`node --test web/test/*.test.mjs`
- 真实界面：本地 DSH 实例点 `+` 后左栏出现「新会话」、主区打开空白输入框（截图随 PR 附件）。
- 预发：实例 SHA、`session_events` 查询结果、主机目录 `find` 输出。
