# v32 · 停止后插话接续（技术设计）

## 架构

### 组件与边界

本单元只有一个组件：Moss 的 DSH 运行时插件 [`web/src/moss-runtime-plugin.mjs`](../../../web/src/moss-runtime-plugin.mjs)。它已经通过 `apply(ctx)` 注册 `session/event` 观察者（文件内 `apply`，`ctx.on('session/event', …)`），本单元在该观察者里增加一个分支，不改 DSH 包、不改 Java core、不改 Web 界面。

```text
Web 停止按钮 / Esc Esc
        │
        ▼
DSH Host: agent.cancel({kind:'user'}, {keepInbox:true})
        │  abort turn signal（在跑工具随之中止）
        ▼
AgentLoop: turn/end { kind:'aborted', reason:{ kind:'user' } }
        │
        ▼
moss-runtime-plugin: session/event 观察者
        │  只读：ctx.agents.get(session.id)
        │        nextStep 中 source.kind === 'user' 的消息 id
        │  注意：此时仍在 Session.append 的发布窗口内，禁止 append
        ▼
queueMicrotask（发布窗口关闭后）
        │  重新取 agent；先把本批全部 remove(next-step)，再逐条 followup(next-turn)
        │  followup 在 abort 后 latch 一次唤醒
        ▼
AgentLoop 收敛到 idle → wakeDriver → 新 turn claim next-turn
        │
        ▼
插话作为后续轮次执行，模型回复
```

### 数据流的关键事实

- 停止的 Host 路径是 `cancel({kind:'user'}, {keepInbox:true})`（DSH `packages/api/session-controller/src/commands.ts`，`cancel` 方法）。它中止当前 turn，但保留 inbox。
- `steer` 把消息放进 `next-step`（DSH `packages/core/agent-loop/src/agent.ts`，`steer`/`send`）。只有到下一个 `preStep` 才会 claim（同文件 `preStep`）；工具批在 step 内 `await tools.execute`，所以不按停止时插话仍要等工具结束。
- abort 之后再 `followup`，`send` 会命中 `wakingAfterAbort`：目标改判为 `next-turn`，并在 `wakeDriver` 里 `wakeRequested = true`（同文件 `send` / `wakeDriver`）；driver 收敛时 `kick` 的 finally 看到 `wakeRequested && inbox.hasPending` 就唤醒（同文件 `kick`）。
- **发布窗口**：`session/event` 是在 `Session.append` 的 `entry.appending = true` 窗口内同步派发的；窗口内再 `append` 会被 `publicationEntry()` 以 `session append cannot reenter while another append is being published` 拒绝（DSH `packages/core/session/src/index.ts`，`append` / `publicationEntry` / `commit`）。`inbox.remove` 与 `followup` 都会 append，所以**不能在观察者里同步执行**；只能只读地记下消息 id，`queueMicrotask` 后再改 inbox。
- 因此插件做两段：**观察者内只读**（取 agent、筛出 `source.kind === 'user'` 的插话 id），**microtask 内写入**（重新取 agent，逐条 `remove` + `followup`）。不需要改 DSH 的 cancel/steer 语义，也不需要私有的 `wakeDriver`。

### 顺序与边界

- 插件按 `nextStep` 数组顺序逐条处理；`followup` 追加到 `next-turn` 尾部。若 `next-turn` 已有更早的排队消息，它们先执行，插话接在后面（FIFO，已由所有者确认）。
- 只移动 `source.kind === 'user'` 的消息。`runtime-context` / 工具注入的 context / `agent-message` 等留在 `next-step`；新 turn 的 `preStep` 会先 claim 全部 `next-step`、再取一条 `next-turn`，所以混排时 context 先于 `next-turn` 里的插话进模型。这是 DSH 既有顺序，本单元不改变。
- 凡 `turn/end` 的 reason **不是** `{kind:'aborted', reason:{kind:'user'}}`（`completed`、`blocked`、`error`、`max-tokens`、`interrupted`、`forked`，以及 `aborted` 的 `parent`/`disposed`/`hook`/`legacy`）一律不处理。
- 子代理会话（`session.header.origin === 'subagent'`）在观察者的既有早退处跳过，不进入接续逻辑；父级停止子代理时 cause 是 `parent`，本来也不会命中。
- 若停止发生在 `pre-step`/压缩阶段、插话已被 claim 并退回 `next-turn`，本单元不处理（所有者已确认保持现状）；它和更早的排队消息无法从公开 inbox 区分。
- 一条用户插话对应一次 `followup`，即一个后续轮次；多条插话按顺序各占一轮。不合并，保证可回放、顺序确定。
- 多条插话分两段写：**先把本批全部从 `next-step` 移除，再逐条 `followup`**。这样即使某个 `followup` 在 idle 状态下同步启动新轮、`preStep` 同步 claim 掉 `next-step`，后面的插话也不会被提前吃掉，顺序恒为用户发送顺序。
- 按 reason 判定，不区分发起者：`session_stop` 工具、其他插件用 `cancel({kind:'user'})` 取消 agent 时，也会命中同一行为；公开 inbox/reason 没有“谁发起的停止”标记。这一限制写进 PRD 和交付说明。

### 失败与竞态

