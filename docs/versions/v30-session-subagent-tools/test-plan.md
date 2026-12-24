# v30 · 会话与子代理工具命名统一（测试方案）

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 新名齐、旧名清 | T1、T8 |
| A2 `subagent_list` 只列子代理 | T2 |
| A3 `subagent_message` 只发子代理 | T3 |
| A4 session 族行为不变 | T4 |
| A5 角色可见性 | T5 |
| A6 发现与接续路径不变 | T6 |
| A7 白名单同步 | T7 |
| A8 catalog/提示词同步 | T8 |
| A9 源码无旧名残留 | T9 |

## 用例

### T1 · 工具注册名集合

- 前置：`web/test/moss-agent-tools.test.mjs`、`web/test/moss-task-tools.test.mjs` 的 fake tools context。
- 步骤：加载插件 `apply(ctx)`，收集 `ctx.tools.register` 注册的名字；读取 `sessionSpawnTool` 的名字。
- 期望：注册名含 `subagent_spawn`、`subagent_list`、`subagent_message`、`session_spawn`；不含 `agent_spawn`、`list_my_agents`、`message_agent`、`task_spawn`。

### T2 · `subagent_list` 只列子代理

- 前置：ledger 返回一个项目子级 P（`parentSessionId = caller`）；subagent catalog 返回一个直接子代理 S（`parentId = caller`）。
- 步骤：调用 `subagent_list`。
- 期望：`agents` 只含 S；不含 P；返回项不含 `kind` / `taskId` / `live` / `lastActiveAt`；子代理调用该工具返回 `E_SUBAGENT_LEAF`；若某 id 同时出现在 ledger（项目会话）与 catalog（v19 旧 worker），列表也不出现它。

### T3 · `subagent_message` 路由与拒绝

- 前置：同 T2。
- 步骤与期望：
  - 目标 S 的 id → 调用 `ctx.subagents.sendMessage` 一次，返回 `{ messageId }`；
  - 目标 S 的 `name` → 同上；
  - 目标 P 的 id → 返回 `E_USE_SESSION_CONTINUE`，不调用 `sendMessage`；
  - 未知 id → `E_NOT_DIRECT_CHILD`；
  - 子代理调用 → `E_SUBAGENT_LEAF`。

### T4 · session 族行为不变

- 前置：`web/test/moss-session-tools.test.mjs` 既有夹具。
- 步骤：跑 `session_overview` / `session_continue` / `session_stop` 的全部既有用例。
- 期望：全绿；`session_continue` 仍校验 `archived` / `status=ENDED` / `running + queued`，仍经 `sessionController.prompt` 投递并记 `SESSION_CONTINUED`。

### T5 · 角色可见性

- 前置：`web/test/moss-role-tools.test.mjs` 的 known tools 集合含新名。
- 步骤：分别以 MAIN / WORKER / SUBAGENT / PENDING 计算 `restrict` 的 deny 集合。
- 期望：
  - WORKER deny 含 `session_spawn`、`session_overview`、`session_continue`、`session_stop`；不含 `subagent_spawn` / `subagent_list` / `subagent_message`；
  - MAIN 的 deny 不含上述两族（除 `REMOVED`）；
  - SUBAGENT / PENDING deny 含 `subagent_spawn` / `subagent_list` / `subagent_message` 与 `wait_agent`；
  - MAIN / WORKER 的 deny 不含 `wait_agent`（A5 要求 MAIN/WORKER 都可见）。

### T6 · 发现与接续路径不变

- 前置：Control fake。
- 步骤：`task_get` 读项目；`session_overview` 读摘要；`session_continue` 传 `taskId + sessionId`。
- 期望：`task_get` 返回 `sessions[]`；`session_overview` 返回项目与会话摘要；`session_continue` 唤醒目标并返回 `requestId`，事件 `SESSION_CONTINUED` 写入。

### T7 · 白名单同步

