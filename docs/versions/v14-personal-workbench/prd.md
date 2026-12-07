# v14 个人工作台 · 需求

> 状态：已实现（v14，本地验证）；审计纠偏见 [ADR 0018](../../decisions/0018-v14-audit-corrections.md)。
>
> 前置：v13 契约（ADR 0013–0015）与产品模型（[`product-architecture.html`](../v13-agent-first/product-architecture.html)）；DSH subagent spike 已通过（[`spike-subagent.md`](spike-subagent.md)）。

## 用户与场景

**用户**：已经在用 Moss Web 工作台的公司员工。现在他打开工作台，只有一个聊天会话；所有事情都挤在这一个会话里，长任务一多就找不到上下文。

**场景**：早上他有三件事——竞品分析、报销、招聘 JD。他希望：

- 一句话交给主会话，由主会话判断是直接回答还是立项；
- 每件事有自己的项目、目标和产物，不互相污染；
- 主会话能派多个子会话并行做，创建子会话前问他一句；
- 他能点进任何一个子会话，直接说话、改方向、看产物；
- 子会话完成或需要他决定时，他能在一个「待处理」的地方处理，而不是被通知洪水淹没；
- 他不希望 Agent 自己切换他的界面焦点。

**现在用什么替代**：一个 DSH Web 单会话 + 手工在聊天里分主题；长任务靠用户自己记住上下文；没有项目、没有子会话编排、没有待处理队列。

## 范围

### 做

1. **MainSession**
   - 一个 HumanPrincipal 一个 MainSession；
   - 固定 root Session，不因新建项目而结束；
   - 用户可以在 Web 里直接和它说话；
   - 它能看见该 Principal 下的 Task 和 child Session 摘要，不读全部 transcript。
   - 工具面：`task_create`、`task_update`、`task_spawn`，以及只读的 `task_list`、`task_get`、`result_get`、`attention_list`；其中 `task_list` / `task_get` / `result_get` / `attention_list` 不替用户做决定。
   - 角色边界由服务端强制：写工具（`task_create` / `task_update` 等）带 `actorSessionId` 时必须是 MainSession，APPROVAL 待处理也只能由 MainSession 创建；Worker 不能开审批项或改项目。
   - Worker 除自己的执行工具外，可用 `result_submit` 提交结构化结果、`attention_ask` 提出澄清。

2. **Task（界面称「项目」）**
   - 创建、命名、目标、验收、状态（inbox / active / waiting / done / archived）；
   - 一个 Task 对应 `workspace/tasks/<task-id>/`；
   - Task 是归类单位，**不是执行单元**；没有 TaskStep / TaskRun；
   - 用户可见文案统一用「项目」，领域模型 / API / 数据库仍用 `Task`，避免与 DSH「自动化任务」冲突。

3. **Child Session**
   - 由 MainSession 通过 `task_spawn` 创建（底层走 DSH subagent runtime）；原始 `subagent` / `subagent_fork` 禁用；
   - 每个 child 属于恰好一个 Task，带 `parent_session_id`；
   - child 有独立 Session、独立 JSONL、独立工作区；
   - child 完成后结果自动回到 MainSession；
   - 用户可以点进 child，直接发消息；已完成 child 可以继续（Resume）。

4. **创建审批**
   - 项目行 `+` 不再直接建会话；它打开 MainSession（标题「让主会话新建会话」），只有 MainSession 的 `task_spawn` 能创建 Worker；
   - 原始 `subagent` / `subagent_fork` 禁用；旧 `/moss/web/task/session` 与 Remote `linkTaskSession` 已移除；
   - `task_spawn` 先为父 MainSession 开一条 APPROVAL 待处理，再请求 DSH 原生审批；brief 就是审批内容；
   - 审批结果回来后，APPROVAL 待处理置为 RESOLVED（允许）或 CANCELLED（拒绝 / 不可用）；
   - Tool Guard 记录 `task_spawn` 的授权与审计；
   - 用户批准前不创建 child；批准后才创建；
   - Resume 不需要审批。

5. **ResultPack**
   - 只有 `task_spawn` 创建、且正常完成并带最终文本的 Worker 才派生 ResultPack：结论、产物、证据、待决问题、建议下一步；
   - 自动派生把最后一条 assistant 文本截断到 `RESULT_SUMMARY_MAX_CHARS`（2000）字符，产物扫描 `workspace/tasks/<task-id>/files/`（最多 `RESULT_ARTIFACT_MAX` = 50 个相对路径）；扫描为空时保留 Worker 已通过 `result_submit` 提交的 artifacts，扫描非空才用扫描结果；
   - Worker 也可主动 `result_submit` 设置结论 / 产物 / 证据 / 待决问题 / 下一步；自动派生保留已有结构化字段；
   - 正常完成 → REVIEW「等待验收」；中断 / 超额 / 阻塞 / 异常 → BLOCKED，不写也不覆盖 ResultPack；
   - MainSession 读取 ResultPack 摘要，用 `task_update` 更新 Task，不读 child 全文；
   - child 的最终答案写入自己的 JSONL；产品层保存结构化摘要。

