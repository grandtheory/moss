# 0025 · 子代理用专用 agent preset 承载，直接子级管理合并 ledger 与 DSH catalog

- 状态：接受（2026-12-12）
- 关联：[0023](0023-session-role-tool-visibility.md)、[0026](0026-persistent-sessions-as-roots.md)、[v20 技术设计](../versions/v20-session-subagents/technical-design.md)

## 术语

- **Session（会话）**：持久对话，DSH 根会话，没有 `parentSession`。主会话是 MAIN Session，项目会话是 WORKER Session。
- **Subagent（子代理）**：一次性委派，DSH 子代理会话（`origin=subagent`、有 `parentSession` 与 `delegationDepth`），由 `agent_spawn` 创建。
- `task_spawn` 建的是 Session，不是 Subagent；Session 之间的父子关系只记在 Moss ledger 的 `parentSessionId`。

## 背景

v19 把 `subagent` / `subagent_fork` / `workflow` 从模型工具面隐藏后，主会话和项目会话都没有临时委派入口。v20 要让每个持久会话都能开**子代理**：一次性、不绑项目、不进项目列表、不单独出结果包，并且每个会话只管理自己的直接子级。

[0026](0026-persistent-sessions-as-roots.md) 先把持久项目会话统一成 DSH 根会话。因此：

- 持久会话（主会话 + 项目会话）都在 DSH 根层，彼此不是父子节点；
- 直接子级里，「项目会话」的事实只在 Moss ledger（`parentSessionId`），「子代理」的事实只在 DSH 子代理 catalog；
- 子代理需要一个能同时决定组合与工具面的载体，而不是靠 `restrict` 逐项 deny。

约束与已有事实：

- 原生 `subagent` / `subagent_fork` 由 dsh-web-app 的 per-session preset 提供；profile 顶层 `disabled` 管不到 preset 副本（v19 走查确认）。
- 原生 `list_agents` / `send_message` 是**整棵树**语义；`wait_agent` 只等调用者自己的收件箱。
- DSH 的 in-process spawn provider 支持给子代理选独立 `agentPreset`（`agentPreset: true`），并写进 session header。
- `ctx.subagents.startActivation` 支持 `maxDepth`、`delivery:'parent'`、`working-directory` 服务读取父会话当前目录。
- `sessionController.prompt` 可以给根会话（项目会话）追加消息并 resume 冷会话；subagent-owned 会话会被拒绝。

候选方案：

- **A**：重新启用原生 `subagent` 并包一层。
- **B**：Moss 自己维护子代理注册表（内存 + Control），用 `restrict` 收工具面。
- **C**：新增专用 agent preset `moss-subagent`；直接子级管理合并 ledger 子级（经 Control）与 DSH catalog 子级（子代理）。

## 决定

采用 **C**：

- 新增 `moss-subagent` agent preset，只挂干活工具（bash、fs、fs-search、skill、todo、web）与子代理 persona；不挂 jobs、schedule、ask、goal、present、office、cordis、plugin-manager、subagent、subagent-control、workflow。`tool-bash` 关闭后台运行与超时转后台。
- `agent_spawn` 用 `startActivation({ provider:'spawn', agentPreset:'moss-subagent', maxDepth:2, delivery:'parent', cwd: 父会话当前工作目录 })` 创建子代理；不弹审批、不写 Moss ledger。
- `moss-role-tools` 新增 SUBAGENT 角色：`header.agentPreset === 'moss-subagent'` 或 `origin=subagent`；隐藏全局 Moss 工具（`task_*`、`result_submit`、`agent_spawn`、`list_my_agents`、`message_agent` 等）。
- 并发沿用 DSH 默认的每棵子代理树 8 个槽；每个 v20 根会话是一棵独立树，不另设 Moss 上限。
- 直接子级管理：
  - `list_my_agents` = Control 的 ledger 子级（`parentSessionId` = 调用者）+ DSH catalog 的直接子代理；
  - `message_agent`：ledger 子级走 `sessionController.prompt`，子代理走 `ctx.subagents.sendMessage`；
  - 原生 `list_agents` / `send_message` 隐藏；原生 `wait_agent` 保留（只等子代理）。
- 子代理不写入 Moss ledger；工作台侧栏/项目/待处理天然不出现；搜索本来就只保留 ledger 会话，因此子代理不会出现（不是按 `origin` 过滤）；父会话的 DSH 子代理切换器保留。

## 理由

- **专用 preset 是组合边界，不只是可见性**：子代理的第一帧就是干活工具面，不依赖 `restrict` 或 Control 兜底；`agentPreset` 写进 header，Host 重启后仍能分类。
- **A 被否**：原生工具是整树语义、没有项目归属与审批边界；包一层仍要处理 preset 重挂载与整树泄漏，且子代理的工具面要靠 `restrict` 逐项 deny，容易漏。
- **B 被否**：注册表要自己维护生命周期与 Host 重启后的恢复；分类仍要异步查 Control，第一帧可能落到 PENDING；preset 方案更短、更可复核。
- **直接子级读两个事实源，而不是自建索引**：项目会话的父子关系在 ledger（0026 后不在 DSH 树里），子代理的父子关系在 DSH catalog；两边都是既有权威，合并读取即可。
- **wait_agent 保留原生**：子代理的完成只进调用者收件箱，没有跨树操作；项目会话不向父会话投递，完成看 ResultPack/完成未读。

## 后果

- 主会话工具面：相对 v19 去掉原生 `list_agents` / `send_message`，加 `agent_spawn` / `list_my_agents` / `message_agent`；`wait_agent` 保留。本地真实 Host 实测总数 39 个（见 [v20 本地证据](../versions/v20-session-subagents/evidence/local-2026-12-12.md)）。
- 项目会话：相对 v19 加 `wait_agent` 与三个新工具，保留 `result_submit`；本地实测总数 30 个。v19 本地 `standard` preset 没挂载 `web_search`、`exit_plan_mode`、`document_*`、`office_*`（见 [v19 技术设计](../versions/v19-main-tool-surface/technical-design.md)），v20 本地 profile 挂了其中 5 个，不按旧基线推算净增量。
- 子代理：本地实测 11 个：`bash`、`read`、`read_image`、`write`、`edit`、`glob`、`grep`、`web_fetch`、`web_search`、`skill`、`todo_write`。
- 主会话的 `list_my_agents` 同时看到人创建与工具创建的项目会话；它们都是 ledger 直接子级，消息走 `sessionController.prompt`。
- 子代理与父会话同 Principal UID、同进程；文件隔离边界不变；`bash` 仍可直连 Control，本决策不宣称拦住恶意调用。
- 预发/生产要复核 DSH `0.2.3-alpha.3` 的 preset selection、`maxDepth`、`working-directory.get`、`listDescendants` 与 `sessionController.prompt` 对根会话的行为。
