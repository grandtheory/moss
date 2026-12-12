# v20 会话树：持久会话统一为根会话 + 子代理 · 需求

> 状态：需求已确认并实现（C1，2026-12-12；结构方向 2026-12-12）。v20 合并后、发布前的术语整改随同一交付单元在本目录完成（`feat/v20-terminology`）。
>
> 前置：v19 已上线（生产 `8481a7ce`）。
>
> 关联：[v19 工具清单](../v19-main-tool-surface/tool-inventory.md)（§6 的“每父并发上限 / 提问审批路由 / Moss send_message”等设想已被本版 C1 取代）、[ADR 0025](../../decisions/0025-subagent-preset.md)（子代理与直接子级）、[v19 需求](../v19-main-tool-surface/prd.md)、[ADR 0023](../../decisions/0023-session-role-tool-visibility.md)（会话角色决定工具可见性）、[ADR 0026](../../decisions/0026-persistent-sessions-as-roots.md)（本版结构决策）、[v14 个人工作台](../v14-personal-workbench/prd.md)、[v15 人创建项目会话](../v15-human-worker-session/prd.md)。

## 术语

- **Session（会话）**：持久对话，DSH 根会话，没有 `parentSession`。主会话是 MAIN Session，项目会话是 WORKER Session。
- **Subagent（子代理）**：一次性委派，DSH 子代理会话（`origin=subagent`、有 `parentSession`），由 `agent_spawn` 创建。
- `task_spawn` 建 Session，不建 Subagent；Session 之间的父子关系只记在 Moss ledger 的 `parentSessionId`。

## 用户与场景

**同一件事的两种创建方式**：用户从项目行 `+` 建的项目会话，和主会话用 `task_spawn` 建的项目会话，在产品上是同一种东西（绑项目、持久、出结果包、能在侧栏打开）。v20 之前前者是 DSH 根会话、后者是 DSH 子代理会话：工具面、能否打开、能否分支、Host 重启后的命运都不一样。用户要求两者**是同一类会话**——都是 DSH 根会话，只是创建入口不同；主会话是其中特殊的一个（不绑项目、是其它项目会话的父）。

**主会话使用者**：经常需要顺手查一件事、读一组文件、跑一次对比，不想为每个一次性任务建项目、进项目列表、收结果包。希望主会话能直接派一个子代理，办完把结论带回来。

**项目会话**：在自己的项目里干活的持久会话。有时需要把一段可以并行的子任务交给子代理，自己继续做主线；子代理的结果回到它这里，最后由它统一 `result_submit` 给主会话。

**子代理**：一次性委派，只活一轮。不绑项目、不进项目列表、不单独出结果包，只把最终结论交回创建它的会话；它自己不能再开下一级，也不再是持久会话。

**平台/所有者**：希望会话树有一条简单规则：**持久会话都是根会话，临时委派才是子代理**。每个会话只管理自己的直接子级；子代理不出现在工作台导航和待处理里。同时清楚这不是新的安全隔离边界。

**现在用什么替代**：v19 把 `subagent` / `subagent_fork` / `workflow` 从模型工具面隐藏后，主会话和项目会话都没有临时委派入口；v20 之前 `task_spawn` 建出来的项目会话还是子代理，和人创建的项目会话行为不一致。

## 范围

### 第一部分：持久会话统一为 DSH 根会话

1. **同一类会话，同一个接口**
   - 主会话、人创建的项目会话、`task_spawn` 创建的项目会话，都是 DSH 根会话（session header 没有 `parentSession`），都由 stock `sessionController.create` 路径创建。
   - 人创建：浏览器项目行 `+` → `sessionController.create`（现状不变）。
   - 工具创建：主会话 `task_spawn` → 审批 → 项目 DSH workspace → `task/reserve` 登记 ledger → 同一个 `sessionController.create` → `sessionController.prompt` 投递 brief。reserve 先于 create，用于赢得 `session/created` 采纳竞态（已有 `taskId` 的行不会被升成 MAIN）。
   - 主会话是特殊根会话：ledger `role=MAIN`、不绑 Task；所有项目会话的 `parentSessionId` 都指向它。
