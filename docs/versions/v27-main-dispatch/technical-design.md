# v27 主会话调度台 · 技术设计

> 状态：第 3 关定稿（2026-12-13）。
>
> 关联：[需求](prd.md)、[界面说明](interface.md)、[ADR 0029](../../decisions/0029-light-projects-and-session-continuation.md)。

## 架构

### 组件与边界

Host 进程里三层，边界不变：

- **DSH Web Host**：stock `sessionController`、会话运行时、事件流。
- **Moss 插件**：`moss-session-tools`（新增）、`moss-task-tools`、`moss-agent-tools`、`moss-role-tools`、`moss-session-prompt`。
- **MossWebControl**：Task / Session / ResultPack / Event 的产品事实与校验；不直接给 DSH 发消息。

插件只通过 Control 的 HTTP 读事实；真正唤醒项目会话仍走 stock `sessionController.prompt`。这样 Control 继续是归属与状态的唯一判定处，DSH 仍是执行面。

```
MAIN
 ├─ session_overview ──> moss-session-tools ──> GET /moss/web/overview
 │                                             ├─ TaskService.list
 │                                             ├─ SessionService.listByTask
 │                                             ├─ ResultPackService.findBySession
 │                                             ├─ WorkbenchEventService.latestOfType(TURN_ENDED)
 │                                             └─ TurnLedger.current
 ├─ session_continue ──> moss-session-tools ──> GET /moss/web/session/{id}/dispatch-context
 │                                        ├──> stock sessionController.prompt
 │                                        └──> POST /moss/web/events（SESSION_CONTINUED）
 └─ session_stop ─────> moss-session-tools ──> stock sessionController.cancel
                                            └─> POST /moss/web/session/{id}/stop（记账）
                                                └─ CLI 拓扑才回退 MossServer.stopSession
```

### 共享面

- **`core/domain/Task`**：字段收敛，签名变化。
- **`core/domain/SessionEventType`**：新增两个事件值。
- **`core/application/port/SessionEventStore`**：只加一个增量方法 `latestOfType`；不新增端口。
- **`core/application/port/KernelPort.stop`**：返回值由 `void` 改为 `boolean`（默认委托 `shutdown` 并返回 true），让 `MossServer.stopSession` 能如实回报是否真有 Runtime 被停止；`core/application/port` 其余不动。
- 不新增表；会话摘要是从现有四张持久化表（Task / Session / ResultPack / SessionEvent）加进程内 `TurnLedger` 派生的读模型。

## 数据模型

### Task

`core/domain/src/main/java/io/github/grandtheory/moss/domain/Task.java`：

```java
public record Task(
        String taskId, String tenantId, String principalId, String workspaceId,
        String title, String description, String instructions,
        String relativePath, Instant createdAt, Instant updatedAt, Instant archivedAt)
```

- `title` 必填；`description` 与 `instructions` 可选，均 ≤8000。
- `goal` / `acceptance` 从记录中移除。

### V10 迁移

`core/adapters/postgres/src/main/resources/db/migration/V10__task_description.sql`：

```sql
ALTER TABLE tasks ADD COLUMN description TEXT;

UPDATE tasks
SET description = NULLIF(
    left(btrim(concat_ws(E'\n\n',
        NULLIF(btrim(goal), ''),
        NULLIF(btrim(acceptance), ''))), 8000),
    '');

ALTER TABLE tasks ADD CONSTRAINT tasks_description_length
    CHECK (description IS NULL OR length(description) <= 8000);
```

- 旧列 `goal` / `acceptance` 保留一个版本；新代码不读不写。
- 已有数据按“目标 + 空行 + 验收”回填；两者都空时 `description` 为 NULL；超过 8000 字符截断，避免旧数据没有长度限制时迁移失败。
- 8000 上限按 Unicode 字符（code point）计算，数据库 `length()` 与 Java 校验一致。
- 回退注意：V10 后新项目的旧列为空，回退旧代码只能看到空目标/验收；列入开放问题 Q4。

### JDBC

`core/adapters/postgres/src/main/java/io/github/grandtheory/moss/adapter/postgres/JdbcTaskStore.java`：

