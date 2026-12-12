# v19 主会话工具面与项目子会话边界 · 测试方案

> 状态：测试方案已定稿（2026-12-11）；本地自动用例与 A8 本地真实 Host 走查已执行，结果见 [本地证据](evidence/local-2026-12-11.md)。预发 T14 未执行。
>
> 关联：[v19 需求](prd.md)（A1–A9）、[v19 技术设计](technical-design.md)。

## 1. 验收映射

| 验收 | 用例 | 类型 |
|---|---|---|
| A1 术语统一 | T13 | 自动（grep + 文档检查） |
| A2 主会话可见性 | T1、T8 | 自动（Node + Java） |
| A3 项目子会话可见性 | T2、T3、T5 | 自动（Node） |
| A4 主会话只读工具 Control 403 | T8 | 自动（Java） |
| A5 result_submit 绑定调用者 | T9 | 自动（Node + Java） |
| A6 移除工具不可见 | T10 | 自动（Node + Java + grep） |
| A7 schedule 回归 | T11 | 自动（Node + 现有测试） |
| A8 主会话产出路径 | T12、T14 | 自动（Node）+ 本地/预发走查 |
| A9 v14–v18 回归 | T15 | 自动 + 文档检查 |

## 2. 环境与数据

| 项 | 值 |
|---|---|
| JDK / Maven | JDK 25 / Maven 3.9+ |
| Node | 24.x（`node --test`） |
| DSH | 本地 `0.2.3-alpha.2`（npx 缓存，`LocalWeb` 真实 Host 走查）；预发 `0.2.3-alpha.3` 复核 `ctx.tools.restrict` 与 `systemPrompt.context` |
| 本地 PG | Docker 本机不可用；`MossWebControlTest` 用内存存储，PG/Testcontainers 用例由 CI/预发补 |
| 本地 Web | 现有 `web/test` 假 `ctx`；插件用例自建假 agent / 假 tools |
| 预发 | `moss-preview.staging.grandtheory.cn`，真实 OIDC 与 Host |
| 数据 | 测试项目、主会话、`task_spawn` 子会话、人创建项目子会话各一条；不写生产 |

## 3. 用例

### T1 · 主会话工具可见性（cwd 分类）

**前置**：Node；`MOSS_WORKSPACE_PATH=/ws`；假 `ctx.tools.schemas()` 返回 v19 全量工具名；假 agent cwd=`/elsewhere`（不在 tasks 下）；假 `agent.ctx.tools.restrict` 记录 deny；假 `agent.ctx.systemPrompt.context` 记录注册；role 端点不可用（不应被调用）。

**步骤**：
1. `agent/created`。
2. 读取实际 `restrict` 与 `systemPrompt.context` 调用。
3. 触发一次 `agent/pre-step`。

**期望**：
- `agent/created` 当次 deny 恰好是 10 项：`result_submit` + `team_task_*` ×4 + `workflow` + `plugin_manager` + `subagent` + `subagent_fork` + 可选 `result_get`（不经过 PENDING）。
- `task_create/update/spawn`、`task_list/get`、`attention_list`、`create/goal/get/update`、`present`、`list_agents`、`send_message`、`wait_agent` 都不在 deny。
- 注册 `moss:main-workspace-paths`，文本含 `tasks/<taskId>/files/` 与 `tasks/<taskId>/sessions/<name>/`。
- pre-step 不再发 role 请求、不再重复注册 context。

### T2 · `task_spawn` 项目子会话工具可见性（origin 分类）

**前置**：同 T1；假 agent 的 `session.header.origin='subagent'`；不 mock role 端点（不应被调用）。

**步骤**：触发 `agent/created` 与 `agent/pre-step`。

**期望**：
- created 当次 deny 恰好是 13 个 MAIN_ONLY + 9 个 REMOVED（含可选 `result_get`；`subagent`/`subagent_fork` 也在 REMOVED），不经过 PENDING。
- `result_submit`、`schedule_*`、`bash/read/write/edit/glob/grep/web_*`、`ask_user_question`、`todo_write`、`job_*`、Office、`skill` 不在 deny。
- `subagent`、`subagent_fork` 在 deny（preset 会重新挂载它们，单靠 profile 顶层 `disabled` 隐藏不了）。
- 没有主会话路径 context。
- role 端点调用次数为 0。

### T3 · 人创建/分支项目子会话（cwd / isSeeded 分类）

**前置**：同 T1；`origin` 非 subagent；cwd=`/ws/tasks/t_1`；role 端点不可用（不应被调用）。

**步骤**：触发 `agent/created`。

**期望**：
- created 当次 deny 是 WORKER 列表（13 MAIN_ONLY + 9 REMOVED，共 22 项；含可选 `result_get`、`subagent`、`subagent_fork`），不经过 PENDING。
- 没有主会话路径 context。
- role 端点调用次数为 0。

