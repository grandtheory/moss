# 0024 · 持久项目子会话统一为 DSH 根会话，由同一个 `sessionController.create` 创建

- 状态：提议（待 C3 确认）
- 日期：2026-12-12
- 关联：[0023](0023-session-role-tool-visibility.md)、[0025](0025-helper-subagent-preset.md)、[v20 技术设计](../versions/v20-session-subagents/technical-design.md)

## 背景

v20 之前，项目子会话有两个创建入口，产品语义相同、技术形态不同：

| 入口 | DSH 形态 | 工具面预分类 | 能否当普通会话打开 | 完成通知 |
|---|---|---|---|---|
| 项目行 `+`（v15，人创建） | root session（`sessionController.create`） | cwd 在 `tasks/` → WORKER | 是 | ResultPack + 完成未读 |
| `task_spawn`（v14） | subagent session（`ctx.subagents.startActivation`） | `origin=subagent` → WORKER | 否（subagent-owned 不能 resume） | DSH 父子投递 + ResultPack |

同一个 ledger 结构（WORKER + taskId + parentSessionId）承载两种执行形态，导致：

- 工具面和能否打开取决于创建方式，而不是产品角色；
- 主会话无法用同一种方式管理自己创建的 worker（有的能发消息，有的不能）；
- 「每个会话管理自己的直接子级」无法在两种形态上统一实现；
- 旧 `task_spawn` worker 在 Host 重启后无法作为根会话恢复。

用户明确要求：**产品上一样的东西，技术上也要一样**。所有持久项目子会话都应是 DSH 根会话；人创建和工具创建调用同一个接口；主会话是特殊的根会话。

约束：

- stock `@deepseek-ai/dsh-api-session-controller` 的 `create({workspaceId|cwd, sessionId?, agentPreset?})` 在 Host 内可直调；浏览器项目行 `+` 用的就是它。
- `create` 按 `workspaceId` 建会话并 `attachSession`，客户端打开时才是普通会话页；仅 cwd 会落到「选择工作区」页。
- `session/created` 采纳对已有 `taskId` 的行幂等返回，不会把 worker 升成 MAIN（`SessionStore` 契约）。
- worker 的 `turn/end` 已由 Control `deriveWorkerOutcome` 写 ResultPack；不依赖 DSH 父子投递。
- 红线：不 fork DSH 上游。

候选方案：

- **A**：维持子代理 worker，给 subagent 会话加一层「当根会话打开」的兼容。
- **B**：`task_spawn` 直接调 `ctx.agents.createSession`（绕过 `sessionController`）。
- **C**：`task_spawn` 调 stock `sessionController.create`，与浏览器项目行 `+` 同路径。

## 决定

采用 **C**：

- 主会话、人创建 worker、`task_spawn` worker 都是 **DSH 根会话**（无 `parentSession`）。
- `task_spawn`：审批后 `workspaceRegistry.create(项目目录)` → `task/reserve` → `sessionController.create({workspaceId, sessionId})` → `sessionController.prompt({ sessionId, mode:'queue', content:[brief], requestId })`。
- cwd 统一为项目目录 `tasks/<taskId>/`；`task_spawn` 删除 `name` 参数。
- ledger 仍是归属事实：`role=WORKER`、`taskId`、`parentSessionId=主会话`；审批与 `SPAWN_*` 审计不变；人创建路径的 `WORKER_CREATED` 不变。
- 完成语义不变：`turn/end` → ResultPack/完成未读；主会话用 `task_get`/待处理收口。
- 旧子代理 worker 不迁移，按 `origin=subagent` 兼容为 WORKER；不能 `sessionController.prompt` 时返回 `E_LEGACY_SUBAGENT`。
- 临时子代理（v20 第二部分）仍是 DSH 子代理会话，见 [0025](0025-helper-subagent-preset.md)。

## 理由

- **同一接口消除双形态**：浏览器和 Host 调同一个 `create`，会话 header、能否打开、resume、分支、工具面预分类都自然一致。
- **产品树与执行树解耦**：ledger 管项目/父子/结果；DSH 只管执行。根会话不需要 DSH 树承载产品归属。
- **A 被否**：subagent-owned 会话被 stock 控制器明确拒绝 resume；做兼容等于在 DSH 之上再造一层会话打开协议，长期是第二事实源。
- **B 被否**：`ctx.agents.createSession` 跳过 workspace attach 与 preset 组合，客户端打开会落到工作区选择页；`sessionController` 正是为这条路径准备的公开面。
- **完成语义不需要新机制**：`deriveWorkerOutcome` 已按 ledger WORKER 处理 `turn/end`，与创建形态无关。

## 后果

- `task_spawn` 的工具结果去掉 `name`（`{kind:'activation', sessionId, taskId, label}`）；主会话仍异步等结果。
- 工具创建 worker 在侧栏打开是普通会话；可被 DSH 原生菜单分支（v17 行为）。
- `task_spawn` 不再创建 `tasks/<taskId>/sessions/<name>/`；v19 的路径 context 文案要同步（v20 实现）。
- 旧 worker：仍在 ledger 里，因此搜索/侧栏行为不变；它不能在新版被当根会话打开，`message_agent` 对它返回 `E_LEGACY_SUBAGENT`。接受为历史会话。
- 预发/生产要复核 stock `sessionController.create` 在 Host 内直调的权限与返回值，以及 `workspaceRegistry.create` 的幂等性。