- `COLUMNS` 用 `description` 替换 `goal, acceptance`。
- `create`、`update`、`bind`、`map` 只读写 `description`；旧列不写入。
- 旧数据由 V10 回填，读取不区分新旧。

### TaskService

`core/application/src/main/java/io/github/grandtheory/moss/application/TaskService.java`：

```java
create(Principal principal, Workspace workspace, String title,
       String description, String instructions)
update(String taskId, String title, String description, String instructions)
```

`setArchived` 不变；新增归档前检查由 Control 做。

### 事件

`core/domain/src/main/java/io/github/grandtheory/moss/domain/SessionEventType.java` 增加：

- `SESSION_CONTINUED`
- `SESSION_CONTINUE_REJECTED`

`session_events.type` 是 TEXT，无需迁移。

`core/application/src/main/java/io/github/grandtheory/moss/application/port/SessionEventStore.java` 增加：

```java
Optional<SessionEvent> latestOfType(String sessionId, SessionEventType type);
```

`WorkbenchEventService` 透传；`JdbcSessionEventStore` 用
`WHERE session_id=? AND type=? ORDER BY seq DESC LIMIT 1`；内存实现反向遍历。

事件 payload：

```json
// SESSION_CONTINUED
{"source":"MAIN","actorSessionId":"s_main","targetTaskId":"t_1",
 "targetSessionId":"s_2","requestId":"d_...","basis":"EXPLICIT|STRONG",
 "queued":false,"reason":"官方价格页待补","messagePreview":"这一轮把…"}

// SESSION_CONTINUE_REJECTED
{"source":"MAIN","actorSessionId":"s_main","targetTaskId":"t_1",
 "targetSessionId":"s_2","reason":"user-correction","stopped":true}
```

### 会话摘要（派生）

`GET /moss/web/overview` 不建表，按任务聚合：

```json
{"tasks":[{
  "taskId":"t_1","title":"官网改版调研","descriptionPreview":"收集竞品…",
  "archived":false,"updatedAt":"…",
  "sessions":[{
    "sessionId":"s_2","label":"调研-定价来源","status":"ACTIVE",
    "running":false,"lastActiveAt":"…","routingState":"WAITING_INPUT",
    "latestResult":{"summary":"…","openQuestions":["官方价格页待补"],
                    "nextSteps":["补来源"],"submittedAt":"…"},
    "lastAssistantMessage":"…"
  }]
}]}
```

- 默认隐藏已归档项目；`archived=only|all` 才返回。
- 每项目默认 3 条会话，`sessions` 参数 1–10；运行中的会话优先，再按 `lastActiveAt` 降序。
- `routingState`：`ENDED`（Session 已结束）→ `RUNNING`（`TurnLedger` 有在途）→
  `WAITING_INPUT`（最新结果包 `openQuestions` 非空）→ `COMPLETED`（有结果包）→ `IDLE`。
- `latestResult` 复用 `resultView` 的 summary/openQuestions/nextSteps；数组最多 3/2 条。
- `lastAssistantMessage` 取 `latestOfType(sessionId, TURN_ENDED)` 的 payload，截 200 字；没有则 null。
- `descriptionPreview` 截 200 字。

## 接口

### Control

