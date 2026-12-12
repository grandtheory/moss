# 0023 · 会话角色决定工具可见性，Control 在调用者存在时复核

- 状态：已接受
- 日期：2026-12-11

## 背景

v14–v18 的主会话与项目子会话默认看到同一套 DSH + Moss 工具面。项目子会话能看到 `task_create` / `task_update` / `task_spawn`，调用后由 Control 403；主会话能看到 `result_submit`；`team_task_*`、`workflow`、`plugin_manager` 等与 Project/Task 模型无关或高风险的入口也混在工具面里。用户看到的是大量「点了会失败」或「不该由这个角色做」的工具。

需要区分两种会话：

- **主会话**（`SessionRole.MAIN`）：管理项目、派项目子会话、读全局待处理、处理 Goal。
- **项目子会话**（`SessionRole.WORKER`）：只负责自己项目里的活，用 `result_submit` 收口。

DSH 提供 per-agent `ctx.tools.restrict({deny})`，但只能在 agent-scoped context 上调用，且会拒绝未知工具名。Moss 的归属事实在 Session ledger 里，不在 DSH session header：`task_spawn` 子会话是 `origin=subagent`，人创建/分支创建的项目子会话是 root。DSH 又在 `agent/pre-step` 之前就解析工具集、组装 system prompt，因此限制不能等 pre-step。

候选方案：

- **A**：只靠 Control 校验，不改工具可见性。
- **B**：在 `moss-task-tools` 里按 `origin=subagent` 给不同工具集。
- **C**：新增 Moss 插件，在 `agent/created` 用 `origin` / cwd 预分类，未分类会话在 pre-step 查 Session ledger；用 DSH `restrict` 应用精确 deny。
- **D**：禁用 DSH 的 Team / Workflow / Plugin 插件，连 UI 一起移除。

## 决定

采用 **C**，并辅以 Control 的调用者校验。

- 新增 `moss-role-tools` 插件：
  - `agent/created` 用 session 形状分类：`origin=subagent`、`header.isSeeded`、或 cwd 在 `<workspace>/tasks/` 下 → WORKER；其它有 cwd 的 root 会话 → MAIN；没有 cwd/workspace 才先应用 PENDING（只留公共工具）。`isSeeded` 覆盖 `task_spawn` 子会话的分支——它的 header cwd 是父 cwd，单靠 cwd 会误判成 MAIN。
  - `agent/pre-step` 只对未分类会话调用新端点 `GET /moss/web/session/{id}/role`；读到角色后从**下一步**生效（当前步的工具集已解析）。
  - deny 列表按 **agent/preset 继承链**的可收紧工具名过滤，不只全局层：本 profile 的 `workflow`、`plugin_manager`、Goal、`present`、agent 三件套都在 per-session preset scope。先装新 restrict、再 dispose 旧 restrict；新限制失败时旧限制仍在，避免 fail-open。
  - 角色读不到（404/超时/Control 不可达）保持 PENDING。模型 step 是否执行仍由 `moss-runtime-plugin` 的 turn 授权 fail-closed 决定。
  - `agent/disposed` 和插件卸载释放所有 restrict/context；卸载后迟到的角色响应不再写限制。