**T3c · `task_spawn` 子会话的分支**：`origin` 非 subagent、cwd=`/ws`（task_spawn 子会话 header cwd 是父 cwd）、`header.isSeeded=true` → WORKER；看不到主会话工具，能看到 `result_submit`。

### T3b · 未分类 root 会话用 Control 兜底

**前置**：`MOSS_WORKSPACE_PATH=/ws`；假 agent 没有 cwd；role 端点第一次 404，第二次 `WORKER`。

**步骤**：
1. `agent/created`：PENDING deny。
2. 第一次 pre-step：role 404，保持 PENDING。
3. 第二次 pre-step：role `WORKER`。

**期望**：
- 第一次 pre-step 后 deny 仍是 PENDING 并集。
- 第二次 pre-step 先 dispose 旧 restrict，再应用 WORKER deny；不出现交集叠成「主会话 + 项目子会话都不可用」。
- 第二次的角色只影响下一步（本步工具集已解析）。

### T4 · PENDING → MAIN

**前置**：同 T3b；role 第一次 500/超时，第二次 `MAIN`。

**步骤**：两次 pre-step。

**期望**：
- 第一次保持 PENDING，turn 决策不受影响（`next()` 仍返回 `enter`）。
- 第二次应用 MAIN deny 并注册路径 context；旧 PENDING restrict 已 dispose。

### T5 · 未知工具名过滤与重试

**前置**：`MOSS_WORKSPACE_PATH=/ws`；agent cwd=`/ws/tasks/t_1`（WORKER）；`schemas()` 第一次缺 `task_spawn`、`plugin_manager`；第二次全量。

**步骤**：`agent/created`，然后两次 pre-step。

**期望**：
- created 的 `restrict` 只收到已注册的名字，不因未知名字抛错；`applied=false`。
- 第一次 pre-step 重试后仍缺两个名字；补齐后第二次 pre-step 应用完整 deny。
- 任何一次都不把未知名字传给 `restrict`；`result_submit` 始终不在 WORKER deny。

**T5b · 可选名缺失不重试**：preset 未挂载 `subagent`/`subagent_fork`（如 `minimal`）时，它们属于可选名；`applied` 仍为 true，后续 pre-step 不再重复 `restrict`/dispose。

### T6 · 生命周期清理

**前置**：MAIN 已应用 restrict + context。

**步骤**：触发 `agent/disposed`；再触发插件卸载 effect。

**期望**：
- restrict disposer 与 context disposer 各调用一次；Map 条目清空。
- 新 agent 重新创建时按 cwd 重新分类，不残留旧限制。

### T7 · 失败不阻断创建/回合

**前置**：`schemas()` 抛错；`restrict` 抛错；role 端点网络错误。

**步骤**：`agent/created` + `agent/pre-step`。

**期望**：
- `agent/created` 不抛错（agent 创建继续）。
- pre-step 仍 `await next()` 并返回下游决策；错误只记日志。
- turn 是否执行仍由运行时授权决定，本插件不额外放行。

### T8 · 主会话只读工具 Control 校验

**前置**：`MossWebControlTest` 内存存储；已采纳 MAIN `s_main`、WORKER `s_worker`、项目 `t_1`；另一 WORKER `s_other`。

**步骤**：
1. `GET /moss/web/tasks?actorSessionId=s_main`
2. `GET /moss/web/tasks?actorSessionId=s_worker`
3. `GET /moss/web/tasks?archived=hide`（不带 actor）
4. `GET /moss/web/tasks/t_1?actorSessionId=s_main`
5. `GET /moss/web/tasks/t_1?actorSessionId=s_worker`
6. `GET /moss/web/tasks/t_1`（不带 actor）
7. `GET /moss/web/attention?actorSessionId=s_main`
8. `GET /moss/web/attention?actorSessionId=s_worker`
9. `GET /moss/web/attention`（不带 actor）

**期望**：
- 1/4/7：200。
- 2/5/8：403 `E_NOT_MAIN_SESSION`。
- 3/6/9：200，与 v18 行为一致。
- 角色端点 `GET /moss/web/session/{id}/role`：MAIN → `MAIN`，WORKER → `WORKER` + `taskId`，不存在 → 404。

### T9 · `result_submit` 绑定调用者

**Node 侧**（`moss-task-tools.test.mjs`）：
1. actor `s_worker`，参数 `sessionId=s_worker` → 请求体含 `actorSessionId=s_worker`。
2. actor `s_worker`，参数 `sessionId=s_other` → `E_RESULT_SESSION_MISMATCH`，不发请求。
3. 没有 `exec.agent.session` → `E_NO_SESSION`，不发请求。
4. actor `s_worker`，省略 `sessionId` → 请求体 `sessionId=actorSessionId=s_worker`（模型不需要先找 `DSH_SESSION_ID`）。

