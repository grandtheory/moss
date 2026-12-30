# 0053 · Worker 生命周期单一流程与会话标题统一

## 背景

v48 本地节点接入后，服务器的内置 Host 与本地节点各自实现了 Worker 的创建、派发、turn 事件、报告与回执唤醒写入，导致同一语义出现两套状态机和两套事件 payload，并在 PG 中产生“一边有、一边没有”的差异：

- 同一会话显示名分别落在 `sessions.subagent_label`（服务器）与 `sessions.title`（本地）；
- `WORKER_CREATED`、`SESSION_CONTINUED`、`SESSION_REPORTED` 只在一侧写；
- 本地 Worker turn 不写 `web_turns`，服务器写；
- TURN 事件 payload 字段不同（`reasonKind`/`nodeId` 对 `reason`/`lastAssistantMessage`）；
- 本地主会话回执轮缺少 `CHILD_REPORT` 归因与 `assignment_id`；
- 新会话 Assignment 本地 `continue`、服务器 `spawn`。

## 决策

1. **共享状态机放 `core/application.WorkerFlow`（抽象类，模板方法）**，固定顺序与写入：
   - `createWorker`：节点目录预置钩子 → `SessionService.adoptWorker` → 统一 `WORKER_CREATED` payload；
   - `createAssignment`：`AssignmentService.create` → `continue` 时写统一 `SESSION_CONTINUED` payload；
   - `recordTurn`：统一 TURN payload → `session_events` + `web_turns`；
   - `recordReport`：`AssignmentService.appendReport` → 统一 `SESSION_REPORTED` payload → `notifyReportReady` 钩子。
2. **具体实现放 `core/adapters/worker`**：
   - `ServerHostWorkerFlow`：目录预置与报告通知为空操作（服务器 Host 常驻并直接唤醒主会话）；
   - `LocalNodeWorkerFlow`：目录预置走 `NodeDirectoryService.ensureSession`，终态报告入队 `main_wakeups`。
3. **节点特有差异只能通过钩子实现**；shared payload 字段、事件类型、eventId/messageId 规则不得在服务/插件里各拼一套。
4. **会话显示名唯一使用 `sessions.title`**：删除 `subagent_label`；V17 幂等迁移把非空 `subagent_label` 回填到 `title` 后删列。`session_spawn`/本地新建会话的 label 作为初始 `title`；DSH 自动标题只补齐无标题旧会话，不覆盖显式名称；人工重命名走显式 rename。
5. **新会话 Assignment 统一 `mode=spawn`**；续派统一 `mode=continue` 并写 `SESSION_CONTINUED`。
6. **报告与主会话唤醒归因**：主会话回执轮统一由 Host 插件带 `source=CHILD_REPORT`、`assignment_id`、`trigger=CHILD_REPORT`；本地经 `main_wakeups` 拉取时注册 `reportMessages`，与服务器直接唤醒共用同一归因入口。唤醒传输方式（本地持久队列 vs 服务器常驻 Host 直推）属于节点实现差异。

## 后果

- 服务器与本地节点在 PG 中的 Session/Assignment/事件/报告/`web_turns` 结构和语义一致，剩余差异只有节点固有值（`node_id`、本地 `project_dir`、`portal_events` 节点派发审计）与唤醒传输实现。
- `moss-adapter-worker` 成为独立 core 适配器模块；`MossAssembly` 装配两个实现，`MossWebControl` 与 `NodeAssignmentService` 通过 `WorkerFlow` 写入。
