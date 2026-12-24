# 0032 · 模型工具按 session / subagent 分族命名

- 状态：接受（2026-12-13）
- 日期：2026-12-13
- 关联：[v30 需求](../versions/v30-session-subagent-tools/prd.md)、[v30 技术设计](../versions/v30-session-subagent-tools/technical-design.md)、[0023](0023-session-role-tool-visibility.md)、[0026](0026-persistent-sessions-as-roots.md)、[0029](0029-light-projects-and-session-continuation.md)

## 背景

v20 引入 `list_my_agents` / `message_agent` 时，把**项目会话**（WORKER Session）和**子代理**（Subagent）放在同一组工具里，靠 `kind` 字段区分：`list_my_agents` 同时列两类，`message_agent` 按 `kind` 分叉投递。

v27（ADR 0029）已经拆掉消息路径：`message_agent` 收窄为只发子代理，项目会话改由 `session_continue` 负责，并新增 `session_overview` / `session_stop`。但命名仍不一致：

- `task_spawn` 名字是 `task_`，实际创建的是项目**会话**；项目会话的其它工具却已经是 `session_overview` / `session_continue` / `session_stop`。
- `agent_spawn` / `message_agent` 名字是 `agent`，实际只操作**子代理**。
- `list_my_agents` 仍同时列项目会话和子代理，且 `my` 包含人创建的项目会话——名不副实。

后果是模型必须靠工具描述和返回字段自己推断“这个工具操作的是会话还是子代理”，树变深或语义重叠时容易误判。

## 决定

模型工具按操作对象分两族命名，名字即对象：

- **session 族**（项目会话）：`session_spawn`（原 `task_spawn`）、`session_overview`、`session_continue`、`session_stop`。**仅 MAIN 持有**。
- **subagent 族**（子代理）：`subagent_spawn`（原 `agent_spawn`）、`subagent_list`（原 `list_my_agents`，只列子代理）、`subagent_message`（原 `message_agent`，只发子代理）。MAIN 与 WORKER 都持有。
- `wait_agent` 保持原生名，不改（它等的是调用者自己的收件箱，且来自 DSH `tool-subagent-control`，改名需额外包一层并隐藏原生）。
- 不保留旧名别名或兼容层；内部模型工具面一次性切换。

## 理由

- **名实一致**：工具名直接表达操作对象，模型不必再靠 `kind` 分叉判断。
- **发现路径分离**：项目会话由 `session_overview` / `task_get` 发现；子代理由 `subagent_list` 发现；不再有一个混合列表。
- **角色边界一致**：session 族只归 MAIN，符合“Worker 不做会话管理”的既有角色划分（ADR 0023）；subagent 族两边可用，因为 WORKER 也能开自己的子代理。
- **沿用现有命名族**：`session_overview` / `session_continue` / `session_stop` 已是名词前缀，`session_spawn` 与它们同构；subagent 族对应为 `subagent_*`。
- **不新增能力**：v27 已完成会话/子代理的消息拆分，本决定只统一命名并收窄 `list`，降低改动风险。

## 后果

- 破坏性改名：`web/src` 插件、`tool-catalog.json`、`ToolCatalogBaselineTest`、角色提示词、部署/门户工具白名单、测试与架构文档都要同步。
- 没有旧名别名：任何仍在引用旧名的外部提示词或脚本会失效；仓内当前源码与配置已同步，历史版本文档保留旧名（记录当时事实）；`v24-prompt-layers/prompts.md` 属与 `moss-session-prompt.mjs` 逐字同步的提示词正文，随实现更新。
- 不改 Control HTTP 端点、不改数据模型，也不改变 `session_continue` 的护栏（`reason` / `basis` / `queued`）。
- 后续如需“主会话读项目会话在干嘛”，另立单元挂载上游 `dsh-tool-session-query`，不与本决定混在一起。
