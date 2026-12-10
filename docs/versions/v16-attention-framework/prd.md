# v16 待处理 Inbox 与项目元数据 · 需求

> 状态：需求已确认（2026-12-10，inbox 架构）。
>
> 前置：v14 个人工作台、v15 人创建项目会话已上线（生产 `4ef2a57`）。
>
> 本文取代此前 v16 草案里「`attention_ask` 是核心工具」的表述。待处理是 **inbox 原语**，工具、事件、时间、插件都只是 producer。决策记录见 ADR 0021（技术设计阶段落盘）。

## 用户与场景

**用户**：用项目组织日常工作的公司员工。工作台里启用了任务工具、插件和用户自己接入的工具。

**场景**：打开工作台，待处理里只有真正等他决定的事：审批、子会话的提问、某个插件要他确认的结果。任何工具都可以往这个 inbox 投递；哪类事件默认进来、哪类不进来，由一套默认策略决定，之后可以由他调整。会话每跑完一轮，只在会话行留绿点和最新结果，不自动往 inbox 塞回执。项目只是他给一组工作起的名字、目标和验收标准，没有「进行中 / 等待中 / 已完成」要维护。

**现在用什么替代**：v15 的待处理绑在 `attention_ask` 和 core 的 `deriveWorkerOutcome` 上；人创建的交互会话每轮都派生 REVIEW，停止一次就 BLOCKED + WAITING。项目带 INBOX / ACTIVE / WAITING / DONE 状态，停止后不能新建会话，界面没有恢复入口。

## 范围

### 做

1. **Attention Inbox 原语**
   - 一条事项是一封标准信封：`schemaVersion / producer / kind / title / body / refs / actions / dismissible / dedupeKey / expiresAt / payload`。
   - 内部状态：`OPEN / RESOLVED / CANCELLED / EXPIRED`；只有 OPEN 出现在待处理列表。
   - 状态迁移由事件或时间触发：
     - 事件：producer 或用户 resolve / cancel；项目归档取消该项目的 OPEN 事项。
     - 时间：`expiresAt` 到期置 EXPIRED。
   - 每个状态迁移写审计事件；终态不可逆。
   - 按 Principal 隔离；`refs.taskId` / `refs.sessionId` 必须属于当前 Principal。两者同时给出时，如果会话已经有项目归属，会话必须属于该项目；主会话的 `taskId` 为空，允许作为审批发起会话。
   - `dedupeKey` 在 `(tenant, principal, producer, kind)` 作用域内按 OPEN 去重；重复投递返回同一条事项。
   - DSH 只承载标准插件适配（service / hook / tool），不改 DSH 内核；inbox 的权威状态、策略、状态机和存储都在 Moss Control。

2. **Producer 与工具解绑**
   - inbox 不绑定任何具体工具；任何持有 Host Control token 的调用方都可以走标准 API 投递。
   - agent 不提供通用投递工具；用户必须决定的动作分别由原生提问 hook、`task_spawn` 和工具 / 沙箱审批桥接投递。`attention_ask` 从 agent 工具面移除，也不新增 `attention_emit`。
   - 用户自定义工具 / 插件通过 `moss-attention` 服务插件接入：插件 `inject: ['mossAttention']`，用 `ctx.get('mossAttention').forProducer(...)` 投递，并在加载时 `register` 自己的 `producer` 与 `kind`；不 import 文件、不改全局映射或全局配置。原生 DSH 工具由单独的 `moss-attention-hooks` 适配。
   - 内置 producer：
     - `moss.approval / APPROVAL`：`task_spawn` 在原生审批前投递。
     - `moss.tools / ASK_QUESTION`：原生 `ask_user_question` 的 hook；**默认开启**，用户回答后由工具完成回调置 RESOLVED。
     - `moss.tools / TOOL_APPROVAL`：DSH 原生 `approval/request` 的桥接；工具 / 沙箱审批默认进待处理，原生允许 → RESOLVED，其余 → CANCELLED。
   - 事件 producer：
     - `moss.core.events / TURN_ERROR`：轮次异常事件适配器；**默认关闭**，由策略开启。
     - 轮次正常完成不投递待处理：只写 ResultPack，并在侧栏留绿点；不提供 `TURN_COMPLETED` producer。
     - 项目归档：取消该项目 OPEN 事项，属于内置生命周期规则。
   - 时间 producer：`expiresAt` + 到期任务；本期不做延迟投递和重复提醒。

