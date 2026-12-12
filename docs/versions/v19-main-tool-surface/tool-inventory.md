# 主会话 / 项目子会话 · 工具清单（评审草稿）

> 状态：梳理草稿，**不是** v19 需求文档，先给所有者看，确认后再进开工单。
>
> 依据：`core/harness/src/main/resources/tool-catalog.json`（DSH `0.2.3-alpha.2/alpha.3` + Moss 7 个工具）、`web/src/moss-task-tools.mjs`、`web/src/moss-role-tools.mjs`、`core/harness/.../MossWebControl.java`、DSH `0.2.3-alpha.2` 的 tool catalog 与 subagent 文档。

## 0. 先统一术语

| 概念 | 英文 | 定义 | 入口 | 生命周期 | 归属 | 主会话是否管理 |
|---|---|---|---|---|---|---|
| **临时子代理** | Transient Subagent | DSH 原生的一次性委派，不绑项目、不进项目列表，结果直接回调用方 | `subagent` / `subagent_fork`（v19 模型工具面隐藏）；`workflow` 也移除 | 一次任务 | 无 Task | 不管理 |
| **项目子会话** | Project Worker Session | `task_spawn` 创建、持久化的 Session，有 `taskId`、`parentSessionId`、独立 cwd，结果显示在项目下，通过结果包收口 | `task_spawn` | 持久 | 绑 Task | 管理 |

**结果包**（ResultPack / 交付说明）：项目子会话通过 `result_submit` 提交的结构化 handoff，字段为 `summary`、`artifacts`、`evidence`、`openQuestions`、`nextSteps`。`artifacts` 是 `workspace/tasks/<id>/files/` 下的相对路径，不是文件内容；结果包可选，不是每个会话都有。主会话从 `task_get.results` 读，工作台项目详情「结果」区展示 `summary` 与 `artifacts`。

注意：DSH 内部把两者都记成 `header.origin = 'subagent'`；那是实现层。产品层按**有没有 `taskId`** 区分。`subagent` / `subagent_fork` 的 profile 顶层 disabled 管不到 dsh-web-app preset 里的副本，v19 由 `moss-role-tools` 的 `REMOVED` 在模型工具面隐藏；`workflow` 也一并隐藏。

标签说明：

- 归属：`[主]` 主会话独有；`[子]` 项目子会话独有；`[共用]` 两者都可用；`[禁用]` 不注册或不可调用。
- 现状：`✅ 已锁` = 角色校验已生效；`⚠️ 未锁` = 两边都能调，靠模型自觉；`⛔ 禁用`；`—` 不适用。

## 1. Moss 工作台工具（8 个；v19 移除 `result_get` 后 7 个）

| 工具 | 作用 | 建议归属 | 现状 | 说明 |
|---|---|---|---|---|
| `task_create` | 创建项目（工作项归类文件夹）；项目是会话归属，不是执行单元 | `[主]` | ✅ 已锁 | Control 校验 `actorSessionId` 必须是 MAIN；项目子会话调用 403 `E_NOT_MAIN_SESSION` |
| `task_update` | 更新项目标题/目标/验收，归档/取消归档 | `[主]` | ✅ 已锁 | 同上；项目子会话 403 |
| `task_spawn` | 在项目里创建**项目子会话**；先弹用户审批，批准后才落盘和启动 | `[主]` | ✅ 已锁 | 项目子会话在开审批前就被 403；创建后 child 绑定 `taskId`、独立 cwd、结果包回主会话 |
| `task_list` | 列出当前用户的项目（默认不含归档） | `[主]` | ⚠️ 未锁 | 描述写“主会话在需要了解项目全貌时使用”；项目子会话现在也能调 |
| `task_get` | 读项目详情：目标、验收、会话列表、结果包摘要 | `[主]` | ⚠️ 未锁 | 返回的 `sessions` 只有 `sessionId/role/taskId/parentSessionId/subagentLabel/status/lastActiveAt`，不是聊天日志 |
| `result_get` | 按 `sessionId` 读取项目子会话的结构化结果包；没有结果返回 `found=false` | `[删除]` | v19 移除 | 与 `task_get` 的 `results` 重复；v19 后主会话统一从 `task_get` 读结果，不再保留按 session 的单独读取 |
| `result_submit` | 项目子会话提交结构化结果包：结论、产物、证据、待决问题、建议下一步 | `[子]` | ⚠️ 未锁 | Control 只校验 `taskId/sessionId` 归属，**不校验调用者就是该 session**；主会话或兄弟会话可代交 |
| `attention_list` | 列出当前用户未处理的待处理事项（审批、提问等） | `[主]` | ⚠️ 未锁 | 描述写“主会话只读”；项目子会话现在能列整个 Principal 的待处理 |