2. **项目会话的归属与目录**
   - ledger 仍是归属事实：`Session(role=WORKER, taskId, parentSessionId=主会话, subagentLabel)`，`task_spawn` 的审批与 `SPAWN_*` 审计不变；人创建路径的 `WORKER_CREATED` 不变。
   - 目录与打开方式向人创建对齐：cwd = 项目目录 `tasks/<taskId>/`（人创建现状），并登记为该项目的 DSH workspace（按 `workspaceId` 创建），这样从侧栏点开就是普通会话页。
   - `task_spawn` 不再有 `name` 参数；项目会话的目录就是项目目录。
3. **工具面**
   - 第一帧分类按顺序：`agentPreset=moss-subagent` 或 `origin=subagent` → SUBAGENT；`isSeeded=true` 的普通分支 → WORKER；cwd 在 `<workspace>/tasks/` 下 → WORKER（对人创建、工具创建都成立）；其余有 cwd 的根会话 → MAIN；都没有 → PENDING，pre-step 再查 ledger。
   - 项目会话因此拿到 WORKER 工具面（含 `result_submit`，不含主会话管理/全局读工具），并可按第二部分开子代理。
4. **完成与结果**
   - 完成语义不变：项目会话正常结束的 `turn/end` 由 Control 写 ResultPack、点亮完成未读；主会话用 `task_get` / 待处理收口。不再依赖 DSH 的父子投递。
   - 项目会话自己负责 `result_submit`；主会话仍通过项目与结果包管理所有项目会话（人创建、工具创建一视同仁）。
5. **历史会话**
   - v15–v19 的子代理 worker 不迁移；它们不是 Session，v20 不提供兼容或消息入口，只保留只读记录。
6. **不变**
   - 数据库 schema、Control 的归属校验、审批、结果包、待处理、`schedule_*`、文件隔离边界都不变。

### 第二部分：子代理与直接子级管理

1. **委派入口：每个持久会话都能开子代理**
   - 主会话、项目会话（人创建、`task_spawn` 创建、以及它们的分支）都能创建子代理。
   - 子代理是 DSH 子代理会话（`origin=subagent`），叶子：不能再创建下一级；总深度上限 2（持久会话为深度 0/1，子代理为叶子）。
   - 子代理继承创建者的 cwd：主会话的子代理在 workspace 根，项目会话的子代理在项目目录。
   - 创建时给一段完整 brief；可选 name（小写英文，用于消息路由与展示）。
   - **不弹用户审批**（临时委派是短生命周期、无项目归属、无结果包；用深度、并发和工具面约束，不占用户注意力）。
2. **子代理的工具面**
   - 按 Claude Code 式子代理的能力给：`bash`、`read`、`read_image`、`write`、`edit`、`glob`、`grep`、`web_fetch`、`web_search`、`skill`、`todo_write`。
   - 不给：`task_*`、`result_submit`、Goal、`present`、agent 管理、委派入口、`schedule_*`、`job_*`、`ask_user_question`、`cordis_inspect`、`list_subagent_models`。
   - 子代理不直接向用户提问，也没有后台任务管理：需要人做决定时，它结束并把问题带回创建者，由创建者决定或向上转；长命令同步跑完再返回。
3. **直接子级管理（主会话和项目会话都有）**
   - `list_my_agents`：只列直接子级，两类合并：Moss ledger 里 `parentSessionId` 等于调用者的项目会话（人创建 + 工具创建；主会话能看到全部），以及 DSH 子代理 catalog 里调用者自己的子代理。项目会话的 ledger 子级为空，只看到自己的子代理；子代理的列表为空。
   - `message_agent`：目标必须是直接子级；项目会话经 `sessionController.prompt` 收消息，子代理经 DSH 子代理消息通道。
   - `wait_agent`：保留 DSH 原生，只等调用者自己的收件箱（即子代理的结果）；项目会话的完成看结果包/完成未读。原生整树 `list_agents` / `send_message` 继续隐藏。