- 前置：改完白名单。
- 步骤：读 `core/portal/src/main/resources/application.yml` 的 `tool-guard-allow`；读 `.github/workflows/online-deploy.yml` 与 `staging-deploy.yml` 的工具循环。
- 期望：三处都含新名（`session_spawn`、`subagent_spawn`、`subagent_list`、`subagent_message`），不含旧名（`task_spawn`、`agent_spawn`、`list_my_agents`、`message_agent`）。

### T8 · catalog 基线与提示词

- 前置：改完 `tool-catalog.json`、`ToolCatalogBaselineTest`、`moss-session-prompt.mjs`。
- 步骤：`mvn -B -f core/pom.xml verify`；`node --test web/test/moss-session-prompt.test.mjs`。
- 期望：`ToolCatalogBaselineTest` 绿（`hasSize(55)`，`MOSS_TOOLS`/`MODEL_VISIBLE` 含新名）；MAIN/WORKER 工具面文案含新名、不含旧名。

### T9 · 旧名残留扫描

- 前置：实现完成。
- 步骤：`grep -rnE "\b(task_spawn|agent_spawn|list_my_agents|message_agent)\b"` 当前 `web/src`、`web/test`、`core`、`.github/workflows`。
- 期望：0 命中；`docs/versions/v14`–`v29` 历史文档、v30 文档/ADR 中的「原 xxx」映射说明、`target/`、`node_modules/` 不计。

## 环境与数据

- Node：`node --test web/test/*.test.mjs`（插件单测，使用测试内 fake context，无需真实 DSH）。
- JDK 25 + Maven 3.9+：`mvn -B -f core/pom.xml verify`（含 `ToolCatalogBaselineTest`；PG 用例需要 Docker）。
- 文档链接：`python3 scripts/check_docs.py`（退出 0）。
- 数据：测试全部使用 fake ledger/catalog/Control 响应，无需真实会话；PG 用例由 Testcontainers 自建。
- 清理：测试自建容器与临时目录在测试结束时释放，无需手工清理。

## 结果

- **T1–T6（web 插件单测）：通过**。`node --test web/test/*.test.mjs` → 207 tests / 207 pass / 0 fail。证据：`evidence/web-tests.txt`。
- **T7（白名单同步）：通过**。`application.yml` 的 `tool-guard-allow` 与两个 deploy workflow 均含新名、不含旧名。证据：`evidence/checks.txt`。
- **T9（旧名残留扫描）：通过**。`web/src`、`web/test`、`core`、`.github/workflows` 中旧名 0 命中（word-boundary 扫描）。证据：`evidence/checks.txt`。
- **T8（catalog 基线与构建）：通过**。`mvn -B -f core/pom.xml verify` → BUILD SUCCESS；`ToolCatalogBaselineTest` 4/4 通过。提示词逐字同步用例 `prompt texts stay byte-for-byte in sync with prompts.md` 在 `evidence/web-tests.txt` 中通过。证据：`evidence/mvn-verify.txt`、`evidence/web-tests.txt`。
- **PG 用例（`Postgres*Test`）：通过**。配置 colima 的 Docker 代理并设置 `DOCKER_HOST` + `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE` 后，`PostgresRestartRecoveryTest`、`PostgresPortalEventStoreTest`、`PostgresSettingsTest`、`PostgresStoreContractTest`、`PostgresMigrationTest`、`PostgresConcurrencyTest`、`PostgresToolGuardStoreTest`、`PostgresUidTest` 全部执行；harness 合计 308 tests / 0 skipped / 0 failed。证据：`evidence/mvn-verify.txt`；首次失败的环境原因见 `evidence/pg-first-attempt.txt`。
- **`DshToolGuardContractTest`：未执行**。需要 `MOSS_REAL_DSH=1` + 真实 DSH profile + `npx`，与本单元无关，维持既有跳过。
- **`python3 scripts/check_docs.py`：通过**。证据：`evidence/checks.txt`。

## 已知问题

（本单元范围内的未修缺陷，附状态与复现。）
