# 0021 · 待处理是 producer 无关的 Inbox，不是某个工具的功能

- 状态：已接受
- 日期：2026-12-10

## 背景

v14 / v15 把待处理做成了一个事项表，但 producer 是绑死的：`attention_ask` 只服务澄清，`deriveWorkerOutcome` 只从轮次结束派生 REVIEW / BLOCKED，APPROVAL 只由 `task_spawn` 创建。这套结构带来三个问题：

- 人创建的交互会话每轮完成都派生一条 REVIEW；主动停止派生 BLOCKED 并把 Task 置 WAITING，界面没有恢复入口。
- 待处理页面成了消息回执的堆积处，而不是「需要用户决定的事」的收件箱。
- 任何新工具、事件或时间规则想投递事项，都必须改 core 的派生逻辑或新增一个专用工具。

同时 Task 带 INBOX / ACTIVE / WAITING / DONE 工作流状态，项目其实是用户定义的 metadata，不需要维护状态机。

候选方案：

- **A**：保留工具绑定的待处理，只删掉每轮 REVIEW / 停止 BLOCKED。
- **B**：保留现有结构，新增 `RECEIPT` 类型和第二个「回执」列表。
- **C**：把待处理重做成 producer 无关的 inbox 原语：标准信封、内部状态机、producer 适配器、策略层；Task 去工作流状态。
- **D**：做 inbox 原语，但只允许 `attention_ask` 一个 producer。

## 决定

采用 **C**。

- 待处理是一个 inbox 原语：调用方用标准信封投递，inbox 只负责存储、去重、排序、状态迁移和审计，不解释业务。
- 内部状态：`OPEN / RESOLVED / CANCELLED / EXPIRED`；事件或时间触发迁移，终态不可逆。
- producer 包括：任意工具（标准 API）、内置审批、事件适配器（轮次完成 / 异常）、时间到期、插件 / 用户。工具只是 producer 的一种，不是 inbox 的架构。
- 新增策略层：默认开启项目会话审批、原生提问与工具 / 沙箱审批；正常轮次完成只写 ResultPack / 绿点，不提供 `TURN_COMPLETED` producer；异常回执默认关闭。每个 Principal 可以按 `producer + kind` 覆盖开关与 TTL。
- 删除 `attention_ask` 的 agent 工具面，不新增通用 `attention_emit`；原生提问、`task_spawn` 审批和 `approval/request` 审批分别由 hook 适配，插件仍可直接调用同一 API。
- Task 去掉 INBOX / ACTIVE / WAITING / DONE，只保留可逆的归档标记；归档时取消名下 OPEN 事项。
- 迁移时关闭旧 OPEN 的 REVIEW / BLOCKED，保留历史与审计。

## 理由

- **工具与 inbox 解耦**：任何工具、事件、时间规则用同一个信封投递；新增 producer 不需要改 core。选项 A / D 仍把 inbox 绑在某个工具或 core 派生器上，扩展一次就要改一次。
- **状态机足够小**：四个生命周期状态覆盖「待处理 / 已解决 / 已撤销 / 已过期」；不把 inbox 做成工作流引擎。选项 B 的第二个列表会重新制造噪音，且没有解决 producer 耦合。
- **策略层防止收件箱变成噪音**：投递能力开放，但默认只开项目会话审批、原生提问和工具 / 沙箱审批；正常完成只留绿点，异常回执要用户显式开启。没有策略层，「任何工具都能投递」会直接变成垃圾收件箱。
- **Task 是 metadata**：项目没有完成态；归档表达「不再关注」即可。去掉状态机消除了停止即 WAITING、无法恢复的锁死问题。
- **ResultPack 保留**：轮次结果仍是项目详情里的回执，不需要进入待处理。

## 后果

- 新增标准信封、状态机、策略表 / API、到期任务和通用 UI；`attention_items` 增加 `producer` / `dismissible` / `expires_at`，旧 `evidence` 重命名为 `payload`，去重改为 OPEN 部分索引；`tasks.status` 删除。
- producer 共享 Host Control token，`producer` 是审计与策略标签，不是认证边界；插件级凭据另开版本。
- v16 不做 ACKED / 未读、延迟投递 / 重复提醒、策略配置界面和通知渠道。
- 迁移包含 `DROP COLUMN status`、`evidence` → `payload` 重命名与旧唯一约束删除，属于破坏性结构变更；预发 / 生产执行前需要所有者明确批准。
- 旧的 `REVIEW` / `BLOCKED` 生产者删除；轮次结束只写 ResultPack。事件回执要显式开启 `moss.core.events` 策略。