- 调度函数整段 `try/catch`；恢复函数对 agent 查找、每条消息的 `remove`、每条消息的 `followup` 分别 `try/catch`，其余是本地遍历。日志模板用捕获的 `sessionId`（`session?.id ?? 'unknown'`），不再读 `session.id`；异常不向观察者外抛。
- 调度调用点位于 `/moss/web/events` 与 `/moss/web/turn/ended` 上报之后，所以即使接续本身失败，两条审计上报也已经发出。
- `ctx.agents.get(sessionId)` 返回 `undefined`（会话已释放）→ 跳过，不抛错。
- 读取 `nextStep` 后、`remove` 前消息被别的观察者移除 → `remove` 返回 `false`，跳过该条。
- `followup` 抛错时：若消息已进入 `next-turn`，保留并 `warn` 一条 `queued without wake`（等下一次自然唤醒）；若两个队列都没有它，尝试 `append('next-step', …)` 放回并 `warn`；回滚也失败则再 `warn` 一条带 id 的 `restore steering … failed`。回滚失败不静默吞掉。
- 已知限制：`remove` 与 `followup` 是两次同步 append，进程若恰好在两者之间崩溃，消息会停在 `outcome:'canceled'` 的已移除状态；本单元不做插件侧待重试集合。
- 同一消息不会处理两次：调度时按 id 去重；写入前重新在 `nextStep` 里按 id 查找；`turn/end` 只触发一次。

## 数据模型

无表、无 schema 变更。

- 使用 DSH 已有的 inbox projection：`agent.inbox.nextStep` / `nextTurn`，由 `agent/inbox/spliced` 事件持久化；插件只调用公开的 `remove` / `append` / `followup`，日志格式不变。
- 消息身份是 `UserMessage.id`。插件先 `remove` 再 `followup`，避免同一 id 同时出现在两个队列（inbox 的 `spliceQueue` 会对重复 id 抛错）。移动保留同一个消息对象，内容、附件、`source` 都不变。
- 停止的 turn 仍记为 `turn/end aborted/user`；插话作为后续 turn 运行。不新增事件类型、不新增表。

## 接口

无 HTTP / CLI / 对外 API 变更。插件依赖的 DSH 契约就是接口：

| 方向 | 符号 | 用途 |
|---|---|---|
| 监听 | `ctx.on('session/event', (session, event) => …)`（[`web/src/moss-runtime-plugin.mjs`](../../../web/src/moss-runtime-plugin.mjs)，`apply` 内） | 读取 `event.type === 'turn/end'` 与 `event.data.reason` |
| 依赖声明 | `export const inject = ['workspaceRegistry', 'typert', 'agents']`（同上） | 保证 `ctx.agents` 可用；与 [`web/src/moss-role-tools.mjs`](../../../web/src/moss-role-tools.mjs) 的 `inject = ['tools', 'agents']` 写法一致 |
| 读 | `ctx.agents.get(session.id)`（DSH agent registry；Moss 侧同类用法见 `moss-role-tools.mjs` 的 `ctx.agents.list()`） | 取活 Agent；无则跳过 |
| 读 | `agent.inbox.nextStep`（`packages/core/agent/src/runtime-types.ts`，`Inbox`） | 找待接续的用户插话 id |
| 延后 | `queueMicrotask(…)` | 等 `Session.append` 发布窗口关闭后再改 inbox |
| 写 | `agent.inbox.remove(messageId)`（同上） | 从 next-step 移除 |
| 写 | `agent.inbox.append('next-step', message)`（同上，仅异常回滚） | followup 失败且两个队列都没有它时放回 |
| 写 | `agent.followup(message)`（同上 `Agent`；实现在 DSH `agent-loop/src/agent.ts`） | 放进 next-turn 并唤醒 |

错误码：无新增。失败只写 `ctx.logger.warn`，不改 turn 结果，也不影响已有的 `/moss/web/events` 与 `/moss/web/turn/ended` 上报。

## 分期

- **本期（v32）**：插件分支 + 插件单测 + `code-map` 插件职责一行 + 三份版本文档。验收 A1–A7。
- **后续（不在本单元）**：
  - Ctrl+B / 工具调用转后台：需要 DSH 工具/job 层的 detach seam，另立交付单元。
  - `pre-step`/压缩边界里已 claim 又退回 next-turn 的插话：需要 DSH 在 claim 记录里区分 steering 与 queued，或提供显式 wake 原语。
  - 多插话合并成一轮：若 UX 需要，再在插件层改投递形状。
  - 来源区分：只接续 Web 用户发起的停止，需要 DSH 提供 cancel 来源标记。

## 已定决策

1. **D1**：按 `turn/end` 的 reason 判定，不区分停止发起者；`session_stop` / 其他插件的 `cancel({kind:'user'})` 同样接续。公开 inbox/reason 没有来源标记，本单元不引入额外协议。
2. **D2**：多条用户插话逐条 `followup`，每轮一条；不合并。
3. **D3**：正常路径不记日志；只在调度失败、`followup` 失败、回滚失败时 `warn`。
4. **D4**：子代理会话不处理（观察者既有早退），父级停止的 cause 是 `parent`，不命中。

## 开放问题

1. **Q1**：真实 DSH/模型走查缺 `XIAOMI_API_KEY`。**当前倾向**：单测与 DSH agent-loop 集成用例为主证据；真实 Web 走查在交付说明里记为“未执行（缺 key）”，由所有者补 key 后补跑。