| 方法 / 路径 | 入参 | 出参 | 错误 |
|---|---|---|---|
| `POST /moss/web/tasks` | `actorSessionId?, title, description?, instructions?` | `taskView` | `E_TITLE_REQUIRED`、`E_TASK_FIELD`、`E_TASK_DESCRIPTION`、`E_TASK_INSTRUCTIONS`、`E_NOT_MAIN_SESSION` |
| `PATCH /moss/web/tasks/{id}` | `actorSessionId?, title?, description?, instructions?, archived?` | `taskView` | 同上、`E_TASK_ARCHIVED`、`E_TASK_BUSY` |
| `GET /moss/web/tasks` | `actorSessionId?, archived?` | `{tasks:[taskListView]}` | `E_ARCHIVED_FILTER`、`E_NOT_MAIN_SESSION` |
| `GET /moss/web/tasks/{id}` | `actorSessionId?` | `taskView + sessions + results` | `E_TASK_NOT_FOUND`、`E_NOT_MAIN_SESSION` |
| `GET /moss/web/overview` | `actorSessionId?, archived?, sessions?` | 上面的摘要结构 | `E_ARCHIVED_FILTER`、`E_OVERVIEW_LIMIT`、`E_NOT_MAIN_SESSION` |
| `GET /moss/web/session/{id}/dispatch-context` | `actorSessionId, taskId?` | `{taskId, taskTitle, sessionId, label, status, running, archived}` | `E_SESSION_NOT_FOUND`、`E_SESSION_UNASSIGNED`、`E_TASK_SESSION_MISMATCH`、`E_TASK_NOT_FOUND`、`E_NOT_MAIN_SESSION`、`E_ACCESS_DENIED` |
| `POST /moss/web/session/{id}/stop` | `actorSessionId, taskId?, stopped?` | `{stopped}` | `E_SESSION_NOT_FOUND`、`E_SESSION_UNASSIGNED`、`E_TASK_SESSION_MISMATCH`、`E_TASK_NOT_FOUND`、`E_TASK_ARCHIVED`、`E_NOT_MAIN_SESSION`、`E_ACCESS_DENIED` |
| `POST /moss/web/events` | 现有；type 可为 `SESSION_CONTINUED` | `{accepted:true}` | 现有 |

要点：

- `taskCreate` / `PATCH` 只接受 `description`；收到 `goal` / `acceptance` 返回 `E_TASK_FIELD`，避免两个事实。
- `taskListView` 返回 `descriptionPreview`，移除完整 `description` 与 `instructions`；`task_get` 返回完整字段。
- `PATCH archived=true` 前检查该 Task 下任一 Session 的 `turnLedger.current(sessionId)`；有在途返回 409 `E_TASK_BUSY`。
- `overview` 与 `dispatch-context` 传入 `actorSessionId` 时都要求它是当前 Principal 的 MAIN；`overview` 省略时按当前身份返回自己范围内的项目，`dispatch-context` 还必须目标 `parentSessionId == actorSessionId`，`taskId` 提供时要求一致。
- `TurnLedger` 与 Tool Guard 解耦：`MossWeb` 总是把 `TurnLedger` 交给 Control；Tool Guard 关闭时只停用工具授权，`running` 与归档守卫仍工作。`turnLedger` 仍可能为空（测试/其它装配），此时 `running` 恒为 false。
- `stop` 先拒绝已归档项目（409 `E_TASK_ARCHIVED`）；校验通过后，请求带布尔 `stopped`（Host 插件已调用 stock `sessionController.cancel`）就按该结果记账；没有该字段时才调 `MossServer.stopSession(sessionId)`（CLI 拓扑）。通过校验的停止尝试都记录 `SESSION_CONTINUE_REJECTED`（`stopped:false` 也记），payload 带 `stopped`；校验本身失败的请求不记账。
- `stopped:true` 时 Control 同时清掉该会话的 `TurnLedger` 在途登记：即使 DSH 的 `turn/ended` 丢失，也不会让会话永久停在 `RUNNING` 并卡住归档。
- `MossServer` 新增 `stopSession(String sessionId)`：委托 `SessionKernelRegistry.stop(sessionId)`；Runtime 不存在时返回 false，不抛给 Control。`KernelPort.stop` 相应改为 `default boolean stop(...)`（默认委托 `shutdown` 并返回 true），DSH 适配器覆写并返回 true。

### 工具

#### `session_overview`（MAIN）

参数：`archived?: 'hide'|'only'|'all'`、`sessions?: 1–10`（每个项目的会话条数，默认 3）。
执行 `GET /moss/web/overview`，原样返回摘要。

#### `session_continue`（MAIN）

参数：

```json
{"taskId":"t_1","sessionId":"s_2",
 "reason":"官方价格页待补",
 "basis":"EXPLICIT|STRONG",
 "message":"这一轮把官方价格页的来源补齐：…",
 "queued":false}
```

- `reason` ≤200，必填；`message` ≤4000；`basis` 枚举；`queued` 默认 false。
- 先 `GET dispatch-context`：归档 → `E_TASK_ARCHIVED`；`ENDED` → `E_SESSION_ENDED`；
  `running && !queued` → `E_SESSION_BUSY`；非直接子级 → `E_ACCESS_DENIED`；
  Control 不可达 → `E_UNAVAILABLE`。
