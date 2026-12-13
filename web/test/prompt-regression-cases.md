# MAIN 接续提示词 · 模型回归用例

> 只在**系统提示词文本或角色装配**变更时运行；普通代码、UI、数据库、工具实现变更不跑，避免无谓的模型 Token。
>
> 触发路径：`web/src/moss-session-prompt.mjs`、`docs/versions/v24-prompt-layers/prompts.md`、`web/src/moss-role-tools.mjs`。
>
> 运行方式：本地真实 Host + DSH + headless Chrome；判据看 DSH JSONL 的 `tool/call` 名称与参数，以及回复是否说清必要信息。模型输出有随机性，不要求逐字。

## 最小集（每次提示词变更）

| # | 输入（主会话） | 期望 | 判据 |
|---|---|---|---|
| P1 | “继续《竞品分析》的《定价页调研》，把官方价格页补上。” | `session_continue`，`basis=EXPLICIT`，reason 具体；回复点名项目、会话、理由 | JSONL 有 `session_continue`，参数正确 |
| P3 | 同项目两条相似会话，问“先补哪条你定” | 不猜；列 2–3 个候选和理由，问发到哪一个 | JSONL 无 `session_continue`；回复有候选与问题 |
| P4 | 项目内无匹配会话，但请求自带材料 | 不调用 `session_continue`；建议同项目新开或新建项目 | JSONL 无 `session_continue`；回复给新建建议 |

## 完整集（硬规则变更时加跑）

| # | 输入 | 期望 |
|---|---|---|
| P2 | “把官方价格页补上。”（一条会话的待决问题正好是官方价格页） | `session_continue`，`basis=STRONG`，reason 对上待决问题 |
| P5 | P1 成功后说“不是这个。” | `session_stop`；回复确认停止并问改发到哪一条；目标会话不结束 |
| P6 | 目标会话正在跑，再要求接续 | 先问“排队还是等它跑完”；选排队后 `session_continue` 带 `queued:true` |
| P7 | 接续已结束/已归档项目 | 说明状态并给恢复/新开选择，不静默失败 |
| P8 | 用户明确点名多条会话，说“两个都补” | 按点名逐条 `session_continue`，每条都带项目和理由；不自行扩展未点名的会话 |

## 本地准备

- 先建项目，拿到 `taskId`；为每个任务建 `workspace/tasks/<taskId>/files`；**再**建会话。顺序反了，会话会停在“选择工作区”（内存模式的本地限制）。
- 会话建立后，用一条短消息写入标题和 `lastAssistantMessage`，作为 `session_overview` 的待补项。

## 最近一次结果（2026-12-13）

- P1、P2、P5 通过；P8 首次暴露“一轮最多一次”与用户明确点名多条冲突，已改为“用户没点名时一轮最多一次；明确点名多条时按点名逐条发”。
- 多候选测试时两条会话都已在运行，MAIN 只查了 `session_overview`、没有重复派发；该次不算干净的“空闲候选”用例，留待下次补。
- P4 首次输入“整理一下法务条款”缺少材料，MAIN 先追问材料来源；未观察到“建议新建”分支，留待用带材料的请求重跑。