6. **Attention（最小）**
   - 记录 approval / clarification / review / blocked 四类；
   - APPROVAL 由 `task_spawn` 为父 MainSession 创建；CLARIFICATION 由 Worker 的 `attention_ask` 为当前会话创建；
   - REVIEW 在正常完成时派生；BLOCKED 在中断 / 超额 / 阻塞 / 异常结束或完成但无最终文本时派生；
   - 只有 `task_spawn` 创建、`subagent_label` 非空的 Worker 参与派生；手动关联的普通会话不派生 ResultPack / REVIEW / BLOCKED；
   - REVIEW 置 RESOLVED、该 Task 有 Worker Session（`hasWorkers`）且没有其他 OPEN 项（APPROVAL 除外）时，Task 置 DONE；REVIEW 本身不把 Task 置 WAITING；
   - BLOCKED 在 Task 为 ACTIVE 时置 WAITING；
   - 用户可以在「待处理」里看到、处理；
   - **不做焦点切换**：Agent 不打开、不激活、不跳转任何会话；所有跳转由用户点击。

7. **事件持久化**
   - `session_events` append-only；
   - 事件覆盖 `TURN_STARTED` / `TURN_ENDED`、`SESSION_ADOPTED` / `SESSION_ENDED`、`SPAWN_PROPOSED` / `SPAWN_APPROVED` / `SPAWN_REJECTED`、`TASK_CREATED` / `TASK_UPDATED`、`ATTENTION_CREATED` / `ATTENTION_RESOLVED`、`RESULT_READY`；
   - Task 级事件用 `task-<taskId>` 作为 `session_id`；既无 Task 又无 Session 的 Attention 事件用 `principal-<principalId>`（该列仍 NOT NULL，不改 schema）；
   - 已有去重待处理项命中时不再重复写 `ATTENTION_CREATED`；
   - MainSession 不活跃时事件不丢；用户回来时对账。

8. **Web 工作台（基于 DSH Web 扩展）**
   - 不做独立三栏产品壳；DSH Web 的聊天、会话列表、子智能体、会话面板、输入框全部保留；
   - 顶部品牌行是 Moss 品牌；下方「主会话」按钮是主会话入口，一个；
   - 左栏「工作区」改为「项目」树：项目组下只挂会话；项目行 hover 有 `+`（打开主会话让其新建会话）、文件夹图标（打开项目详情，不直接打开文件）和 `…`（归档 / 取消归档）；默认只展开当前项目，点项目行展开/收起；
   - 新建项目用「项目」分组标题右边的 `+`，打开「项目名称 / 目标 / 验收标准」对话框；不做顶部整行「新建项目」按钮，不做重命名 / 复制目录；
   - 左栏支持搜索项目与会话、按项目 / 单列表分组、按创建顺序 / 最近更新 / 名称排序；默认创建顺序；
   - 状态更新时展开父项目，可同时展开多个；用户手动收起后轮询不强行展开；只在会话行右侧用 6px、带 `title` / `aria-label` 的状态点（蓝=进行中、绿=完成未读、橙=待审批），其他会话不加点；聚焦中的会话不显示点；
   - 橙色待处理置顶（父项目置顶 + 会话在项目内置顶）；蓝/绿原位，不重排；项目行不挂状态，不显示状态文字；
   - 未归类 entry Worker 放「收件箱」组；
   - 左栏「待处理」入口，带数字角标：审批 / 澄清 / 验收 / 阻塞；每行一个按类型的主操作（去审批 / 去验收 / 去回答 / 查看原因），APPROVAL 不显示次要「标记已处理」，其他类型保留；
   - 加载失败显示「无法加载项目。你的登录仍然有效。」/「无法加载待处理。你的登录仍然有效。」和「重试」；
   - 项目详情提供归档、会话行「打开」、结果卡片展示产物；
   - 创建 child 用 DSH 原生审批卡；child 继续用 DSH「子智能体」分栏和面包屑；
   - 验收面 = DSH 原界面 + 项目树 / 待处理 + 原生审批，必须能走通 Task → child Session → ResultPack → Attention。

