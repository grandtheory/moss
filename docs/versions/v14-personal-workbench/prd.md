# v14 个人工作台 · 需求

> 状态：第 1 关需求稿；待所有者 C1 确认。
>
> 前置：v13 契约（ADR 0013–0015）与产品模型（[`product-architecture.html`](../v13-agent-first/product-architecture.html)）；DSH subagent spike 已通过（[`spike-subagent.md`](spike-subagent.md)）。

## 用户与场景

**用户**：已经在用 Moss Web 工作台的公司员工。现在他打开工作台，只有一个聊天会话；所有事情都挤在这一个会话里，长任务一多就找不到上下文。

**场景**：早上他有三件事——竞品分析、报销、招聘 JD。他希望：

- 一句话交给主会话，由主会话判断是直接回答还是立项；
- 每件事有自己的任务、目标和产物，不互相污染；
- 主会话能派多个子会话并行做，创建子会话前问他一句；
- 他能点进任何一个子会话，直接说话、改方向、看产物；
- 子会话完成或需要他决定时，他能在一个「待处理」的地方处理，而不是被通知洪水淹没；
- 他不希望 Agent 自己切换他的界面焦点。

**现在用什么替代**：一个 DSH Web 单会话 + 手工在聊天里分主题；长任务靠用户自己记住上下文；没有任务、没有子会话编排、没有待处理队列。

## 范围

### 做

1. **MainSession**
   - 一个 HumanPrincipal 一个 MainSession；
   - 固定 root Session，不因新建任务而结束；
   - 用户可以在 Web 里直接和它说话；
   - 它能看见该 Principal 下的 Task 和 child Session 摘要，不读全部 transcript。

2. **Task（界面称「项目」）**
   - 创建、命名、目标、验收、状态（inbox / active / waiting / done / archived）；
   - 一个 Task 对应 `workspace/tasks/<task-id>/`；
   - Task 是归类单位，**不是执行单元**；没有 TaskStep / TaskRun；
   - 用户可见文案统一用「项目」，领域模型 / API / 数据库仍用 `Task`，避免与 DSH「自动化任务」冲突。

3. **Child Session**
   - 由 MainSession 通过 DSH `subagent` / `subagent_fork` 创建；
   - 每个 child 属于恰好一个 Task，带 `parent_session_id`；
   - child 有独立 Session、独立 JSONL、独立工作区；
   - child 完成后结果自动回到 MainSession；
   - 用户可以点进 child，直接发消息；已完成 child 可以继续（Resume）。

4. **创建审批**
   - MainSession 只通过 `task_spawn` 创建 child；原始 `subagent` / `subagent_fork` 禁用；
   - `task_spawn` 先请求 DSH 原生审批（允许 / 拒绝），brief 就是审批内容；
   - Tool Guard 记录 `task_spawn` 的授权与审计；
   - 用户批准前不创建 child；批准后才创建；
   - Resume 不需要审批。

5. **ResultPack**
   - 每个 child 结束时产生：一句话结论、产物、证据、待决问题、建议下一步；
   - MainSession 读取 ResultPack，更新 Task，不读 child 全文；
   - child 的最终答案写入自己的 JSONL；产品层保存结构化摘要。

6. **Attention（最小）**
   - 记录 approval / clarification / review / blocked 四类；
   - 用户可以在「待处理」里看到、处理；
   - **不做焦点切换**：Agent 不打开、不激活、不跳转任何会话；所有跳转由用户点击。

7. **事件持久化**
   - `session_events` append-only；
   - child 开始/完成/失败、Task 状态变化、Attention 创建/解决都落库；
   - MainSession 不活跃时事件不丢；用户回来时对账。

8. **Web 工作台（基于 DSH Web 扩展）**
   - 不做独立三栏产品壳；DSH Web 的聊天、会话列表、子智能体、会话面板、输入框全部保留；
   - 顶部品牌行是 Moss 品牌；下方「主会话」按钮是主会话入口，一个；
   - 左栏「工作区」改为「项目」树：项目组下只挂会话；新建会话 / 文件收在项目标题行 hover；默认只展开当前项目，点项目行展开/收起；
   - 状态更新时展开父任务，可同时展开多个；只在会话行右侧用 6px 状态点（蓝=进行中、绿=完成未读、橙=待审批），其他会话不加点；聚焦中的会话不显示点；
   - 橙色待处理置顶（父项目置顶 + 会话在项目内置顶）；蓝/绿原位，不重排；项目行不挂状态，不显示状态文字；
   - 左栏「待处理」入口，带数字角标：审批 / 澄清 / 验收 / 阻塞；
   - 创建 child 用 DSH 原生审批卡；child 继续用 DSH「子智能体」分栏和面包屑；
   - 验收面 = DSH 原界面 + 项目树 / 待处理 + 原生审批，必须能走通 Task → child Session → ResultPack → Attention。

9. **文件布局**
   - Task 存储：`workspace/tasks/<task-id>/files/`（输入 / 产物）；
   - child 私有工作区：`workspace/tasks/<task-id>/sessions/<child-name>/`，可写；
   - child 完成时只把选中的产物发布到 Task `files/`。
   - DSH JSONL 仍在 DSH `sessions/` 根；产品树按 Task 分组，不物理搬 JSONL。