## 2. DSH 内核工具（注册 41 个，生效 39 个）

现状：这些工具都是 **Host 级全局注册**，主会话和项目子会话默认看到同一套（两行“现状”都是“两边可见”）；DSH 没有按 `MAIN/WORKER` 自动过滤。`subagent`、`subagent_fork` 的 profile 顶层 disabled 只关掉 Host 组合里的实例，preset 会重新挂载；v19 用 `moss-role-tools` 的 `REMOVED` 在模型工具面隐藏。

### 2.1 文件与执行

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `bash` | 执行 shell 命令；可跑 `grep`、`rg` 等 | `[共用]` | 两边可见 |
| `read` | 读取文件内容 | `[共用]` | 两边可见 |
| `read_image` | 读取图片给模型看 | `[共用]` | 两边可见 |
| `write` | 写文件 | `[共用]` | 两边可见 |
| `edit` | 精确字符串替换编辑文件 | `[共用]` | 两边可见 |
| `glob` | 按文件名模式找文件 | `[共用]` | 两边可见 |
| `grep` | 按内容搜索文件 | `[共用]` | 两边可见 |

### 2.2 网络

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `web_fetch` | 抓取指定 URL | `[共用]` | 两边可见 |
| `web_search` | 搜索网页 | `[共用]` | 两边可见 |

### 2.3 人机交互

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `ask_user_question` | 向用户提问并等待回答；Moss 会投递一条待处理项 | `[共用]` | 两边可见 |
| `present` | 把已有文件声明为最终交付物；宿主在本轮结束后展示 | `[共用]` | 两边可见 |

### 2.4 目标与计划

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `create_goal` | 创建持久化目标，让当前会话跨自动延续轮次持续工作 | `[共用]` | 两边可见 |
| `get_goal` | 读取当前会话目标与 revision | `[共用]` | 两边可见 |
| `update_goal` | 更新当前目标 | `[共用]` | 两边可见 |
| `todo_write` | 维护任务清单、展示进度 | `[共用]` | 两边可见 |
| `exit_plan_mode` | 规划模式下提交计划供用户评审并退出规划 | `[共用]` | 两边可见 |

### 2.5 代理、团队与编排

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `list_agents` | 列出 subagent 树：根、可继续后代、调用方自身；含 running/inactive 状态与容量 | `[主]` | 两边可见；树里会同时有临时子代理和项目子会话 |
| `send_message` | 给代理发消息；工作中的代理下一步接收，空闲代理启动新轮次 | `[主]` | 两边可见；可给树中任意其他代理发消息 |
| `wait_agent` | 等待下一步可处理输入（Agent 消息、完成通知、用户引导） | `[主]` | 两边可见 |
| `team_task_create` | 在共享 Team 任务板创建无 owner 的 pending task | `[待定]` | 两边可见；Moss 没有使用 Team 模型 |
| `team_task_get` | 读取共享任务的最新完整值 | `[待定]` | 两边可见 |
| `team_task_update` | 用最新 revision 对共享任务做 compare-and-set | `[待定]` | 两边可见 |
| `team_task_list` | 列出共享任务：readiness、owner、revision、blocker | `[待定]` | 两边可见 |
| `workflow` | 运行 JS 工作流脚本，大规模编排 subagent；`agent()` 可创建临时子代理 | `[主]` | 两边可见；**这是临时子代理仍然存在的入口之一** |

### 2.6 后台任务

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `job_list` | 列出后台任务（运行中/已完成）及 id、种类、状态 | `[共用]` | 两边可见 |
| `job_output` | 读取后台任务输出；流式任务返回增量 | `[共用]` | 两边可见 |
| `job_kill` | 取消正在运行的后台任务 | `[共用]` | 两边可见 |

### 2.7 技能

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `skill` | 加载某个 skill 的完整说明 | `[共用]` | 两边可见 |