9. **文件布局**
   - Task 存储：`workspace/tasks/<task-id>/files/`（输入 / 产物）；
   - child 私有工作区：`workspace/tasks/<task-id>/sessions/<child-name>/`，可写；
   - 产物通过 Worker 的 `result_submit` 声明，或写入 Task `files/` 后被 ResultPack 扫描；v14 没有自动发布步骤。
   - DSH JSONL 仍在 DSH `sessions/` 根；产品树按 Task 分组，不物理搬 JSONL。

10. **安全边界**
    - child 的工具调用仍按 root 授权（沿用现有 Tool Guard 归因）；
    - child 的 `approval/policy=never`；外部动作审批不在 v14 范围，Tool Guard `ask` 失败关闭并表现为 BLOCKED，不做「root 审批后执行」；
    - 文件隔离仍由每 Principal UID + POSIX 权限负责；项目目录（`workspace/tasks/<id>/`）不是安全边界；
    - Worker 不变量：`role=WORKER` 有 entry 形态（`task_id` / `parent_session_id` 为 null）和 task-worker 形态（两者非 null）；
    - 不新增 Principal，不新增第二套 Session。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 飞书 / PWA 入口 | v14 先把 Web 工作台跑通；渠道适配会引入身份、去重、卡片协议 | v14.2 / v15 |
