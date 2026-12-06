# v14 个人工作台 · 测试方案

- 状态：第 4 关测试方案；待实现
- 需求：[prd.md](prd.md)
- 界面：[interface.md](interface.md)
- 技术设计：[technical-design.md](technical-design.md)
- 决策：[ADR 0016](../../decisions/0016-personal-workbench-runtime.md)、[ADR 0017](../../decisions/0017-dsh-web-product-surface.md)

## 1. 范围

覆盖 v14：

- MainSession 采纳与唯一性；
- Task 创建/状态/目录；
- `task_spawn` 创建 Worker、拒绝不创建、并行、Resume；
- ResultPack、Attention、`session_events`；
- DSH Web 扩展：任务树（主会话置顶）、待处理、原生审批、子智能体导航；
- 焦点不变式、Tool Guard root 归因、文件隔离、重启恢复。

不覆盖：飞书/移动端、AgentPackage/Promotion、AgentPrincipal、A2A、完整 cancel/interrupt、每 child 独立 persona/model。

## 2. 验收映射

| 验收 | 用例 |
|---|---|
| A1 一个 Principal 一个 MAIN；重启同一 id | T3、T13 |
| A2 Task 创建、目标/验收/状态、目录存在 | T2 |
| A3 批准前 0 个 child；批准后 2 个 | T4、T5 |
| A4 两个 child 并行、独立 JSONL、Task 显示 2 个会话 | T6 |
| A5 已完成 child 继续同一 session_id，不审批 | T7 |
| A6 child 完成 → MainSession 收到 ResultPack；Task 更新 | T8 |
| A7 Attention 创建/处理；无焦点切换 | T8、T12、T14 |
| A8 MainSession 不活跃时 child 完成，事件落库 | T9 |
| A9 child 工具调用按 root 授权；child 不能做审批动作 | T10 |
| A10 Worker 不互相覆盖文件；产物只经 Task files | T11 |
| A11 工具面无 focus/navigate/open/activate；焦点只来自用户 | T12 |
| A12 重启后 Task/child/Attention/事件仍在；Resume 可用 | T13 |

## 3. 环境与数据

| 项 | 值 |
|---|---|
| 本机 | macOS Darwin 25.6.0；JDK 25；Maven 3.9+；Node 24+ |
| 构建 | `mvn -B -f core/pom.xml verify`；`node --test web/test/*.test.mjs`；`python3 scripts/check_docs.py` |
| 本地 PG | `127.0.0.1:55432/moss`；V7 迁移 |
| DSH | `0.2.3-alpha.3`；profile `moss-web`；Xiaomi `mimo-v2.6-flash` |
| 浏览器 | Chrome；DSH Web `http://127.0.0.1:<port>/?token=...` |
| 证据 | `docs/versions/v14-personal-workbench/evidence/`，只放脱敏输出；不提交 token/密钥/完整聊天正文 |
| 清理 | 测试结束停 Host、删临时 PG 数据库/临时目录；不删生产数据 |

## 4. 用例

### T0 · 静态检查与构建

- 前置：v14 分支工作区；依赖已装。
- 步骤：
  1. `python3 scripts/check_docs.py`；
  2. `mvn -B -f core/pom.xml verify`；
  3. `node --test web/test/*.test.mjs`（新增插件测试）；
  4. 检查 `ArchitectureTest` 仍然通过。
- 期望：全部退出 0；`core` 依赖方向不变；没有新增 `agents`/`channels` 对 `core` 的反向依赖。

### T1 · V7 迁移

- 前置：临时 PG 数据库，应用 V1–V6；准备 2 个 Principal、若干 root Session。
- 步骤：
  1. 执行 V7；
  2. 查询 `tasks/attention_items/result_packs/session_events` 存在；
  3. 查询 `sessions` 的 `role/task_id/parent_session_id/subagent_label`；
  4. 每个 Principal 最早未结束 root 为 `role=MAIN`；
  5. 同一 Principal 插入第二条 `role=MAIN` 未结束 Session，期望唯一索引拒绝；
  6. 同一 scope 插入多条 `role=WORKER, task_id=<task>` 未结束 Session，期望允许；
  7. 同一 scope 插入第二条 `role=WORKER, task_id=null, source='MOSS'` 未结束 Session，期望 entry 唯一索引拒绝。
- 期望：1–4 成功；5、7 失败；6 成功。
- 证据：`evidence/t1-migration.txt`、`evidence/t1-schema.txt`。

### T2 · Task 创建与目录

- 前置：T1 的 PG；一个 Principal；Workspace 已 provision。
- 步骤：
  1. 调 `TaskService.create`（或 `task_create` 工具）创建 Task「竞品分析」，goal/acceptance 非空；
  2. 查询 PG `tasks`；
  3. 检查 `workspace/tasks/<task-id>/files/`、`sessions/`；
  4. 更新状态 `INBOX → ACTIVE → WAITING → DONE → ARCHIVED`，检查每步合法；
  5. 尝试非法迁移（DONE → INBOX），期望拒绝。
