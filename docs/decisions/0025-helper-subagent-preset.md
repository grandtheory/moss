# 0025 · 临时子代理用专用 agent preset 承载，直接子级管理合并 ledger 与 DSH catalog

- 状态：提议（待 C3 确认）
- 日期：2026-12-12
- 关联：[0023](0023-session-role-tool-visibility.md)、[0024](0024-persistent-sessions-as-roots.md)、[v20 技术设计](../versions/v20-session-subagents/technical-design.md)

## 背景

v19 把 `subagent` / `subagent_fork` / `workflow` 从模型工具面隐藏后，主会话和项目子会话都没有临时委派入口。v20 要让每个持久会话都能开**临时子代理**（helper）：一次性、不绑项目、不进项目列表、不单独出结果包，并且每个会话只管理自己的直接子级。

[0024](0024-persistent-sessions-as-roots.md) 先把持久项目子会话统一成 DSH 根会话。因此：

- 持久会话（主会话 + 项目子会话）都在 DSH 根层，彼此不是父子节点；
- 直接子级里，「项目子会话」的事实只在 Moss ledger（`parentSessionId`），「临时子代理」的事实只在 DSH 子代理 catalog；
- helper 需要一个能同时决定组合与工具面的载体，而不是靠 `restrict` 逐项 deny。

约束与已有事实：

- 原生 `subagent` / `subagent_fork` 由 dsh-web-app 的 per-session preset 提供；profile 顶层 `disabled` 管不到 preset 副本（v19 走查确认）。
- 原生 `list_agents` / `send_message` 是**整棵树**语义；`wait_agent` 只等调用者自己的收件箱。
- DSH 的 in-process spawn provider 支持给子代理选独立 `agentPreset`（`agentPreset: true`），并写进 session header。
- `ctx.subagents.startActivation` 支持 `maxDepth`、`delivery:'parent'`、`working-directory` 服务读取父会话当前目录。
- `sessionController.prompt` 可以给根会话（项目子会话）追加消息并 resume 冷会话；subagent-owned 会话会被拒绝。

候选方案：

- **A**：重新启用原生 `subagent` 并包一层。
- **B**：Moss 自己维护 helper 注册表（内存 + Control），用 `restrict` 收工具面。
- **C**：新增专用 agent preset `moss-helper`；直接子级管理合并 ledger 子级（经 Control）与 DSH catalog 子级（helper）。

## 决定

采用 **C**：

- 新增 `moss-helper` agent preset，只挂干活工具（bash、fs、fs-search、skill、todo、web）与 helper persona；不挂 jobs、schedule、ask、goal、present、office、cordis、plugin-manager、subagent、subagent-control、workflow。`tool-bash` 关闭后台运行与超时转后台。
- `agent_spawn` 用 `startActivation({ provider:'spawn', agentPreset:'moss-helper', maxDepth:2, delivery:'parent', cwd: 父会话当前工作目录 })` 创建 helper；不弹审批、不写 Moss ledger。
- `moss-role-tools` 新增 HELPER 角色，按 `header.agentPreset === 'moss-helper'` 分类；隐藏全局 Moss 工具（`task_*`、`result_submit`、`agent_spawn`、`list_my_agents`、`message_agent` 等）。
- 并发沿用 DSH 默认的每棵子代理树 8 个槽；每个 v20 根会话是一棵独立树（旧子代理 worker 的 helper 仍挂在原树），不另设 Moss 上限。
- 旧子代理 worker 同时在 ledger 与 catalog 时按 id 去重，保留 project 语义；按 id 或 name 发消息都返回 `E_LEGACY_SUBAGENT`。
- 直接子级管理：
  - `list_my_agents` = Control 的 ledger 子级（`parentSessionId` = 调用者）+ DSH catalog 的直接 helper；
  - `message_agent`：ledger 子级走 `sessionController.prompt`，helper 走 `ctx.subagents.sendMessage`；
  - 原生 `list_agents` / `send_message` 隐藏；原生 `wait_agent` 保留（只等 helper）。
- helper 不写入 Moss ledger；工作台侧栏/项目/待处理天然不出现；搜索本来就只保留 ledger 会话，因此 helper 不会出现（不是按 `origin` 过滤）；父会话的 DSH 子代理切换器保留。

## 理由

- **专用 preset 是组合边界，不只是可见性**：helper 的第一帧就是干活工具面，不依赖 `restrict` 或 Control 兜底；`agentPreset` 写进 header，Host 重启后仍能分类。
- **A 被否**：原生工具是整树语义、没有项目归属与审批边界；包一层仍要处理 preset 重挂载与整树泄漏，且 helper 的工具面要靠 `restrict` 逐项 deny，容易漏。
- **B 被否**：注册表要自己维护生命周期与 Host 重启后的恢复；分类仍要异步查 Control，第一帧可能落到 PENDING；preset 方案更短、更可复核。
- **直接子级读两个事实源，而不是自建索引**：项目子会话的父子关系在 ledger（0024 后不在 DSH 树里），helper 的父子关系在 DSH catalog；两边都是既有权威，合并读取即可。
- **wait_agent 保留原生**：helper 的完成只进调用者收件箱，没有跨树操作；项目子级不向父会话投递，完成看 ResultPack/完成未读。

## 后果

- 主会话工具面：相对 v19 去掉原生 `list_agents` / `send_message`，加 `agent_spawn` / `list_my_agents` / `message_agent`；`wait_agent` 保留。本地真实 Host 实测 39 个（见 [v20 本地证据](../versions/v20-session-subagents/evidence/local-2026-12-12.md)）。
- 项目子会话：相对 v19 加 `wait_agent` 与三个新工具，保留 `result_submit`；本地实测 30 个。
- helper：本地实测 11 个：`bash`、`read`、`read_image`、`write`、`edit`、`glob`、`grep`、`web_fetch`、`web_search`、`skill`、`todo_write`。
- 主会话的 `list_my_agents` 同时看到人创建与工具创建的 worker；它们都是 ledger 直接子级，消息走 `sessionController.prompt`。
- 旧子代理 worker（`origin=subagent`）在 ledger 里仍是直接子级，但不能 `sessionController.prompt`；`message_agent` 返回 `E_LEGACY_SUBAGENT`。
- helper 与父会话同 Principal UID、同进程；文件隔离边界不变；`bash` 仍可直连 Control，本决策不宣称拦住恶意调用。
- 预发/生产要复核 DSH `0.2.3-alpha.3` 的 preset selection、`maxDepth`、`working-directory.get`、`listDescendants` 与 `sessionController.prompt` 对根会话的行为。