### 2.8 定时任务

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `schedule_create` | 创建定时任务；每次触发把 prompt 作为用户消息投递到目标会话 | `[主]` | 两边可见；项目子会话不应自己排程 |
| `schedule_edit` | 更新、暂停、恢复或删除定时任务 | `[主]` | 两边可见 |
| `schedule_list` | 列出定时任务（含其他会话创建的） | `[主]` | 两边可见；会暴露其他会话的任务 |
| `schedule_view` | 按 id 查看定时任务 | `[主]` | 两边可见 |

### 2.9 文档 / Office

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `document_convert` | document 引擎的文件格式转换 | `[共用]` | 两边可见 |
| `document_recalculate` | document 引擎重算（表格公式等） | `[共用]` | 两边可见 |
| `document_render` | document 引擎把页面渲染成图片 | `[共用]` | 两边可见 |
| `office_convert` | Office 文档转换为其他格式，返回临时文件 | `[共用]` | 两边可见 |
| `office_recalculate` | 重算电子表格公式，返回临时工作簿 | `[共用]` | 两边可见 |
| `office_render` | 把文档页面、幻灯片或工作表区域渲染成图片 | `[共用]` | 两边可见 |

### 2.10 插件管理

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `plugin_manager` | 列出/启用/禁用/安装/移除插件；影响整个 profile，可能运行构建脚本 | `[禁用]` 或 `[主]`+审批 | 两边可见；`IRREVERSIBLE`，生产 Tool Guard 默认关闭 |

### 2.11 已禁用

| 工具 | 作用 | 建议归属 | 现状 |
|---|---|---|---|
| `subagent` | DSH 原生委派临时子代理 | `[禁用]` | profile 顶层 disabled + catalog 禁用；preset 副本由 `moss-role-tools` 在模型工具面隐藏 |
| `subagent_fork` | DSH 原生 fork 临时子代理 | `[禁用]` | 同上 |

## 3. 项目子会话的产出在哪里

主会话的 cwd 是 Principal workspace 根；项目子会话的 cwd 是项目下自己的目录：

```text
<principal>/
  workspace/                         # 主会话 cwd
    tasks/
      <task-id>/
        files/                       # 项目输入 / 产物；主会话可直接 glob/grep/read
        sessions/
          <child-name>/              # 项目子会话 cwd；主会话可直接 glob/grep/read
  sessions/                          # DSH JSONL 事件日志，与 workspace 同级
```

- **元数据**：`task_get` 已返回项目的会话列表、状态、结果包摘要；`task_list` 返回项目列表。不需要新工具。
- **项目文件 / 子会话目录**：都在主会话 workspace 内，用现有 `glob` / `grep` / `read` / `bash` 检索即可，前提是在主会话说明里写清路径约定。
- **原始会话消息 / 工具调用日志**：在 `<principal>/sessions/` 的 DSH JSONL 里，位于 workspace 之外、格式属于 DSH 内部实现。本版**不建议**暴露给模型；以后真需要按消息内容检索，再包一层 DSH 已有的 `ctx.sessionQuery`（FTS 索引已存在），不自己建索引。

## 4. 现状结论（v19 前）

1. 真正被主会话独占的只有 `task_create`、`task_update`、`task_spawn` 三个写工具。
2. `task_list`、`task_get`、`result_get`、`attention_list` 描述上是主会话用，但 Control 没按角色拦。
3. `result_submit` 没有绑定调用者，主会话或兄弟会话可以代交。
4. 项目子会话默认能看到全部 47 个生效工具（39 DSH + 8 Moss，catalog 口径）；v19 移除 `result_get` 后是 46 个（39 DSH + 7 Moss）。v19 按角色收紧后：主会话可见 39 个、项目子会话 27 个（catalog 口径）；本地 `standard` preset 真实 Host 实测为 35 / 23，把 `subagent`、`subagent_fork` 加入 `REMOVED` 后为 33 / 21。项目子会话不再看到 `task_*` 管理工具、Goal、`present`、整树 agent 管理与移除类工具。
5. v19 前：`subagent`/`subagent_fork` 名义上禁用、实际仍能被 preset 挂回；`workflow` 仍可创建临时子代理。v19 把三者都从模型工具面隐藏后，主会话与项目子会话都不再有临时子代理入口；`list_agents`/`send_message`/`wait_agent` 的树里只剩项目子会话。
6. 产出检索不需要新工具：元数据用 `task_get`，项目文件/子会话目录用 `glob`/`grep`/`read`；DSH 原始 JSONL 暂不暴露。

## 5. DSH 内核工具去留建议