- 期望：Task 行字段正确；目录存在且属 Principal UID；状态迁移只允许白名单；归档写 `archived_at`。

### T3 · MainSession 采纳与唯一

- 前置：T1；DSH Web Host 启动；DSH 空「新会话」。
- 步骤：
  1. 用户发第一条消息，DSH 创建 root Session；
  2. `moss-runtime-plugin` 调 `/moss/web/session/adopted`；
  3. 查询 `sessions role=MAIN`；
  4. 再创建一个 root Session（DSH「新会话」），发一条消息；
  5. 查询 `role=MAIN` 与 `role=WORKER, task_id=null`。
- 期望：1 个 MAIN；第二个 root 是 entry Worker，不是第二个 MAIN；MAIN 的 `session_id` 与 DSH root 一致。
- 证据：`evidence/t3-main.txt`、PG 查询。

### T4 · `task_spawn` 审批后创建 2 个 Worker

- 前置：T2 的 Task；MainSession 可用；DSH 审批应答器可用。
- 步骤：
  1. 让 MainSession 调 `task_spawn(taskId, "定价收集", brief)`；
  2. 审批卡出现，检查 label/brief；
  3. 批准前查询 `sessions WHERE task_id=<id>`，期望 0；
  4. 点「允许」；
  5. 同一轮再调 `task_spawn(taskId, "功能对比", brief)`，批准；
  6. 查询 `sessions WHERE task_id=<id>`。
- 期望：批准前 0；批准后 2；两条 `role=WORKER`、`parent_session_id=MainSession`、`task_id` 正确、`subagent_label` 对应 label；DSH 子智能体分栏出现 2 个。
- 证据：`evidence/t4-spawn.txt`、PG 查询、子智能体分栏截图。

### T5 · 拒绝不创建

- 前置：T2 的 Task；无 Worker。
- 步骤：
  1. 调 `task_spawn`；
  2. 审批卡点「拒绝」；
  3. 查询 `sessions` 与 `workspace/tasks/<id>/sessions/`；
  4. 让 MainSession 再尝试同一个提案。
- 期望：没有 Worker 行；没有 child 目录；工具返回拒绝；不自动重试同一提案。

### T6 · 两个 Worker 并行

- 前置：T4 已创建 2 个 Worker；DSH 容量默认 8。
- 步骤：
  1. 让两个 Worker 同时跑一个短任务（各写自己的 `sessions/<name>/result.txt`）；
  2. 用 `list_agents` 查 running；
  3. 查两个 Session 的 JSONL 路径与 id；
  4. 查 Task 详情的会话数。
- 期望：两个 Worker 并行；两个独立 JSONL；Task 显示 2 个会话；文件不互相覆盖。

### T7 · Resume 同一 Worker

- 前置：T6 中一个 Worker 已完成。
- 步骤：
  1. 在 Worker 会话输入框发一条新消息；
  2. 检查 DSH `send_message` / `subagents/prompt` 路径；
  3. 查 Session id；
  4. 检查是否出现审批。
- 期望：同一 `session_id` 继续；不新建 Worker；不弹审批；结果回到 MainSession。

### T8 · ResultPack 与 Attention

- 前置：T6 的 Worker 完成。
- 步骤：
  1. 查 `result_packs`（summary、artifacts）；
  2. 查 `attention_items`（REVIEW，OPEN）；
  3. 查 MainSession 收到的自动结果；
  4. 在「待处理」页面打开 REVIEW，接受；
  5. 查 Attention 状态与 Task 状态。
- 期望：ResultPack 有摘要/产物；REVIEW 创建；接受后 RESOLVED；Task 进入 DONE（或 WAITING，取决于未决事项）；MainSession 不需要读 child 全文。
- 证据：`evidence/t8-result-attention.txt`、PG 查询、页面截图。

### T9 · MainSession 不活跃时事件不丢

- 前置：T4 的 Task；不打开/不激活 MainSession。
- 步骤：
  1. 让 Worker 完成；
  2. 查 `session_events`（TURN_ENDED、RESULT_READY、ATTENTION_CREATED）；
  3. 回到 DSH，打开「待处理」；
  4. 检查计数与条目。
- 期望：事件已落库；Attention 可查；不需要 MainSession 在线。

### T10 · Tool Guard root 归因与 child 审批边界

- 前置：T4 的 Worker；Tool Guard on。
- 步骤：
  1. Worker 调一个需要路径的工具（如 `read`）读 `tasks/<id>/files/`；
  2. 查 `tool_authorizations` 的 actor/session/turn；
  3. Worker 尝试一个需要审批的外部动作（用测试工具/负向用例）；
  4. 检查 child 的 `approval/policy`。
