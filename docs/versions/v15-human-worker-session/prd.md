# v15 人创建项目会话 · 需求

> 状态：需求确认中。
>
> 前置：v14 个人工作台（MainSession / Task / Worker / Attention / ResultPack）；PR #29 已把任务目录统一到 `workspace/tasks/<task>`；[ADR 0019](../../decisions/0019-mimo-anthropic-messages-endpoint.md) 已把 MiMo 切到 Anthropic Messages 端点。决策反转见 [ADR 0020](../../decisions/0020-human-created-project-worker.md)。
>
> 本文的 `workspace/tasks/<task>` 均指 `<principal>/workspace/tasks/<task>`。

## 用户与场景

**用户**：已经在用 Moss Web 工作台的公司员工。他在项目树里看到一个项目，知道这件事接下来要做什么，不希望先回到主会话转述一遍，再等主会话替他拆出一个子会话。

**场景**：早上他打开「Q4 竞品分析」项目，点项目行右侧的 `+`，立刻得到一条属于该项目的空白子会话（标题先显示「新会话」），输入第一句话就能开始工作；DSH 随后按内容自动命名。主会话仍然保留：遇到不知道该怎么拆的事，他也可以回主会话让 Agent 用 `task_spawn` 派活。

**现在用什么替代**：项目行 `+` 只打开主会话（标题「让主会话新建会话」），用户必须在主会话里描述一遍，再由主会话审批、`task_spawn` 创建 Worker。人能建，但要绕一圈，且项目上下文要靠自然语言转述。

## 范围

### 做

1. **项目内直接创建 Worker**
   - 项目行 hover `+` 直接创建一条该项目下的 Worker 会话，不再只跳主会话；主会话入口仍保留在顶部。
   - 不弹表单、不要求名称；新会话标题先显示「新会话」，用户输入第一句话后由 DSH 自动命名（与 DSH 原生新会话一致）。
   - 创建成功后立即打开这条空白会话，并在项目树下出现，归属该项目；创建过程中 `+` 禁用，避免连点重复创建。
   - 创建失败（项目已归档、网络/服务错误）时在项目树附近显示可读原因，不产生半成品会话。

2. **与 `task_spawn` 共用规则**
   - 人创建的会话是 `role=WORKER`、`taskId=<项目>`、`parent_session_id=<当前 MainSession>`，私有 cwd 为 `workspace/tasks/<task>`。
   - 复用 `task_spawn` 的服务端校验：项目必须存在且可写；归档项目拒绝；跨 Principal 拒绝；一个会话只能属于一个项目。
   - 角色边界不变：Worker 不能创建 Worker、不能改项目、不能开 APPROVAL；原始 `subagent` / `subagent_fork` 仍禁用。

3. **人创建不需要二次审批**
   - 人点「创建」就是本人的确认，不再弹 DSH 审批卡；`task_spawn` 的 Agent 审批保持原样。
   - 服务端记录 `actor=HUMAN` 的 `WORKER_CREATED` 审计事件（谁、在哪个项目、创建了哪条会话）；Agent 的 `task_spawn` 继续写 `SPAWN_PROPOSED` / `SPAWN_APPROVED` / `SPAWN_REJECTED`，不新增 actor 字段。

4. **人创建的 Worker 是一等 Worker**
   - 完成后与 `task_spawn` 创建的 Worker 一样参与 ResultPack、REVIEW、BLOCKED 派生（不再限定只有 `task_spawn` 的 Worker 参与）。
   - 可被主会话读取摘要、可被用户继续消息（Resume）、可在「待处理」里处理。
   - 创建时不做命名；标题先是「新会话」，DSH 在第一条用户消息后自动生成标题，后续行为与原生会话一致。

5. **界面**
   - 项目行 `+` 的提示从「让主会话新建会话」改为「新建会话」；主会话入口继续用顶部「主会话」。
   - 项目没有会话时的空态从「让主会话拆一下」改为两个入口：「新建会话」和「回主会话」。
   - 创建失败、项目归档、权限不足都有明确文案。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 允许 Worker 再创建 Worker | 角色边界；Worker 只执行一个任务，防止树无限扩张 | 不做 |
| 改 MainSession 唯一性 | 一个 Principal 一个主会话是 v14 的稳定契约 | 不做 |
| 从全局「新会话」入口直接建无归属会话 | 无项目的 root 会话无法可靠归类，v14 已移除 | 不做 |
| 移动会话到另一个项目 | 另行设计归属变更与审计 | 有明确需求时 |
| 删除/归档会话 | 另行设计生命周期 | 有明确需求时 |
| 迁移已有的旧会话 | 只影响新建路径；旧会话保持原归属 | 不做 |
| 改变文件隔离模型 | 仍是 Principal UID + POSIX，不靠 Tool Guard | 不做 |
| 给人类创建加审批卡 | 人已经是操作者，再审批一次没有意义；审计足够 | 若组织策略要求双人审批再评估 |
| 新增上传文件/选 Agent 模板的表单 | 与 DSH 原生新会话一致，创建即空白会话 | 后续按需求扩展 |