> “删”指从**模型工具面**隐藏/不注册，不等于删 DSH 包，也不等于删对应 UI 页面。插件页、自动化任务页、Goal 条、Plan 模式这些是 DSH 自带 UI，是否保留要单独确认。

### 5.1 建议直接删（两边都不给）

| 工具 | 理由 |
|---|---|
| `plugin_manager` | 模型不需要改 profile；插件页有自己的 UI；`IRREVERSIBLE`，生产 Tool Guard 默认关闭。 |
| `team_task_create`、`team_task_get`、`team_task_update`、`team_task_list` | DSH Team 任务板与 Moss 的 Project/Task 模型重复；产品侧没有使用这套模型。 |
| `workflow` | 用 JS 编排临时子代理，绕过 `task_spawn` 的审批、项目归属和结果包；与“主会话只管项目子会话”直接冲突。 |
| `subagent`、`subagent_fork` | 已经禁用；v19 同时从模型工具面隐藏 preset 副本。 |

### 5.2 建议只给主会话（项目子会话隐藏）

| 工具 | 理由 |
|---|---|
| `create_goal`、`get_goal`、`update_goal` | DSH 的 goal 是“每会话一个、跨多轮/重启的长期目标”，带自动续行 Round；`create/edit/pause/resume` 只接受顶层 agent 的直接人类请求，`origin=subagent` 的项目子会话本来就会被 DSH 拒绝。 |
| `present` | 把已有文件声明为最终交付物；主会话对用户交付即可。项目子会话走 `result_submit` 的产物收口，是否也允许 `present` 待定。 |

### 5.3 建议保留（两边）

| 组 | 工具 | 理由 |
|---|---|---|
| 文件与执行 | `bash`、`read`、`read_image`、`write`、`edit`、`glob`、`grep` | 主会话和项目子会话都要干活 |
| 网络 | `web_fetch`、`web_search` | 查资料、抓网页 |
| 人机交互 | `ask_user_question` | 两边都可能需要问用户；Moss 会转成待处理 |
| 计划 | `todo_write`、`exit_plan_mode` | 规划/进度；`exit_plan_mode` 只在规划模式出现，隐藏可能把会话困在规划模式 |
| 后台任务 | `job_list`、`job_output`、`job_kill` | 与 `bash` 的后台任务绑定，不能拆 |
| 技能 | `skill` | 加载技能说明 |
| Office | `office_convert`、`office_recalculate`、`office_render` | 员工文档处理 |
| 定时任务 | `schedule_create`、`schedule_edit`、`schedule_list`、`schedule_view` | 可以给所有会话；但 DSH 的定时任务按目标 **session** 存储，没有 taskId。要做“归到项目”，需要 Moss 额外加项目维度，属于另一层产品设计。 |
| 代理管理（Moss 包装） | `list_my_agents`、`send_message`、`wait_agent` | 主会话和项目子会话都可用，但只看/只操作**自己的直接子级**；临时子代理不给。DSH 原生整树版隐藏。 |

### 5.4 待确认

| 工具 | 问题 |
|---|---|
| `document_convert`、`document_recalculate`、`document_render` | 本机 DSH `0.2.3-alpha.2` 找不到实现，catalog 来源写的是 alpha.3；需要在预发确认真实注册情况，再决定保留还是删。 |
| `team_task_*` | 删除工具后，DSH 自带的 Team UI 是否还要保留？如果保留，页面会没有模型入口。 |
| `schedule_*` | 可见性可以给所有会话；但“自动化任务归到项目”在 DSH 里没有现成维度（它按 session 存），需要 Moss 自己加 taskId/项目过滤和 UI 分组。 |
| `create_goal`、`update_goal` | Goal 条是 DSH 自带 UI；如果产品不用，主会话也不必给。 |
| `list_agents`、`send_message`、`wait_agent` | 原生工具是整棵树视角；如果坚持“每个持久会话都该有”，要么接受项目子会话能看到主会话和兄弟，要么由 Moss 包一层按子树过滤。 |
| `present` | 主会话交付用；项目子会话是否也允许直接向用户声明交付物，待定。 |

## 6. 临时子代理层级（v20 目标，不在 v19 实现）

> 本节描述的是版本切分后的 **v20** 能力；v19 只做工具可见性、权限和术语，不改 maxDepth、不加 `agent_spawn`。

模型：

