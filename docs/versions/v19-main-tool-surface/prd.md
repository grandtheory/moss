# v19 主会话工具面与项目子会话边界 · 需求

> 状态：需求已确认（C1，2026-12-11）。
>
> 前置：v18 已上线（生产 `2a2ca00`）。
>
> 关联：[工具清单](tool-inventory.md)（梳理草稿）、[界面](interface.md)（无新增页面）、[v14 个人工作台](../v14-personal-workbench/prd.md)（Project/Task/Worker）、[v15 人创建 Worker](../v15-human-worker-session/prd.md)、[v7 工具治理执行面](../v7-tool-guard-execution/prd.md)。

## 用户与场景

**主会话使用者**：在工作台里管理项目和员工的员工。主会话要创建项目、派项目子会话、看结果、处理待处理；它不应该被“子会话才能用”的工具干扰，也不应该能替项目子会话提交结果。

**项目子会话**：由 `task_spawn` 创建、绑定某个项目的持久会话。它只负责自己项目里的活，应该看到文件/执行/网络/提问/技能/结果提交这些干活工具，不应该看到建项目、派活、读全局待处理这些管理工具。

**临时子代理**：DSH 原生的一次性委派，不绑项目、不进项目列表；本版不重新启用它（`subagent`/`subagent_fork` 的 profile 顶层 disabled 管不到 preset 副本，模型工具面由角色插件一并隐藏；`workflow` 从模型工具面移除）。

**平台/所有者**：希望工具面按会话角色收敛，术语不再把“临时子代理”和“项目子会话”混叫；同时清楚这只是模型工具面的收敛，不是新的安全隔离边界。

**现在用什么替代**：主会话和项目子会话默认看到同一套约 47 个生效工具。项目子会话能看到 `task_create`/`task_update`/`task_spawn`，调用会 403；主会话能看到 `result_submit`；`list_agents`/`send_message`/`wait_agent` 对任何会话都展示整棵 subagent 树；`team_task_*`、`workflow`、`plugin_manager` 等与当前项目/任务模型无关或高风险的体也混在工具面里。

## 范围

### 做

1. **术语统一**
   - **临时子代理**（Transient Subagent）：DSH 原生一次性委派，不绑项目、不进项目列表、不单独出结果包。Moss 当前禁用 `subagent` / `subagent_fork`；`workflow` 在本版从模型工具面移除。
   - **项目子会话**（Project Worker Session）：`task_spawn` 创建、绑定 Task 的持久 Session，有 `taskId`、`parentSessionId`、独立 cwd，显示在项目下，通过结果包收口。
   - 文档、工具描述、代码注释统一这两种叫法；不改 `SessionRole.WORKER` 的库值，不改 DSH 的 `origin=subagent`。
   - 加一张术语表，说明 DSH 实现层 `origin=subagent` 同时覆盖两种，产品层按是否有 `taskId` 区分。
   - **结果包**（ResultPack / 交付说明）：项目子会话通过 `result_submit` 提交的结构化 handoff，字段为 `summary`、`artifacts`、`evidence`、`openQuestions`、`nextSteps`；`artifacts` 是项目 `files/` 下的相对路径，不是文件内容。结果包可选，不是每个会话都有；主会话从 `task_get.results` 读取，工作台项目详情的「结果」区展示 `summary` 与 `artifacts`。

2. **主会话独有的工具**
   - 已有硬校验：`task_create`、`task_update`、`task_spawn`。
   - 本版收紧：`task_list`、`task_get`、`attention_list`。项目子会话不再看到这些工具；即使调用，Control 仍按主会话校验拒绝。
   - `result_get` 从工具面移除：`task_get` 已经返回项目的 `sessions` 和 `results`，不需要按 session 单独再读一次。主会话读结果统一走 `task_get`。
   - Goal 三件套：`create_goal`、`get_goal`、`update_goal`，主会话独有。
   - `present` 主会话独有；项目子会话通过 `result_submit` 的产物收口。
   - DSH 原生 `list_agents`、`send_message`、`wait_agent`：本版主会话独有。它们展示整棵 subagent 树；v19 的树里只有主会话和项目子会话，等价于主会话的直接子级。v20 做临时子代理时再换成按直接子级过滤的 Moss 版本。

3. **项目子会话独有的工具**
   - `result_submit`：只有项目子会话可用；主会话不再看到。
   - 提交必须绑定调用者：`sessionId` 可省略，省略时用 `exec.agent.session.id`；显式填别的 session 拒绝。主会话或兄弟项目子会话不能代交。
   - 结果包由主会话通过 `task_get` 的项目 `results` 读取，不再有 `result_get`。
   - 项目子会话保留干活工具：文件/执行、网络、`ask_user_question`、`todo_write`、`job_*`、`skill`、Office、`schedule_*`。

