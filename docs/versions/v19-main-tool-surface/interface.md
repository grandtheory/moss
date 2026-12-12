# v19 主会话工具面与项目子会话边界 · 界面

> 状态：无新增页面、无布局变更；本文件说明用户能感知到的变化与不变的部分。

## 1. 用户能感知的变化

| 场景 | v18 | v19 |
|---|---|---|
| 主会话工具面 | 约 47 个（catalog 口径；本地 `standard` preset 实测 35），包含 `result_submit`、`team_task_*`、`workflow`、`plugin_manager` | 约 33 个（本地实测）；管理、Goal、`present`、agent 三件套与干活工具；不再出现 `result_submit`、`subagent` 与移除类工具 |
| 项目子会话工具面 | 约 47 个（本地实测 23），管理工具点了才 403 | 约 21 个（本地实测）；只保留干活工具与 `result_submit` |
| 主会话读结果 | `task_get` 或已移除的 `result_get` | 统一 `task_get` 的 `results` |
| 项目子会话提交结果 | 可代交任意 session | 只能提交自己的 session；主会话/兄弟会话代交被拒绝 |
| 主会话找项目产物 | 无路径提示 | 主会话说明中出现 `tasks/<taskId>/files/`、`tasks/<taskId>/sessions/<name>/` |
| 工作台左栏、项目详情、待处理 | — | 不变 |
| DSH 自带插件页、Team 页、Goal 条 | — | 页面仍在；只是模型工具面不再暴露对应工具 |

用户看到的主要变化是「错误的工具调用卡片变少」：项目子会话不再尝试 `task_create` / `task_spawn`，主会话不再尝试 `result_submit`。

## 2. 不变

- 没有新增控件、页面、按钮或导航。
- 项目详情「结果」区仍展示 `summary` 与 `artifacts`。
- 待处理页的 APPROVAL / ASK_QUESTION / TURN_ERROR 形态不变。
- 会话选择器、分支入口、断线恢复提示条不变。
- Tool Guard 默认仍关闭；本版不做按会话的硬权限 UI。

## 3. 走查点

1. 主会话发送「创建一个项目」：模型直接调 `task_create`，不再先试 `result_submit`。
2. 项目子会话发送「汇报结果」：模型用 `result_submit`，`sessionId` 可省略（省略时取调用者）；显式填别的会话会被拒绝。
3. 项目子会话尝试「新建项目」：工具面没有 `task_create`，不会出现点了才 403 的卡片。
4. 主会话 `task_get` 一个项目：能看到 `sessions` 与 `results`。
5. 主会话用 `glob` 找 `tasks/<id>/files/`：能找到产物。