```text
主会话（depth 0）
├─ 项目子会话 A（depth 1，绑 Task）
│  ├─ 临时子代理 A1（depth 2，叶子）
│  └─ 临时子代理 A2（depth 2，叶子）
├─ 主会话的临时子代理 M1（depth 1，叶子）
└─ 项目子会话 B（depth 1，绑 Task）
   └─ 临时子代理 B1（depth 2，叶子）
```

- 主会话和项目子会话都可以开临时子代理；临时子代理不绑 Task、不进项目列表、不单独出结果包，也不能再开下一级。
- **管理粒度是直接子级**：主会话看项目子会话 + 自己的临时子代理；项目子会话看自己的临时子代理；临时子代理看不到别人。
- 临时子代理的结果回到创建它的会话：项目子会话的 helper 回到项目子会话，再由 `result_submit` 汇总给主会话；主会话的 helper 直接回主会话。
- 主会话不管理项目子会话下面的 helper；工作台也不展示任何临时子代理。

实现要点：

1. **委派入口**：提供 Moss 的 `agent_spawn`（或重新启用 `tool-subagent` 并包一层），`maxDepth: 2`。主会话和项目子会话可用；临时子代理不可用（即使 depth 允许，也由 Moss 按“是否有 Task 归属 / 是否为主会话”拒绝）。
2. **直接子级管理**：DSH 原生 `list_agents` / `send_message` / `wait_agent` 是整棵树，隐藏；Moss 提供：
   - `list_my_agents`：只列直接子级（主会话看到项目子会话和自己的 helper；项目子会话看到自己的 helper；临时子代理空）；
   - `send_message` / `wait_agent`：目标必须是调用方的直接子级，否则拒绝。
3. **工作台过滤**：临时子代理的 DSH Session 不能出现在侧栏、项目列表、待处理；按“是否有 Moss Task 归属”过滤。
4. **提问与审批**：临时子代理默认不应直接出现在用户的待处理里（用户点不开一个不在工作台可见的 session）。建议优先实现“路由到创建它的父会话”：审批/提问出现在父会话名下，用户回答后回到 helper；如果这一层在 v19 太重，退化方案是 helper 不给 `ask_user_question`、也不触发需要用户审批的工具，需要输入就结束并回父会话。
5. **并发与权限**：临时子代理与父会话同进程、同 Principal UID，文件访问边界仍是 Principal；需要 cwd、提示词、工具策略三层约束，并给每个父会话设置 helper 并发上限。

## 7. 已定与待定

已定：

- [x] 术语：临时子代理 / 项目子会话。
- [x] 主会话独有：`task_create`、`task_update`、`task_spawn`、`task_list`、`task_get`、`attention_list`；`result_get` 移除，结果统一从 `task_get.results` 读。
- [x] 项目子会话可开临时子代理；临时子代理是叶子；每个会话只管理自己的直接子级。
- [x] 原生整树 `list_agents` / `send_message` / `wait_agent` 隐藏；由 Moss 提供直接子级版本。
- [x] `team_task_*`、`workflow`、`plugin_manager` 从模型工具面删除；`schedule_*` 两边可用；Goal 主会话独有；`present` 主会话独有。
- [x] 产出检索不新增工具，只补路径约定；DSH 原始 JSONL 不暴露。

待定（进技术设计前定）：

- [ ] 临时子代理的 `ask_user_question` / 工具审批：路由到父会话，还是 helper 不支持用户交互（需要输入就回父会话）。
- [ ] 每个父会话的 helper 并发上限（建议 2–3，另受 Host 总容量约束）。
- [ ] 主会话的临时 helper 结果是否需要在工作台留痕（建议不留，只回主会话）。
- [ ] `schedule_*` 归项目是后续版本，不在本次工具面里做。
- [ ] 临时子代理是否出现在 DSH 原生会话列表（工作台必须过滤，DSH 原生页面可能仍能看到）。

## 8. 版本切分

| 版本 | 范围 | 检查点 |
|---|---|---|
| **v19（本次）** | 术语「临时子代理 / 项目子会话」；主会话/项目子会话的工具可见性与执行权限；`result_submit` 绑定调用者；产出检索的路径约定。不改 maxDepth、不加 `agent_spawn`、不改 DSH 上游。 | 中 |
| **v20（后续）** | 项目子会话可开临时子代理：`agent_spawn`、`maxDepth: 2`、直接子级管理、工作台过滤 helper、提问/审批路由、并发上限。 | 重 |