3. **策略层**
   - 核心默认策略：`moss.approval/APPROVAL` 开、`moss.tools/ASK_QUESTION` 开、`moss.tools/TOOL_APPROVAL` 开、`moss.core.events/TURN_ERROR` 关；未注册的 producer 默认关。
   - 用户插件可以在加载时通过 `register` 声明自己的默认值（如 `defaultEnabled:true`）；注册只插入缺失行，不覆盖 Principal 已经显式改过的策略。其余未声明 / 未注册的 producer 默认关，由 Principal 显式开启。
   - 每个 Principal 可以按 `producer + kind` 开启 / 关闭，并可设置默认 `ttlSeconds`；未配置时用默认策略。
   - 策略通过 API 读写；本期不做策略配置界面。
   - 未开启的 producer 投递返回 403 `E_ATTENTION_POLICY`；事件适配器静默跳过并记日志。

4. **项目是用户元数据**
   - Task 去掉 INBOX / ACTIVE / WAITING / DONE；只保留标题、目标、验收、归档标记。
   - 归档可逆；归档项目隐藏，但会话与结果仍可读；归档时取消名下 OPEN 事项。
   - 新建会话、`task_spawn`、`task_reserve` 只检查未归档。

5. **待处理界面**
   - 仍是单列表：标题、上下文、正文、插件动作、`标记已处理`；计数只含 OPEN。
   - 动作来自事项的 `actions`，没有就按会话 / 项目兜底；`dismissible=false` 时不显示手动关闭。
   - 不按 `kind` 写死 tab、图标或分支；未知 producer / kind 一样渲染。
   - resolve 失败时行内提示，事项保留。

6. **升级清理**
   - 迁移时关闭旧 OPEN 的 REVIEW / BLOCKED（CANCELLED，保留历史并写审计）。
   - 现有 ARCHIVED 项目保持归档；其他项目变成普通项目，不丢数据。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 把 inbox 做成工作流引擎 | 状态只服务「收件箱」；复杂编排会重新制造状态机负担 | 有明确的多步审批 / 编排需求时 |