**Java 侧**（`MossWebControlTest`）：
4. 无 `actorSessionId` → 403 `E_NOT_WORKER_SESSION`。
5. actor `s_main` + sessionId `s_main` → 403。
6. actor `s_worker` + sessionId `s_other` → 403（即使两者都 WORKER）。
7. actor `s_worker` + sessionId `s_worker` + taskId `t_1` → 200；`task_get.results` 中出现该结果包。
8. actor 是另一个 Principal 的 session id（且与 sessionId 相同）→ 404 `E_RESULT_TARGET`，不写结果。
9. `GET /moss/web/tasks?actorSessionId=`（空串）→ 200，与不带 actor 同义。

### T10 · `result_get` 与移除工具

**Node 侧**：
- `moss-task-tools` 注册列表中无 `result_get`，共 7 个 Moss 工具。
- `moss-role-tools` 的 MAIN/WORKER/PENDING deny 都含 `team_task_create/get/update/list`、`workflow`、`plugin_manager`、`subagent`、`subagent_fork`。

**Java 侧**：
- `tool-catalog.json` 48 条，不含 `result_get`；`ToolCatalogBaselineTest` 通过。
- `MossAssembly` / Tool Guard 默认 allowlist 不含 `result_get`。

**grep 侧**：
- `web/src`、`core/*/src/main`、`.github/workflows`、`deploy/` 不再有 `result_get`。
- 历史文档（`docs/versions/v14-*`、`docs/decisions/0016/0018`）允许保留，v19 文档说明已移除。

### T11 · schedule 回归

**步骤**：读取三个 deny 列表；跑现有 schedule 测试。

**期望**：`schedule_create/edit/list/view` 不在任何 deny；现有 schedule 用例不回归。

### T12 · 主会话路径上下文

**步骤**：MAIN 角色应用后读取 `systemPrompt.context` 注册参数。

**期望**：
- `name='moss:main-workspace-paths'`，`interpolate=false`，`order=getContextOrder('PLUGIN_CLIS')`。
- 文本含 `tasks/<taskId>/files/` 与 `tasks/<taskId>/sessions/<name>/`。
- WORKER 不注册。

### T13 · 术语

**步骤**：
1. `grep -rn "子会话" web/src/moss-task-tools.mjs docs/versions/v19-main-tool-surface`。
2. 检查工具描述：`task_spawn` 与 `result_submit` 使用「项目子会话」，不再用裸「子会话」指代项目会话。
3. `python3 scripts/check_docs.py`。

**期望**：v19 文档与 Moss 工具描述只剩「项目子会话 / 临时子代理」两种叫法；文档无断链。

### T14 · A8 本地/预发走查

**本地/预发**：
1. 主会话创建项目 `t_x`，`task_get` 得到 `relativePath=tasks/t_x`。
2. 故意在 `tasks/t_x/files/` 放一个标记文件，在 `tasks/t_x/sessions/worker-x/` 放一个日志文件。
3. 主会话用 `glob` / `grep` / `read` 检索到两个文件，并在回答里写出路径。
4. 项目子会话确认看不到 `task_list` / `task_get` / `attention_list` / `task_spawn`，能看到 `result_submit`。
5. 项目子会话提交结果包；主会话 `task_get` 读到 `results`。

**本地结果（2026-12-12，已执行）**：1–5 全部通过；`task_spawn` 子会话、人创建项目子会话、子会话分支都实测第一帧工具面。走查发现并修复了 `subagent`/`subagent_fork` 仍可见、`result_submit.sessionId` 不可发现两项，详见 [本地证据 §4](evidence/local-2026-12-11.md)。

**证据**：`docs/versions/v19-main-tool-surface/evidence/local-2026-12-11.md`（本地）；预发记录合并进同一文件或 `staging-…md`（未执行）。

### T15 · 完整回归

1. `mvn verify`
2. `node --test web/test/*.test.mjs`
3. `python3 scripts/check_docs.py`
4. `code-audit`（R1–R13）

## 4. 证据

| 证据 | 路径 |
|---|---|
| 本地 Node/Java 输出 | `evidence/local-2026-12-11.md` |
| 预发走查 | `evidence/staging-2026-12-11.md`（如执行） |
| 审计结论 | PR 描述 + `evidence/audit-2026-12-11.md`（如有） |

## 5. 风险与未覆盖

- Docker 不可用：PG/Testcontainers 用例本地不跑，由 CI/预发覆盖；Control 用例用内存存储。
- 真实 DSH `0.2.3-alpha.3` 的 `restrict` / `systemPrompt.context` 行为由预发 T14 复核；本地只证明 `0.2.3-alpha.2`。
- 首轮 PENDING 的代价（项目子会话首条消息可能看不到 `result_submit`）不构造自动化竞态；由 T3/T4 的状态机覆盖，真实链路在 T14 观察。