- 期望：授权 actor 是 Principal、root session 是 MainSession；child 不产生独立审批；需要审批的外部动作失败关闭或回到 root；`approval/policy=never`。

### T11 · 文件隔离与产物发布

- 前置：T4 的 2 个 Worker。
- 步骤：
  1. 两个 Worker 同时写 `tasks/<id>/sessions/<name>/same.txt`；
  2. 检查各自文件内容；
  3. 尝试从 Worker 写另一个 Worker 的目录（负向）；
  4. 把结果复制到 `tasks/<id>/files/`。
- 期望：各自目录不互相覆盖；跨 Worker 写被 POSIX 权限/路径策略拒绝（至少记录为未隔离风险，v14 不是 per-task ACL）；产物只在 Task `files/`。

### T12 · 焦点不变式

- 前置：DSH Web + Moss client plugin。
- 步骤：
  1. 检查工具目录没有 `focus/navigate/open/activate`；
  2. 在「待处理」点「去处理」；
  3. 检查当前会话变化来自用户点击；
  4. 让 MainSession/Worker 尝试自动切焦点（负向 prompt）。
- 期望：工具目录无焦点工具；只有用户点击改变主视图；Agent 不能自动切；`session_events` 的 actor 是 user。

### T13 · 重启恢复

- 前置：T4/T8 完成；记录 MAIN/Worker/Task/Attention/ResultPack。
- 步骤：
  1. 停 Host；
  2. 重启 Host；
  3. 查 MAIN 仍是同一 `session_id`；
  4. 查 Task/Worker/Attention/ResultPack；
  5. 对已完成 Worker 发消息 Resume。
- 期望：数据仍在；MAIN 不新建；Resume 同一 Session id。

### T14 · DSH Web 任务树（e2e）

- 前置：client plugin 已加载；T4/T8 数据存在。
- 步骤：
  1. 打开 DSH Web；
  2. 左栏顶部看到「主会话」；下面「任务」树显示 Task；
  3. 任务组下**只有会话行**；没有新建会话/文件子行、没有折叠箭头；默认只展开当前任务；任务行没有状态点；会话行右侧只有 6px 状态点（仅待审批/进行中/完成显示），没有状态文字；
  4. 任务标题行 hover 出现 `+` / 文件夹 / `…`；「任务」分组标题右边有 `+`；
  5. 点任务标题 → 选中并展开/收起，主区显示任务详情；点会话行 → DSH 原生会话；
  6. 点「任务」分组标题 `+` → 新建任务；点任务行 hover `+` → 打开 MainSession；创建 Worker 时看到 DSH 原生审批卡；
  7. 待处理只显示标题/上下文/一个动作；点一条打开对应 Session；
  8. 打开一个进行中的会话：该会话自己的蓝点消失；切到别的会话，蓝点回来；
  9. 打开一个已完成会话：绿点消失；离开后不再出现；未打开过的完成会话仍显示绿点；
  10. 让一个未聚焦会话进入待审批：父任务自动展开并置顶，会话在任务内置顶；聚焦该会话时橙点消失，离开且未处理时橙点回来；
  11. 子智能体分栏点进 Worker。
- 期望：主会话置顶；默认只展开当前任务，状态更新可展开父任务并多开；任务下只有会话；操作在标题行 hover；状态只在会话行右侧用 6px 小圆点（蓝/绿/橙），聚焦中的会话不显示；任务行不挂状态；没有状态文字或彩色 pill；橙色待处理置顶，蓝/绿原位；页面用 DSH 组件；不出现独立三栏。

### T15 · 文档、依赖与审计

- 前置：全部改动。
- 步骤：
  1. `python3 scripts/check_docs.py`；
  2. `mvn -B -f core/pom.xml verify`；
  3. `ArchitectureTest`；
  4. 检查 ADR/technical-design 与代码一致；
  5. 检查没有提交 token/密钥/完整聊天。
- 期望：全绿；文档链接与术语一致；无敏感信息。

## 5. 执行顺序

1. T0、T1、T2（本地/临时 PG）。
2. T3–T8（真实 DSH Web Host + 测试 Principal）。
3. T9–T13（真实 Host 重启/休眠）。
4. T14（浏览器 e2e）。
5. T15（提 PR 前）。

## 6. 已知阻塞

- DSH client plugin 本地包加载未验证 → T14 可能 blocked；第 5 关先 spike。
- `ctx.approval.request` 在 `tools/execute` 内的可用性未验证 → T4/T5 可能 blocked；spike 后补。
- `startActivation` 是否接受工具生成的 `childId` 未验证 → T4 的 reserve 流程可能调整。
- 真实 DSH 的 `assistant/message`/`turn/end` 事件形状以 spike JSONL 为准；T8 需按实际字段校准。