4. **两边都从模型工具面移除**
   - `team_task_create`、`team_task_get`、`team_task_update`、`team_task_list`：DSH Team 任务板与 Moss 的 Project/Task 重复。
   - `workflow`：可编排临时子代理，绕过 `task_spawn` 的审批和项目归属。
   - `plugin_manager`：可改整个 profile，`IRREVERSIBLE`，模型不需要。
   - `subagent`、`subagent_fork`：profile 顶层 disabled 只关掉 Host 组合里的实例，preset 会重新挂载；一并从模型工具面隐藏，防止绕过 `task_spawn`。
   - 只从模型工具面移除；DSH 自带 UI 页面（插件页、Team 页等）是否保留不在本版范围。

5. **定时任务**
   - `schedule_create`、`schedule_edit`、`schedule_list`、`schedule_view` 维持两边可用。
   - 本版不做“定时任务归项目”；DSH 的 schedule 按目标 session 存储，没有 `taskId`，归项目需要 Moss 另加维度，留到后续版本。

6. **产出检索**
   - 不新增检索工具。
   - 主会话用 `glob` / `grep` / `read` / `bash` 检索项目文件与项目子会话目录：
     - `workspace/tasks/<taskId>/files/`（项目输入/产物）
     - `workspace/tasks/<taskId>/sessions/<name>/`（项目子会话 cwd）
   - 把这两个路径约定写进主会话的说明/提示，让模型知道去哪找。
   - DSH 原始 JSONL（`<principal>/sessions/`）不在本版暴露；以后需要按消息内容检索时，再包 DSH 已有的 `ctx.sessionQuery`，不自己建索引。

7. **回归**
   - v14/v15/v16/v17/v18 的项目、会话、待处理、结果包、断线恢复行为不变。
   - 项目子会话仍能完成文件/命令/网络/技能/Office 工作，仍能 `result_submit`。
   - 主会话仍能建项目、派项目子会话、读结果、处理待处理。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 项目子会话开临时子代理 | 需要改 `maxDepth`、加 `agent_spawn`、做直接子级管理、工作台过滤 helper、提问/审批路由；单独一版 | v20 |
| 按直接子级过滤的 `list_my_agents` / `send_message` / `wait_agent` | 依赖 v20 的临时子代理层级 | v20 |
| 定时任务归项目 | DSH schedule 没有 taskId；需要 Moss 加项目维度、过滤与 UI 分组 | 有明确自动化需求时 |
| 改 DSH 上游或 fork 工具 | 红线：不 fork 上游；只做 Moss 层包装/可见性 | 上游提供稳定 per-session 过滤时 |
| 启用 Tool Guard 或按会话做硬权限 | Tool Guard 是 Principal 级策略/审批/审计，不是会话级安全边界；本版只收敛模型工具面 | 有硬隔离需求时另立架构 |
| 改数据库 schema / `SessionRole` 库值 | 本版不需要迁移；术语只改文档与描述 | 不计划 |
| 改工作台 UI 结构 / 新增页面 | 本版只改模型工具面与文案 | v20 若需要 helper 展示再评估 |
| 让项目子会话读全局 `attention_list` 或兄弟结果 | 管理面归主会话；子会话只需要自己的任务上下文 | 不做 |
| 让主会话代交 `result_submit` | 结果包是项目子会话的收口动作，必须绑定调用者 | 不做 |
| 把结果包做成文件容器，或删掉结果包只留文件 | 结果包是交付说明，不是文件；删掉会失去结构化 handoff 和项目详情「结果」区 | 不做（保留结果包） |

## 安全边界

本版是**模型工具面的收敛**，不是新的安全隔离边界：

- 文件隔离仍是每 Principal UID + POSIX 权限；项目子会话与主会话同 UID。
- Control 的服务 token 仍是 Host 级；一个会用 `bash` 的模型理论上仍可直接请求 Control。隐藏工具只降低误用，不宣称拦住恶意调用。
- 真正的硬隔离需要每会话独立 token/UID 或独立 Host，不在本版。
- `result_submit` 的 `actorSessionId` 是请求自报字段：Control 能校验「声明的 session 是 WORKER 且 actor 与之一致」，不能证明 HTTP 调用者就是该 session；模型路径由工具侧绑定保证，bash 直调不在本版边界。
- Tool Guard 本版不开；如果以后要按角色/工具做平台策略，需要在 v7 的授权面上另做设计。

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `web/src/moss-task-tools.mjs`：角色可见性、`result_submit` 绑定调用者、工具描述术语 | 是（模型工具契约） | 主会话、项目子会话、测试 |
| 新增/调整的 Moss 工具可见性插件或配置（按会话角色隐藏 DSH 工具） | 是（工具注册面） | 所有会话 |
| `web/src/cordis.patch.yml`：`team_task_*`/`workflow`/`plugin_manager` 的模型工具面处理 | 是（profile 组合） | Host |
| `core/harness/.../MossWebControl.java`：task/result/attention 的角色校验与 result 调用者绑定 | 是（Control 契约） | Host、插件、测试 |
| `core/harness/src/main/resources/tool-catalog.json`：如需角色/归属标注 | 是（工具目录） | Tool Guard、测试、文档 |
| 主会话说明/提示中的产出路径约定 | 是（模型上下文） | 主会话 |
| `web/test/...`、`core/.../test`：角色可见性、result 绑定、回归 | 否 | CI |
| `docs/versions/v19-main-tool-surface/`、术语表、必要的 ADR 指针 | 是（文档权威） | 所有人 |

