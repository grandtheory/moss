# v17 会话归属与工作台收口 · 需求（草案）

> 状态：**待确认，未开工**。本文件只记录 v16 收口后遗留的会话归属问题，不作为已批准需求。
>
> 前置：v16 待处理 inbox 基础组件。

## 要解决的问题

工作台侧栏不应存在「未归类会话」这一产品分类。当前 DSH 会话被 Moss 采纳时，会把两类本应属于其他上下文的会话变成独立 Worker：

1. **新浏览器上下文**（新标签页 / 新设备）会新建 DSH root 会话；Moss 采纳为 `WORKER`，`task_id=null`、`parent_session_id=null`。
2. **主会话 / 项目会话的「在新对话中分支」** 也是 root 会话；DSH 的 `session/created` 已发送 `parentSessionId` 与 `origin`，但 `MossWebControl.sessionCreated` 当前丢弃了这两个字段，导致分支无法继承父级归属。

Agent 侧目前是安全的：`task_spawn` 强制 `taskId`；原生 `subagent` / `subagent_fork` 被 `moss-tool-guard` 以 `E_USE_TASK_SPAWN` 拒绝，不落 Moss session。

## 待办

- [ ] `session/created` 的 `parentSessionId` / `origin` 透传到 `MossWebControl` 与 `SessionService`。
- [ ] 有父会话：
  - 父是项目 Worker → 继承同一 `taskId`，作为项目分支；
  - 父是主会话 → 作为主会话子会话，不进入项目树 / 收件箱。
- [ ] 无父会话且已有 MAIN：
  - 不再静默创建 entry Worker；
  - 复用主会话，或拒绝并提示用户选择项目。
- [ ] 删除「收件箱」分组；真出现未绑定会话时显示「选择项目」，不隐藏。
- [ ] 原生 `subagent` / `subagent_fork` 若重新开放，按 `origin=subagent` / Tool Guard 继续过滤，不进入 Moss session。
- [ ] 回归 T-A（新浏览器上下文）、T-B（主会话/项目会话分支）、T-C（原生 subagent）、T-D（原生新聊天入口）。

## 待确认

- `task_spawn` 是否只允许 MAIN 调用；Worker 是否需要创建项目的路径。
- 额外 root 会话在 DSH Host 层能否复用主会话，还是只能在 Moss 采纳层拒绝。
- 分支会话在 UI 上的位置（主会话下 / 项目下 / 独立“分支”组）。

## 不在本草案

- v16 已实现、待合并的待处理 inbox、默认 producer、插件服务不变。
- 原生 SubAgent 的正式产品化不在本草案内。