| AgentPackage / Promotion / Share | 这是 v13 已定契约、v15 的交付 | v15 |
| AgentPrincipal / 共享 Agent / 外部客户 | v14 只做个人工作台 | v15+ |
| A2A / Agent 网络 | 没有共享 Agent 就没有网络 | v16+ |
| TaskStep / TaskRun / 工作流引擎 | Task 只是文件夹；引入步骤会把产品变成工作流引擎 | 不做 |
| 项目管理系统（看板、冲刺、成员、甘特） | 个人工作台不需要 | 不做 |
| 多 Agent 组织架构 / 团队 | v14 只有一个人、一个 MainSession | 后续按需求 |
| 外部副作用审批通道 | 发邮件、报销、发布、付款的审批不在 v14 范围；Tool Guard `ask` 失败关闭 | v15+ |
| Agent 切焦点 / 自动打开会话 | 焦点归用户；任何 Agent 焦点工具都是 bug | 不做 |
| 每 child 独立 persona / model | 一个 Host 一个 DSH patch；per-session 配置成本高 | v15+ |
| 完整 cancel / interrupt_agent | dsh-base 默认关闭 interrupt；v14 先做停止当前轮 | 打开 patch 后 |
| 飞书审批卡 / 移动端通知 | 先 Web 内「待处理」 | v14.2+ |
| 独立三栏工作台 / 自绘聊天 | DSH Web 已是成熟工作台；重画会制造第二套交互和视觉 | 不做 |
| 自动归类 / 主动建议 | 先人工确认；主动策略后续 | v15+ |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/domain`：Session 角色/Task/Attention 值对象 | **是** | 所有入口、ArchitectureTest |
| `core/application/port`：Session/Task/Attention/Event 端口 | **是** | adapters、harness、portal |
| `core/application`：TaskService、SessionService、AttentionService、ResultPackService | 否（新增） | harness/portal |
| `core/adapters/postgres`：迁移 `tasks` / `sessions` 角色 / `attention_items` / `session_events` | **是**（schema） | 所有持久化入口 |
| `core/adapters/dsh`：child session 采纳、patch/能力 | 否 | harness |
| `web/src/moss-runtime-plugin.mjs`：root 采纳、事件上报、Remote 适配 | **是**（Host 插件） | 所有 Web Host |
| `web/src/moss-tool-guard.mjs`：工具授权/审计；禁用原始 subagent | **是**（工具执行面） | 所有 Web Host |
| `web/src/moss-task-tools.mjs`：9 个工作台工具（写、只读、结果/澄清） | 否（新增） | Web Host |
| `web/src/moss-workbench-client/`：项目树 / 待处理 | 否（新增） | Web 用户 |
| `core/portal`：产品 API | 否（产品壳） | Web 用户 |
| `docs/versions/v14-personal-workbench/` | 否 | 交付文档 |

## 多面对应

| 操作 | 界面 | API / 其他面 |
|---|---|---|
| 建 Task | 主会话一句话 / 左栏「项目」分组标题 `+` | 主会话 `task_create`；界面 `mossWorkbench.createTask` → `POST /moss/web/tasks` |
| 看 Task 列表 | 左栏「项目」树 | `mossWorkbench.getWorkbench` → `GET /moss/web/tasks` |
| 从项目行派活 | 项目行 `+`（「让主会话新建会话」） | 打开 MainSession，不直接建会话；旧 `linkTaskSession` 已移除 |
| 提议创建 child | `task_spawn` 开 APPROVAL 待处理并触发 DSH 原生审批 | `POST /moss/web/attention`；`POST /moss/web/task/reserve` |
| 批准创建 child | DSH 审批卡「允许」 | DSH `ctx.approval`；批准后 `POST /moss/web/task/spawned` |
| 进入 child 会话 | 项目树会话行 / DSH「子智能体」分栏 | `ctx.uiWorkspace.openSession` |
| 继续 child | DSH 会话输入框 | DSH `send_message` / `subagents/prompt` |
| 看结果 | 项目详情 / ResultPack | `GET /moss/web/results/{sessionId}` |
| 提交结果 | Worker `result_submit` | `POST /moss/web/results` |
| 处理待处理 | 左栏「待处理」 | `mossWorkbench.getWorkbench` → `GET /moss/web/attention` |
| 停止当前轮 | DSH 会话 Stop | DSH 原生 Stop |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 一个 HumanPrincipal 只有一个未结束 MainSession；重启后仍是同一个 | 查询 `sessions role=MAIN` 唯一；重启后 session_id 不变 |
| A2 | 能创建 Task；Task 有标题/目标/验收字段（目标、验收可为空）与状态；目录 `workspace/tasks/<id>/` 存在 | API + 文件系统检查 |
| A3 | 主会话提议创建 2 个 child 时，批准前 child 数为 0；批准后为 2 | 事件/DB 计数；批准前后各查一次 |
| A4 | 2 个 child 并行运行；各自有独立 Session/JSONL；Task 显示 2 个会话 | `list_agents` + DB + 文件系统 |
| A5 | 用户进入已完成 child 发消息，child 继续同一 session_id；不需要审批 | API 调用 + session log |
| A6 | 正常完成且有最终文本的 Worker 产生 ResultPack；MainSession 收到摘要；Task 状态按规则变化；ResultPack 含结论/产物/证据/待决/下一步（自动派生只填摘要/产物，其余保留 `result_submit` 值） | ResultPack JSON + Task 查询 |
| A7 | 需要审批/澄清/验收/阻塞时产生 AttentionItem；用户处理后状态变化；**没有焦点切换** | Attention API + UI 事件日志；焦点 actor=user |
| A8 | MainSession 不活跃时 child 完成，事件落库；用户回来能看到 | 关闭/不打开 MainSession，完成后查 `session_events`/Attention |
| A9 | child 工具调用按 root 授权；外部动作审批不在 v14 范围，Tool Guard `ask` 失败关闭并表现为 BLOCKED；不声称「root 审批后执行」 | Tool Guard 审计 + 负向用例 |
| A10 | 不同 Principal 的文件不能互相覆盖；项目目录不是安全边界；自动结果包只从 Task `files/` 扫描产物 | 文件权限/内容检查；并发写测试 |
| A11 | Agent 工具面没有 `focus/navigate/open/activate`；焦点变化只来自用户输入 | 静态工具目录检查 + UI 事件 actor |
| A12 | 重启后 Task/child/Attention/事件仍在；Resume 可用 | 重启 + 查询 + 继续会话 |

## 依赖与前置

- v13 PR #24（契约与产品模型）先合并，或 v14 明确基于 `feat/v13-agent-first`；
- DSH `0.2.3-alpha.3`；subagent spike 已验证创建/继续/结果/双向消息/容量；
- Web 入口已有 GT OIDC、Portal、HostManager、Proxy；
- Tool Guard 已有授权/审计；v14 的创建同意由 `task_spawn` 调 DSH 原生 `ctx.approval`，不依赖外部 `ApprovalPort`；
- 生产环境需要 per-Principal UID 隔离（v12 已上线）。

## 已收敛（技术设计）

- child 与 Task 的关联：`task_spawn` 预留 ledger 时写入 `task_id` / `parent_session_id` / `subagent_label`；不靠 label 前缀。
- ResultPack：自动派生读 child 最后一条 assistant message，截断到 `RESULT_SUMMARY_MAX_CHARS`；Worker 也可用 `result_submit` 收口。非正常完成不写结果包。
- Attention：落 PG 表，保证 MainSession 不活跃不丢；创建 / 解决写 `session_events`。
- DSH 客户端插件：`sidebar.workspaces` 渲染项目树，`sidebar.brand.mark` / `sidebar.brand.name` 只做品牌，`sidebar.session.action` 渲染「主会话」按钮；「待处理」是 `sidebar.panellist` 的 `moss-attention` 页面。用 `ui-primitives` 保持原生视觉；会话导航用 `ctx.uiWorkspace.openSession`。
- `task_spawn` 审批：在工具内调 DSH 原生审批；Tool Guard 仍负责授权 / 审计；外部动作审批不在 v14 范围。