4. **结果回流**
   - 子代理的最终回答回到创建者：完成后作为一条消息进入父会话收件箱，父会话可以继续干活或用 `wait_agent` 等；不写结果包、不进 `task_get.results`。
   - 项目会话可以用子代理的结论继续工作，最后照旧 `result_submit`。
5. **工作台**
   - 子代理不出现在侧栏、项目列表、待处理、搜索；不作为可打开的独立会话入口。
   - 父会话的执行详情里可以看到它发起了哪些子代理（保留会话内的 DSH 子代理显示，作为执行细节；不做新的工作台页面）。
6. **边界**
   - 不另设 Moss 并发上限；沿用 DSH 默认的每棵子代理树 8 个槽。
   - 子代理结束即释放，不占后台任务位；父会话结束时其未完成的子代理一并结束。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 子代理再开下一级（深度 > 2） | 层级越深越难管理、越难把结果收回；先把两层跑稳 | 有明确的多级编排需求时再评估 |
| 子代理绑 Task、进项目、出结果包 | 它们是执行细节，不是交付单元；结果由创建者负责收口 | 不做 |
| 子代理直接向用户提问/触发审批 | 用户点不开一个不在工作台里的会话；路由到父会话是另一套机制 | 有真实的子代理提问需求时，按父会话路由做 |
| 主会话管理项目会话下面的子代理 | 管理粒度只到直接子级 | 不做 |
| 工作台新增子代理页面、侧栏分组、待处理 | 不把执行细节升成导航实体 | 不做 |
| 旧子代理 worker 迁移为 Session | 它们不是 Session；v20 不迁移、不兼容，只保留只读记录 | 不做 |
| 定时任务归项目/归子代理 | DSH schedule 没有 taskId；v19 已决定不归项目 | 有明确自动化需求时 |
| 改 DSH 上游 / fork 子代理实现 | 红线：不 fork 上游 | 上游提供稳定直接子级过滤时 |
| 按会话的硬权限 / Tool Guard | 文件隔离仍是 Principal UID；子代理与父会话同 UID | 有硬隔离需求时另立架构 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `web/src/moss-task-tools.mjs`（`task_spawn` 改为根会话） | 是（模型工具面） | 主会话、测试 |
| 新增 `web/src/moss-agent-tools.mjs`（`agent_spawn` / `list_my_agents` / `message_agent`） | 是（模型工具面） | 主会话、项目会话、测试 |
| `web/src/moss-role-tools.mjs`（SUBAGENT 角色与工具面） | 是 | 所有会话 |
| `web/src/cordis.patch.yml`、`web/src/install-profile.mjs`（preset 与插件安装） | 是（profile） | Host |
| `web/src/moss-workbench-client/client.js`（无代码改动；既有 ledger 过滤覆盖子代理，走查确认） | 是（工作台） | 所有人 |
| `core/harness` Control（直接子级只读端点） | 是（契约） | Host、插件、测试 |
| `core/harness/src/main/resources/tool-catalog.json`（新工具条目/角色标注） | 是（工具目录） | Tool Guard、测试、文档 |
| `docs/decisions/0026-*.md`、`0025-*.md`、`docs/versions/v20-session-subagents/` | 是（文档权威） | 所有人 |
| `web/test/…`、`core/…/test` | 否 | CI |

不改数据库 schema；不改 DSH 上游；`core/application/port` 尽量不动（直接子级端点用现有 Task/Session 服务组合）。

## 多面对应