## 拥有面

| 要动的东西 | 是不是共享面 | 谁在用 |
|---|---|---|
| `web/src/moss-workbench-client/client.js`（`+`、创建状态、错误提示） | 否 | Web 用户 |
| `web/src/moss-runtime-plugin.mjs` / Remote 方法（`linkTaskSession`、`discardTaskSession`；`getTask` 的 cwd 覆盖与任务目录注册） | 是（Host 契约） | 工作台 UI、Control |
| `core/harness/.../MossWebControl.java`（创建/清理/审计 API） | 是（Control API） | DSH 插件、portal |
| `core/application`（复用 `SessionService.adoptWorker`；补 label 保留与 `adoptRoot` 不覆盖已链接 Worker 的契约） | 是（应用层） | portal / harness / 未来的渠道 |
| `core/adapters/postgres/.../JdbcSessionStore`、`core/harness/.../memory/InMemorySessionStore`（`adoptRoot` 不覆盖已链接 Worker） | 是（存储实现） | 所有持久化实现 |
| `core/domain`（`SessionEventType.WORKER_CREATED`） | 是（领域共享面） | 所有运行时与适配器 |
| Flyway 迁移 | 不需要（`session_events.type` 只有非空约束） | — |

## 多面对应

| 操作 | 界面 | API / 其他面 |
|---|---|---|
| 在项目内创建 Worker | 项目行 `+` → 直接创建 → 打开空白会话 | `POST /moss/web/task/session` |
| 查看人创建的会话 | 项目树会话行、聊天主区 | Session 读取工具 / Workbench API |
| 继续会话 | 点会话行直接说话 | `POST /moss/web/prompt`（沿用） |
| 主会话派活 | 顶部「主会话」→ 聊天 | `task_spawn` 工具（沿用） |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 在项目 P 点 `+` 立即创建成功；新会话 `role=WORKER`、`taskId=P`、`parentSessionId=当前 MainSession`、标题先为「新会话」，cwd 为 `workspace/tasks/P`，并立即打开为空白会话 | 契约测试 + 预发手动用例 |
| A2 | 归档 / 已完成 / 等待中项目、不存在项目、跨 Principal 创建被拒绝；没有 MAIN 时拒绝且不提供入口；不产生 ledger 归属与项目树行，若 DSH 会话已建则归档或结束 | 服务层测试 + API 测试 |
| A3 | 人创建 Worker 不产生 APPROVAL 待处理；`WORKER_CREATED` 且 actor=HUMAN，含 taskId/sessionId | 测试断言事件；预发看审计 |
| A4 | `task_spawn` 仍创建 Worker、仍走 DSH 审批，`SPAWN_*` 事件保持原样（回归） | v14 既有用例 |
| A5 | 人创建的 Worker 每轮正常完成带最终文本 → 派生 ResultPack + REVIEW；中断/阻塞 → BLOCKED；entry Worker 不派生 | 契约测试覆盖完成与中断两种结束方式 |
| A6 | Worker 调用 `task_spawn` / `task_create` 仍被拒绝 | v14 角色边界用例回归 |
| A7 | 创建请求进行中所有 `+` 禁用，连点不会产生多条会话；项目已归档 / 服务错误时不留下项目树行、不打开半成品会话，已建的 DSH 会话由 discard/归档处理，错误可读 | UI 单测 + 预发手动用例 |
| A8 | 项目树中主会话与 Worker 的入口、状态点、排序不回归 | UI 单测 + 预发手动用例 |
| A9 | 会话 cwd 与 Agent 工作文件落在 `workspace/tasks/<task>`；DSH 会话 JSONL 仍在 `<principal>/sessions`；不写旧 `<principal>/tasks` | 预发主机目录核对 |
| A10 | `mvn verify`、`check_docs.py` 通过；无新增密钥或跨 Principal 路径 | CI + 代码审查 |

## 依赖与前置

- v14 的 MainSession / Task / Worker / Attention / ResultPack 已上线。
- PR #29 的 `workspace/tasks/<task>` 目录对齐已上线。
- DSH 0.2.3-alpha.x 的 session 创建与 subagent 能力不变。
- 创建后是空白会话，不自动发送任何消息。

## 开放问题（已在技术设计定案）

- DSH session 由浏览器调用 `ctx.sessions.create` 创建，Control 只做 link；`session/created` 与 link 的竞态用「`adoptRoot` 不覆盖已链接 Worker」收敛。
- `parent_session_id` 必须是同一 Principal 的未结束 MAIN；没有 MAIN 时不提供创建入口。
- 审计新增 `WORKER_CREATED`（actor=HUMAN），不新建 `SESSION_CREATED_BY_HUMAN`。
- 限流不在 v15 做；靠 `creatingTaskId` 防连点，`creatingTaskId` 是全局单飞锁。
