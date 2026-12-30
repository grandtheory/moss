# v48 后续 TODO（下一版本）

> 状态：未开始；承接 [ADR 0053](../../decisions/0053-worker-flow-single-lifecycle.md) 的剩余收口项。

1. **统一主会话唤醒投递**
   - 现状：本地 `LocalNodeWorkerFlow.notifyReportReady` 写 `main_wakeups` 队列，由 Host wakeup loop 拉取；服务器 `ServerHostWorkerFlow.notifyReportReady` 为空，服务器 Host 插件在 `deliverTurnReport` 直接 `prompt`。因此服务器 `main_wakeups` 仍为 0 行，请求 id（`wake_*` vs `main-report-*`）和投递路径不同。
   - 目标：抽出统一的主会话唤醒投递契约（例如 `MainWakeupPort`/`ReportNotifier`，或服务器也切到 `main_wakeups` + wakeup loop），由不同 adapter 实现节点传输；保留统一的事件归因与幂等。
   - 验收：服务器与本地报告唤醒在 PG/事件中的结构、状态和归因一致；重复唤醒/重试不重复提示；写明保留的节点传输差异。

2. **收敛报告正文与移除重复事件 POST**
   - 现状：服务器唤醒走 `report-context` + `buildReportText`（含 openQuestions/nextSteps/artifacts/lastAssistantMessage），本地 `localWakeupReportText` 主要使用 summary；同时 `/reports` 已由 `WorkerFlow.recordReport` 写 `SESSION_REPORTED`，服务器插件仍重复 POST 同 `eventId` 事件（PG 目前靠唯一约束去重）。
   - 目标：抽出共享的报告正文格式化/上下文装配；删除服务器插件重复 POST `SESSION_REPORTED`，只保留 `WorkerFlow` 单一写入入口。
   - 验收：两侧 Report block 正文内容和结构一致；网络抓包/DB 中每个 report 只产生一次 `SESSION_REPORTED` 写入。

3. **收口节点派发审计与固有差异边界**
   - 现状：本地 `NodeAssignmentService` 直接写 `portal_events` 的 `NODE_DISPATCH_ACCEPTED` / `NODE_DISPATCH_DENIED`，没有经过 `WorkerFlow` 钩子或独立 port；服务器无节点派发链路。
   - 目标：把节点派发审计收进明确的 adapter/port 钩子（如 `NodeAuditPort`），统一审计字段结构；把 `node_id`、`project_dir`、节点派发审计明确记录为节点固有差异，不伪装成同值。
   - 验收：本地节点派发审计仍可追溯；服务器/本地共享流程测试覆盖审计钩子；文档记录固有差异清单。