| 操作 | 界面 | 模型 / API 面 |
|---|---|---|
| 人创建项目会话 | 项目行 `+` | `sessionController.create` + `linkTaskSession` |
| 工具创建项目会话 | 无独立入口；审批卡 + 项目里出现会话 | `task_spawn` → workspace + `task_reserve` + `sessionController.create` + `prompt` |
| 打开项目会话 | 侧栏/项目行点开 | 普通 DSH 根会话页 |
| 开子代理 | 无独立入口；父会话执行详情里可见 | `agent_spawn` |
| 查看直接子级 | 无工作台入口 | `list_my_agents` |
| 给子级发消息 / 等结果 | 无独立入口 | `message_agent` / `wait_agent` |
| 子代理出现在导航/待处理 | 不出现 | — |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | `task_spawn` 创建出的项目会话与项目行 `+` 创建的项目会话是同一类 Session：DSH session header 无 `parentSession`、cwd 在 `tasks/<taskId>`、能像普通会话一样打开与继续对话 | 真实 Host 走查 + session header 断言 |
| A2 | 两种项目会话的 ledger 都是 WORKER + taskId + parent=主会话；审批与 `SPAWN_*` 审计不回归；人创建路径的 `WORKER_CREATED` 不回归（工具创建路径记录 `SPAWN_*`，不写 `WORKER_CREATED`） | Control/契约测试 + 走查 |
| A3 | 两种项目会话的第一帧工具面一致（WORKER 面）；`origin=subagent` → SUBAGENT | 角色工具面测试 + 真实 Host |
| A4 | 主会话和项目会话都出现「委派子代理」与直接子级管理；原生整树 `list_agents`/`send_message` 不再出现，`wait_agent` 保留；子代理没有委派、管理、`result_submit`、`task_*` | 角色工具面测试 + 走查 |
| A5 | 子代理尝试开下一级被拒绝（工具不出现；即使调用也按深度拒绝） | 工具面测试 + depth 契约用例 |
| A6 | `list_my_agents` 只返回直接子级且两类合并正确（人创建/工具创建的项目会话 + 自己的子代理）；`message_agent` 目标不是直接子级时拒绝；`wait_agent` 只等子代理 | 插件/契约测试 + T12 走查 |
| A7 | 子代理的最终回答回到创建者；不产生结果包；项目会话仍能 `result_submit`；项目会话完成时照旧产生 ResultPack 与完成未读 | 真实 Host 走查 + `task_get.results` 断言 |
| A8 | 子代理不出现在侧栏、项目列表、待处理、搜索；父会话工作台操作不受影响 | 走查（既有 ledger 过滤） |
| A9 | 不另设 Moss 并发上限；每个 v20 根会话一棵 DSH 子代理树，按 DSH 默认的每棵树 8 个槽约束；父会话结束/取消后子代理由 DSH 释放 | 并发用例 + 走查 |
| A10 | v14–v19 既有行为回归：建项目、`task_spawn`、结果包、待处理、`schedule_*`、断线恢复 | `mvn verify` + web tests + 走查 |

## 依赖与前置

- v19 已上线；`moss-role-tools` 与 Control 的角色校验保留。
- DSH `0.2.3-alpha.3` 提供 stock `sessionController`（`create` / `prompt` / `resume`）、`workspaceRegistry.create`、`ctx.subagents.startActivation` 与 `agentPreset`。
- 不新增数据库列；不改 Control 现有路径语义；不改 DSH 上游。
- Tool Guard 本版不开；子代理与父会话同 Principal UID，文件隔离边界不变。

## C1 已确认（2026-12-12）

1. 开子代理**不弹用户审批**；`task_spawn` 仍审批。
2. 子代理按 Claude Code 式子代理给干活工具（含 `web_search`）；不提供交互提问、后台任务、定时任务。需要人决定就结束并交回父会话。
3. 工作台侧栏/项目/待处理/搜索不出现子代理；父会话里保留 DSH 原生子代理显示，当作执行细节，不做新页面。
4. 不另设 Moss 并发上限；沿用 DSH 默认的每棵子代理树 8 个槽。
5. 直接子级管理保留原生 `wait_agent`；原生整树 `list_agents` / `send_message` 隐藏。

## 结构已确认（2026-12-12）

1. 所有持久项目会话（人创建、`task_spawn` 创建）都是 **DSH 根会话**，由同一个 `sessionController.create` 接口创建；主会话是特殊根会话。
2. 先统一持久会话（第一部分），再做子代理（第二部分）；两部分同属 v20。
3. 子代理仍是 DSH 子代理会话（`origin=subagent`），不写入 Moss ledger。