| 本期做 ACKED / 未读状态 | 先保持四个生命周期状态；未读样式可以后面加 | 需要未读计数或分组时 |
| 延迟投递 / 重复提醒 | 本期只有 `expiresAt` 到期；时间 producer 先做单点 | 有定时提醒需求时 |
| 策略配置界面 | 本期只提供策略 API；默认值已能覆盖审批与澄清 | 用户需要自己改事件开关时 |
| 插件级 token | 本期 producer 是受信代码，共享 Host token；`producer` 只做审计与策略 | 需要第三方插件隔离时 |
| 任意外部 URL 动作 | `actions.target` 只允许站内 `main / session / task` | 有受控外链需求时 |
| 通知渠道（飞书 / 邮件 / 手机） | 待处理是 Web 内 inbox，通知是另一层 | 有跨端提醒需求时 |
| 自动派生每轮验收 / 阻塞 | 回执留在 ResultPack 与绿点；要提醒就由事件 producer + 策略显式开启 | 某人确实想要轮次提醒时 |
| 项目工作流状态 | 项目是 metadata，状态只会增加维护负担 | 需要阶段管理时用标签 |
| 删除历史事项 | 审计保留；只关闭 OPEN 旧派生项 | 不做 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/domain`：`AttentionItem`（信封）、`AttentionState`、`AttentionKinds`、`Task`、删除 `TaskStatus` | 是（领域共享面） | 所有运行时、适配器、工具 |
| `core/application`：改造 `AttentionService`、新增 `AttentionPolicyService`；改 `TaskService` | 是（应用层） | harness、portal、未来渠道 |
| `core/application/port`：`AttentionStore`（信封、状态迁移、到期）、新增 `AttentionPolicyStore`、`TaskStore`（归档过滤） | 是（端口共享面） | 所有持久化实现；改签名前先有 ADR 0021 与技术设计 |
| `core/harness`：`MossWebControl`（attention emit/list/get/transition、策略 API、事件适配器、到期任务、Task 归档）、`MossAssembly` | 是（Control API） | DSH 插件、portal |
| `core/adapters/postgres`：`JdbcAttentionStore`、新增 `JdbcAttentionPolicyStore`、`JdbcTaskStore`、Flyway `V8` | 否（实现） | 所有持久化实现 |
| `web/src/moss-workbench-client/client.js`：待处理页、项目树、项目详情 | 是（用户界面契约） | Web 用户 |
| `web/src/moss-task-tools.mjs`：删除 `attention_ask`；不新增 `attention_emit`；保留 `task_spawn` 的审批投递；`task_*` 工具去 status | 是（插件工具契约） | MainSession、Worker |
| `web/src/moss-attention.mjs`（DSH 服务插件，`ctx.provide('mossAttention')`）、`moss-attention-hooks.mjs`（原生提问适配）、`moss-attention-approvals.mjs`（原生工具 / 沙箱审批适配） | 是（插件契约） | 用户工具、原生工具、审批 |
| `web/src/install-profile.mjs`、`cordis.patch.yml`、Host 插件加载：读取 manifest 并注册 producer | 是（插件安装） | 所有插件 |
| `web/src/moss-runtime-plugin.mjs`：Remote 方法、事件桥 | 是（Host 契约） | 工作台 UI、Control |
| `docs`：ADR 0021、v16 四份文档（PRD / interface / 技术设计 / 测试方案）；v14/v15 保持历史原文，取代关系由 ADR 0021 记录 | 是（文档权威） | 所有人 |
| 测试：`MossWebControlTest`、`AttentionServiceTest`、`StoreContractTest`、`web/test/*` | 否 | CI |

## 多面对应

| 操作 | 界面 | API / 工具 / 其他面 |
|---|---|---|
| 任意工具投递事项 | 待处理页一行 | `POST /moss/web/attention`（标准信封） |
| 用户自定义工具接入 | 待处理页一行 | 插件 `inject: ['mossAttention']` + `register` producer/kind |
| 原生提问 | 待处理页一行，主操作「去回答」 | `ask_user_question` → `moss.tools/ASK_QUESTION`；回答后 hook transition |
| 项目会话审批 | 待处理页一行，主操作「去审批」 | `task_spawn` 投递 `moss.approval/APPROVAL`；原生审批后 transition |
| 工具 / 沙箱审批 | 待处理页一行，主操作「去审批」 | `approval/request` → `moss.tools/TOOL_APPROVAL`；原生允许 / 拒绝后 transition |
| 事件触发 | 异常时待处理页出现 / 不出现 | `moss.core.events/TURN_ERROR`，受策略控制；正常完成只留绿点 |
| 时间触发 | 事项从列表消失 | `expiresAt` → EXPIRED 到期任务 |
| 用户处理 | 标记已处理 | `POST /moss/web/attention/{id}/transition` `{to:"RESOLVED"}` |
| producer 关闭 | 事项消失 | `POST /moss/web/attention/{id}/transition` `{to:"CANCELLED"}` |
| 配置策略 | 本期无界面 | `GET/PUT /moss/web/attention/policies` |
| 项目创建 / 归档 | 项目树、项目详情 | `POST/PATCH /moss/web/tasks`；归档取消 OPEN 事项 |
| 项目内新建会话 | 项目行 `+` | `POST /moss/web/task/session`（只校验未归档） |
| 轮次结束 | 绿点 + 项目详情结果 | `TURN_ENDED` → ResultPack；默认不投递 inbox |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 任意工具用标准信封投递：事项出现在待处理，`producer` / `kind` / `refs` / `actions` 正确回显 | API 契约测试 |
| A2 | 同一 `producer + kind + dedupeKey` 在 OPEN 内重复投递返回同一条；resolved 后可再次投递新事项 | 契约测试 |
| A3 | `transition` 只允许 OPEN → RESOLVED / CANCELLED；目标状态非法返回 400 `E_ATTENTION_STATE`，事项已非 OPEN 返回 409 `E_ATTENTION_TRANSITION`；每次迁移写审计 | 契约测试 + 事件断言 |
| A4 | `expiresAt` 到期后事项变 EXPIRED，从 OPEN 列表消失；到期任务可重复执行且幂等 | 时间/服务测试 |
| A5 | 默认策略：APPROVAL、ASK_QUESTION、TOOL_APPROVAL 可投递；TURN_ERROR 默认不投递 | 策略契约测试 |
| A6 | 正常完成轮次不产生待处理事项；打开 TURN_ERROR 后异常轮次产生一条，关闭后不再产生 | 事件适配器测试 |
| A7 | 审批：task_spawn 投递 APPROVAL；允许 → RESOLVED，拒绝 → CANCELLED，事项从待处理消失 | 契约测试 + 预发用例 |
| A8 | 关掉所有事件 producer 后，人创建会话连续 3 轮完成、主动停止：待处理不增加；ResultPack 仍在 | 契约测试 + 预发用例 |
| A9 | 项目归档：全部 OPEN 事项取消；项目隐藏；会话与结果仍可读；新建会话返回 409 `E_TASK_ARCHIVED` | 契约测试 + 预发用例 |
| A10 | Task API / UI 无工作流状态；`archived` 布尔可逆；PATCH 收到 `status` 返回 400 | API 测试 + UI 单测 |
| A11 | 迁移后旧 OPEN REVIEW / BLOCKED 全部 CANCELLED；历史行与审计保留；待处理无陈旧项 | 迁移测试 + 预发检查 |
| A12 | 前端通用渲染：插件动作、正文、不可手动关闭、未知 kind、处理失败行内提示；无类型 tab、无状态 chip | UI 单测 + 预发手动用例 |
| A13 | `mvn -B -f core/pom.xml verify`、`check_docs.py`、code-audit 通过；无密钥、无跨 Principal 路径 | CI + 代码审查 |
| A14 | 用户插件 `inject: ['mossAttention']`，加载时 `register` producer/kind；工具内通过 service 投递成功；未注册或未启用的 producer 返回 403；不需要修改全局映射或 import 文件 | 插件加载测试 + 契约测试 |
| A15 | 工具 / 沙箱审批进入待处理：原生 `approval/request` 投递 `TOOL_APPROVAL`；允许 → RESOLVED，拒绝 / 取消 / 不可用 → CANCELLED；`task_spawn` 不重复投递 | 插件测试 + 预发用例 |

每条验收在测试方案里至少对应一个用例；A1–A11 必须有自动化或可复现的预发步骤。

## 依赖与前置

- v14 / v15 已上线；Principal 绑定与 Host Control token 沿用。
- 事件来源仍是 `moss-runtime-plugin` 上报的 `TURN_ENDED`；本期只加适配器，不改 DSH 事件格式。
- Flyway 新迁移；旧 `attention_items` 需要加 producer / expires_at / dismissible、把 evidence 重命名为 payload 并放开 kind；旧 `tasks.status` 需要删除。
- 到期任务需要 Host 进程内调度（单 Principal 一个 Host）；不做跨 Principal 扫描。
- 前端与 Control 同版发布；当前没有外部 API 消费者。

## 开放问题（技术设计定案）

- 是否在 v16 增加 ACKED / 未读状态；当前倾向只做四个生命周期状态。
- 策略配置界面是否本期做；当前倾向只提供 API。
- 原生 `subagent` / `subagent_fork` 是否在 v16 重新开放给主会话；当前保持禁用，留待后续交付单元。
- 会话归属（`parentSessionId` / `origin`、分叉继承、额外 root、收件箱移除）移到 [v17](../v17-session-ownership/prd.md)。
- producer 是否本期就给独立 token；当前倾向共享 Host token，`producer` 只做审计与策略。
- `dedupeKey` 是否 OPEN 内唯一；当前倾向是。
- 归档项目时是否取消所有 OPEN 事项；当前倾向是。
- 默认 TTL 是否为空；当前倾向空，只有显式 `expiresAt` 或策略 TTL 才过期。
- `transition` 已不是 OPEN 时返回 409 还是幂等 200；当前倾向 409。