10. **安全边界**
    - child 的工具调用仍按 root 授权（沿用现有 Tool Guard 归因）；
    - child 的 `approval/policy=never`；需要审批的外部动作只能回到 MainSession/root；
    - 文件隔离仍由每 Principal UID + POSIX 权限负责；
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
| 无审批的外部副作用 | 发邮件、报销、发布、付款必须绑定动作审批 | 不做 |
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
| `core/application`：TaskService、SessionOrchestrator、AttentionService | 否（新增） | harness/portal |
| `core/adapters/postgres`：迁移 `tasks` / `sessions` 角色 / `attention_items` / `session_events` | **是**（schema） | 所有持久化入口 |
| `core/adapters/dsh`：child session 采纳、patch/能力 | 否 | harness |
| `web/src/moss-runtime-plugin.mjs`：root 采纳、事件上报、Remote 适配 | **是**（Host 插件） | 所有 Web Host |
| `web/src/moss-tool-guard.mjs`：工具授权/审计；禁用原始 subagent | **是**（工具执行面） | 所有 Web Host |
| `web/src/moss-task-tools.mjs`：task_create / task_update / task_spawn | 否（新增） | Web Host |
| `web/moss-workbench-client/`：项目树 / 待处理 | 否（新增） | Web 用户 |
| `core/portal`：产品 API | 否（产品壳） | Web 用户 |
| `docs/versions/v14-personal-workbench/` | 否 | 交付文档 |

## 多面对应

| 操作 | 界面 | API / 其他面 |
|---|---|---|
| 建 Task | 主会话一句话 / 左栏「项目」分组标题 `+` | `task_create` → `POST /moss/web/tasks` |
| 看 Task 列表 | 左栏「项目」树 | `mossWorkbench.getWorkbench` → `GET /moss/web/tasks` |
| 提议创建 child | `task_spawn` 触发 DSH 原生审批 | `POST /moss/web/task/reserve` |
| 批准创建 child | DSH 审批卡「允许」 | DSH `ctx.approval`；批准后 `POST /moss/web/task/spawned` |
| 进入 child 会话 | 项目树会话行 / DSH「子智能体」分栏 | `ctx.uiWorkspace.openSession` |
| 继续 child | DSH 会话输入框 | DSH `send_message` / `subagents/prompt` |
| 看结果 | 项目详情 / ResultPack | `GET /moss/web/results/{sessionId}` |
| 处理待处理 | 左栏「待处理」 | `mossWorkbench.getWorkbench` → `GET /moss/web/attention` |
| 停止当前轮 | DSH 会话 Stop | DSH 原生 Stop |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 一个 HumanPrincipal 只有一个未结束 MainSession；重启后仍是同一个 | 查询 `sessions role=MAIN` 唯一；重启后 session_id 不变 |
| A2 | 能创建 Task；Task 有目标/验收/状态；目录 `workspace/tasks/<id>/` 存在 | API + 文件系统检查 |
| A3 | 主会话提议创建 2 个 child 时，批准前 child 数为 0；批准后为 2 | 事件/DB 计数；批准前后各查一次 |
| A4 | 2 个 child 并行运行；各自有独立 Session/JSONL；Task 显示 2 个会话 | `list_agents` + DB + 文件系统 |
| A5 | 用户进入已完成 child 发消息，child 继续同一 session_id；不需要审批 | API 调用 + session log |
| A6 | child 完成后 MainSession 收到 ResultPack；Task 状态更新；摘要含结论/产物/证据/待决/下一步 | ResultPack JSON + Task 查询 |
| A7 | 需要审批/澄清/验收时产生 AttentionItem；用户处理后状态变化；**没有焦点切换** | Attention API + UI 事件日志；焦点 actor=user |
| A8 | MainSession 不活跃时 child 完成，事件落库；用户回来能看到 | 关闭/不打开 MainSession，完成后查 `session_events`/Attention |
| A9 | child 工具调用按 root 授权；child 不能执行需要审批的外部动作；root 审批后可执行 | Tool Guard 审计 + 负向用例 |
| A10 | A1/A2 不能互相覆盖文件；产物只通过 Task `files/` 发布 | 文件权限/内容检查；并发写测试 |
| A11 | Agent 工具面没有 `focus/navigate/open/activate`；焦点变化只来自用户输入 | 静态工具目录检查 + UI 事件 actor |
| A12 | 重启后 Task/child/Attention/事件仍在；Resume 可用 | 重启 + 查询 + 继续会话 |

## 依赖与前置

- v13 PR #24（契约与产品模型）先合并，或 v14 明确基于 `feat/v13-agent-first`；
- DSH `0.2.3-alpha.3`；subagent spike 已验证创建/继续/结果/双向消息/容量；
- Web 入口已有 GT OIDC、Portal、HostManager、Proxy；
- Tool Guard 已有授权/审计；审批通道需接真实 `ApprovalPort`；
- 生产环境需要 per-Principal UID 隔离（v12 已上线）。

## 开放问题（进技术设计）

- child 与 Task 的关联：`subagent/descriptor.label` 前缀、spawn proposal id、还是产品层 spawn ticket？
- ResultPack：由 child 最后一条 assistant message + 产品摘要生成；是否需要 child 按固定 schema 收口？
- Attention：v14 是派生视图还是 PG 表？建议 PG 表，保证 MainSession 不活跃不丢。
- DSH 客户端插件形态：接管 `sidebar.workspaces` 渲染项目树，`sidebar.brand.mark` / `sidebar.brand.name` 只做品牌，`sidebar.session.action` 渲染「主会话」按钮；`待处理` 是 `sidebar.panellist` 页面。用 `ui-primitives` 保持原生视觉；会话导航用 `ctx.uiWorkspace.openSession`。进技术设计验证加载方式与权限。
- `subagent` 审批：Tool Guard `ASK` 如何接到 DSH Web Host 的原生审批通道；`ApprovalPort` 当前是 NOOP，需要真实实现。