不改 `core/domain` / `core/application/port` 的端口签名，不改数据库，不改 Control 的现有路径语义。

## 多面对应

本版不改工作台 UI 结构，只有模型工具面与工具描述变化；用户可见的变化是“错误的工具调用卡片变少”。没有新增控件、页面或 API 路径。

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 文档与工具描述统一使用“临时子代理 / 项目子会话”；不再用“子会话”混指两者 | 术语表存在；grep 检查工具描述与 v19 文档 |
| A2 | 主会话能看到 `task_create`、`task_update`、`task_spawn`、`task_list`、`task_get`、`attention_list`、Goal 三件套、`present`、`list_agents`、`send_message`、`wait_agent`；`task_get` 返回项目 `sessions` 和 `results` | 角色工具面测试 + `task_get` 契约测试 |
| A3 | 项目子会话看不到上述主会话独有工具；仍能看到 `result_submit` 与干活工具；`result_get` 不再出现在任何会话 | 角色工具面测试 |
| A4 | 项目子会话即使直接调用主会话独有的写工具或读工具（带 `actorSessionId`），Control 返回 403 `E_NOT_MAIN_SESSION`；写工具走现有硬校验，读工具新增同样校验 | Control 测试 + 插件契约测试 |
| A5 | 模型工具 `result_submit` 只能提交调用者自己的 session；主会话或兄弟会话代交在工具层被拒绝；Control 要求 actor 与 session 同 id 且 session 是 WORKER；提交结果可在 `task_get.results` 中读到 | 插件/Control 测试 |
| A6 | `team_task_*`、`workflow`、`plugin_manager` 不出现在任何会话的模型工具面 | 角色工具面测试 |
| A7 | `schedule_*` 仍对主会话和项目子会话可用；行为不变 | 回归测试 |
| A8 | 主会话说明里写明 `tasks/<id>/files/` 与 `tasks/<id>/sessions/<name>/`；主会话能用 `glob`/`grep`/`read` 检索到项目产物 | 提示词检查 + 本地/预发走查 |
| A9 | v14–v18 的既有行为回归通过 | `mvn verify` + web tests + 文档检查 |

每条验收在测试方案里至少映射一个用例；A2/A3/A5/A6 必须有自动化测试，A8 必须有本地或预发走查记录。

## 依赖与前置

- v18 已上线；工作台与 Host 生命周期不变。
- DSH `0.2.3-alpha.2/alpha.3` 提供 `ctx.tools.restrict` / agent-scoped 工具可见性；具体用注册层还是 restrict 在技术设计定。
- DSH 原生 `subagent`/`subagent_fork` 不重新启用；profile 顶层 disabled 管不到 preset 副本，模型工具面由 `moss-role-tools` 的 `REMOVED`（可选名）隐藏。`workflow` 同样只从模型工具面移除，不改 DSH 包。
- 不新增数据库列，不改 Control 现有路径，不改 DSH 上游。
- Goal 的权限已由 DSH 限制为顶层人类请求；本版只做可见性，不改 goal 语义。

## C1 已确认（2026-12-11）

1. 术语用「临时子代理 / 项目子会话」。**确认。**
2. 主会话独有清单：`task_*` 管理 + `task_list`/`task_get`/`attention_list` + Goal + `present` + 原生 agent 管理三件套；`result_get` 移除，结果统一从 `task_get.results` 读。**确认。**
3. 项目子会话独有 `result_submit`，且绑定调用者；主会话不再看到；结果包通过 `task_get` 读取。**确认。**
4. 两边移除 `team_task_*`、`workflow`、`plugin_manager`；`schedule_*` 保留两边。**确认。**
5. 产出检索不新增工具，只加路径约定；DSH 原始 JSONL 不暴露。**确认。**
6. 本版只收敛模型工具面，不宣称新的安全隔离边界；Worker 临时子代理留 v20。**确认。**