- 调 stock `sessionController.prompt({sessionId, requestId, mode:'queue', content:[{type:'text',
  text:'【来自主会话｜关联：'+reason+'】\n\n'+message}]})`；投递抛错 → `E_MESSAGE_FAILED`。
- 成功后 best-effort 写 `SESSION_CONTINUED`；`eventId = "evt_dispatch_"+requestId`（Control 以
  eventId 幂等，同一 requestId 重发不新增行），失败只记日志。
- 返回 `{requestId, target:{taskId, taskTitle, sessionId, label}, queued}`。

#### `session_stop`（MAIN）

参数：`{taskId, sessionId}`。先 `GET dispatch-context` 校验归属与项目；已归档返回
`E_TASK_ARCHIVED`，已结束只返回 `{stopped:false}`。否则调用 stock
`sessionController.cancel({sessionId})`，再把 `{actorSessionId, taskId, stopped}` 交给
`POST /moss/web/session/{id}/stop` 记账并返回 `{stopped}`。取消抛错（会话已脱离 Host）
时如实记 `stopped:false`。

stock `cancel` 内部固定 `keepInbox: true`（alpha.2 源码实测；alpha.3 由预发确认），只中止
当前 active turn，不撤回已排队的消息；因此 `stopped:true` 表示“当前轮次已请求中止”，
不表示“之后不会再有轮次”。工具说明与 MAIN 提示词都写明这一点。

#### `task_create` / `task_update`

- `task_create`：`{title, description?, instructions?}`；去掉 goal/acceptance。
- `task_update`：`{taskId, title?, description?, instructions?, archived?}`；去掉 goal/acceptance。
- `task_get` / `task_list` 返回新字段。

#### `message_agent` 收窄

`web/src/moss-agent-tools.mjs` 的 `messageAgentTool`：目标 `kind === 'project'` 时直接
`E_USE_SESSION_CONTINUE`，不再走 `sessionController.prompt`；只保留子代理的
`ctx.subagents.sendMessage`。`inject` 去掉不再使用的 `sessionController`。
`list_my_agents` 仍同时列出项目会话与子代理。

#### 角色与 catalog

- `web/src/moss-role-tools.mjs` `MAIN_ONLY` 增加
  `session_overview`、`session_continue`、`session_stop`；WORKER/SUBAGENT/PENDING 的 deny 自动覆盖。
- `core/harness/src/main/resources/tool-catalog.json` 增加三条：
  `session_overview`（READ）、`session_continue`（INTERNAL）、`session_stop`（INTERNAL）。
- 部署侧 Tool Guard 白名单同步加入这三个工具：`application.yml` 的
  `MOSS_PORTAL_TOOL_GUARD_ALLOW` 默认值，以及 `online-deploy.yml` / `staging-deploy.yml`
  的必含工具循环；漏掉会被 Tool Guard 直接 deny。
- `web/src/cordis.patch.yml` 与 `web/src/install-profile.mjs` 注册
  `moss-session-tools`（`./plugins/moss-session-tools/index.mjs`）。
- `ToolCatalogBaselineTest`、`moss-role-tools.test.mjs`、`install-profile.test.mjs` 同步。

### 提示词

`web/src/moss-session-prompt.mjs`：

- `projectLayerText`：
  - 始终写 `- 项目：{title}`；
  - `description` 非空才写 `- 描述：…`；
  - `instructions` 非空才写 `- 项目提示词：…`；
  - 不再用 `未填写` 占位。
- `MAIN_TEXT` 增加判断表：
  - 直接答 / 子代理 / 接续 / 同项目新会话 / 新项目；
  - 接续前先 `session_overview`；只有能说出具体关联且唯一时才直接发；
  - 点名或唯一强关联：`session_continue`，`reason` 写关联，`basis` 用 EXPLICIT/STRONG；
  - 多候选列 2–3 个问；弱关联或没有候选建议新建；
  - 一轮最多一次；不自动续派；
  - 用户说“不是这个”：`session_stop`，记录误派，重新路由。