- **归属只认 Session ledger 的 `SessionRole`**。`origin` / cwd 只用于第一帧可见性预分类，不作为归属、授权或数据库事实；管理写工具、全局读工具、结果提交仍由 Control 校验。
- 主会话独有的管理工具、Goal、`present`、原生 `list_agents`/`send_message`/`wait_agent` 对 WORKER 隐藏；`result_submit` 对 MAIN 隐藏；`team_task_*`、`workflow`、`plugin_manager`、`subagent`、`subagent_fork` 对两边都隐藏，但只隐藏、不卸载，保留 DSH UI/服务。
- `subagent`/`subagent_fork` 要进 `REMOVED`：profile 顶层的 `disabled` 只管 Host 组合里的实例，dsh-web-app 的 per-session preset 会重新挂载同名工具（2026-12-12 本地真实 Host 走查确认）。
- `result_get` 从工具注册面删除；结果统一从 `task_get.results` 读。`result_get`、`subagent`、`subagent_fork` 在 `REMOVED` 里是**可选名**：preset 未注册它们时不影响 `applied`，避免每个 step 重复 `restrict`。
- `result_submit` 的参数 `sessionId` 可省略，省略时取 `exec.agent.session.id`；显式给了别的 session 才拒绝。请求始终携带 `actorSessionId`；Control 要求 actor 是同 id 的 WORKER，否则 403 `E_NOT_WORKER_SESSION`。省略参数的理由：DSH 系统提示里没有 session id，要求模型先自己找出 `DSH_SESSION_ID` 是额外且易错的负担，而绑定事实本来就在工具侧。
- 主会话只读工具 `task_list` / `task_get` / `attention_list` 自动携带 `actorSessionId`；Control 只在 actor 存在时要求 MAIN。UI 与 Remote 不带 actor，行为不变。
- 主会话路径约定通过 `agent.ctx.systemPrompt.context` 注入：`tasks/<taskId>/files/`、`tasks/<taskId>/sessions/<name>/`。

## 理由

- **归属事实在 ledger，可见性可以预分类**：v17 已把项目归属收敛到 Session 表；工具面第一帧需要同步分类，而 Control 的 link 可能晚于 `agent/created`。用 origin/cwd 预分类只决定「显示哪些工具」，不写归属、不做授权；Control 仍是管理与结果提交的唯一判据。
- **created 是唯一能改第一帧的时点**：`tools.resolve` 与 `systemPrompt.assemble` 在 `agent/pre-step` 之前，限制必须在 `agent/created` 完成；未分类会话只能在 pre-step 查 Control，并从下一步生效。
- **preset scope 必须算进去**：`dsh-web-app` 把大部分模型工具挂在 per-session preset，`tools.restrict` 接受继承链名字；只读全局 `schemas()` 会把大部分 deny 名字漏掉。同样因为 preset 会重新挂载，`subagent`/`subagent_fork` 的 profile 顶层 `disabled` 不生效，模型工具面要在插件里再隐藏。
- **只隐藏不卸载**：需求的边界是「模型工具面」，不是删除 DSH 页面；禁用插件会扩大范围并影响 UI。
- **PENDING 只留公共工具**：角色未知时，宁可少给工具，也不让项目子会话拿到管理面。
- **Control 只在 actor 存在时校验读工具**：UI/Remote 用服务 token 调用，强制 actor 会破坏现有路径；模型工具始终携带 actor，已覆盖需要收紧的调用面。
- **这不是安全边界**：Host 级服务 token 仍可被 `bash` 直接使用；本决策只降低模型误用。

## 后果

- 新增 `web/src/moss-role-tools.mjs` 与 `web/test/moss-role-tools.test.mjs`；`cordis.patch.yml` 插入插件。
- 新增 Control 端点 `GET /moss/web/session/{id}/role`；`GET /moss/web/tasks`、`GET /moss/web/tasks/{id}`、`GET /moss/web/attention` 接受可选 `actorSessionId`；`POST /moss/web/results` 必填 `actorSessionId`。
- `result_get` 从 `moss-task-tools`、`tool-catalog.json`、部署 allowlist 与测试中删除；catalog 49 → 48。
- 正常主会话与项目子会话第一帧即按角色收紧，不依赖 link 时机；只有 cwd 缺失/不在 workspace 内的少数会话会先看到 PENDING 面，下一步解析后恢复。
- 角色/工具可见性不写入数据库；Host 重启后按持久化的 session header 重新分类。
- DSH 若改名或移除某个工具，插件按 `ctx.tools.schemas()` 过滤，不会因未知名字让整个限制调用失败。
- 不启用 Tool Guard，不做按会话的 POSIX 隔离；硬隔离需求另立架构。
- `actorSessionId` 是请求自报字段：Control 校验「声明的 session 是 WORKER 且与 actor 同 id」，不能证明 HTTP 调用者就是该 session；模型路径由工具侧绑定保证，bash 直调不在本版边界。