- `MAIN_TOOLS` 加入三个新工具。
- `WORKER_TEXT` 增加：
  - 以 `【来自主会话` 开头的消息（形如 `【来自主会话｜关联：…】`）不是用户原话；
  - 先判断是否属于本会话；不属于就回复“不属于本会话：…”并停止，不调用任何工具；
  - 与用户直接指令冲突时先问用户。
- `sanitizeTask` / `setTask` 使用 `description`，不再读 `goal` / `acceptance`。

### 界面

`web/src/moss-workbench-client/client.js`：

- `TaskCreateDialog`：状态从 `goal/acceptance/instructions` 改为
  `description/instructions`；提交 `{title, description, instructions}`；描述与提示词各 8000 计数；
  粗指针沿用 v25 的隐藏规则，实际类名为 `.mw-project-instructions-edit` / `.mw-task-instructions-field` / `.mw-task-prompt-section`。
- `TaskDetailPage`：展示/编辑 `description` 与 `instructions`；归档入口桌面为直接按钮、
  移动端为 `…` 菜单，增加非空确认与运行中拒绝；已归档提示条复用现有 `task.archived`。
- 搜索：匹配 `title` + `description`，去掉 goal/acceptance。
- `remote.createTask` / `updateTask`（`web/src/moss-runtime-plugin.mjs`）改为
  `description`；`promptData.setTask` 拿到新字段。
- 工作台不新增调度台页面；进行中沿用现有 `running` 状态。

## 分期

第 5 关按下面顺序实现，每步带测试；v28 不做弱关联自动、per-session trust、聊天卡、完成回呼、并行派发。

1. **领域与存储**：`Task`、`TaskService`、`JdbcTaskStore`、V10、PG 迁移测试（本机无 Docker → CI）。
2. **事件与摘要**：`SessionEventType`、`SessionEventStore.latestOfType`、`WorkbenchEventService`、
   `GET /overview`；内存/JDBC 测试。
3. **Control 写面**：task create/update 字段、归档 running 守卫、`dispatch-context`、`stop`
   （含 Host 插件 `sessionController.cancel` 结果回传与 CLI 回退）；harness 测试。
4. **插件**：`moss-session-tools`、`moss-task-tools` 字段、`moss-agent-tools` 收窄、
   `moss-role-tools`、`tool-catalog.json`、`cordis.patch.yml`、`install-profile.mjs`；插件测试。
5. **提示词与界面**：`moss-session-prompt`、`moss-runtime-plugin`、`client.js`；web 测试与本地走查。
6. **收口**：`check_docs.py`、`mvn verify`、本地 Host/UI 走查、证据文件。

## 开放问题

1. **Q1**：`sessionController.prompt` 的 `mode:'queue'` 在空闲会话上是否立即开始、返回的 requestId 能否区分“已排队/已开始”？
   当前倾向：不区分；插件只把 `queued` 当请求参数记录，实际是否排队以发送前 `running` 为准。
2. **Q2**：`SessionEventStore.latestOfType` 是加在共享端口上的增量方法，还是从 `listAfter` 扫？
   当前倾向：加增量方法（JDBC `ORDER BY seq DESC LIMIT 1`，内存反向遍历），在 ADR 0029 记录。
3. **Q3（已结）**：本地走查发现 `SessionKernelRegistry.stop` 不覆盖 Web Host 的 DSH 会话；改为插件调用 stock
   `sessionController.cancel`，CLI 才回退 registry。Host 里被取消的 turn 以 `aborted(user)` 结束、不写 ResultPack。
4. **Q4**：V10 后回退旧代码，新项目的 `goal`/`acceptance` 为空，是否需要双写一版？
   当前倾向：不双写；回退用前向修复或恢复备份，旧列只为已有数据兜底。
5. **Q5**：`basis` 是模型自报，不能当硬门槛；是否只用于审计？
   当前倾向：只用于审计与指标，真正的门槛是 `reason` + 唯一候选。
6. **Q6**：归档时 `running` 只看当前 Host 的 `TurnLedger`，Host 重启后没有在途记录。
   当前倾向：接受；与 v14 的进程内 TurnLedger 一致，不新增持久化。
