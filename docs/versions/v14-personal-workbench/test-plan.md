# v14 个人工作台 · 测试方案

- 状态：已实现（v14，本地验证）；审计纠偏见 [ADR 0018](../../decisions/0018-v14-audit-corrections.md)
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
- DSH Web 扩展：项目树（主会话置顶）、待处理、原生审批、子智能体导航、收件箱、搜索 / 分组 / 排序；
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
| A6 child 正常完成 → ResultPack；自动派生只填摘要/产物，其余保留 `result_submit` 值；Task 按规则更新 | T8、T8b |
| A7 Attention 创建/处理；无焦点切换 | T4、T5、T8、T8b、T8c、T12、T14 |
| A8 MainSession 不活跃时 child 完成，事件落库 | T9 |
| A9 child 工具调用按 root 授权；外部动作审批不在 v14 范围，ask 失败关闭 | T10 |
| A10 不同 Principal 文件不互相覆盖；项目目录不是安全边界；自动结果包只扫 Task files | T11 |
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
  7. 同一 scope 插入第二条 `role=WORKER, task_id=null, source='MOSS'` 未结束 Session，期望 entry 唯一索引拒绝；
  8. 用同一 `eventId` 追加两次 `session_events`，期望只保留一条；同一 `dedupeKey` 重复 open Attention，期望不重复写 `ATTENTION_CREATED`。
- 期望：1–4、8 成功；5、7 失败；6 成功。
- 证据：`evidence/t1-migration.txt`、`evidence/t1-schema.txt`。

### T2 · Task 创建与目录

- 前置：T1 的 PG；一个 Principal；Workspace 已 provision。
- 步骤：
  1. 调 `TaskService.create`（或 `task_create` 工具）创建 Task「竞品分析」，goal/acceptance 非空；再仅用 title 创建一个 Task，验证 goal/acceptance 可为空；
  2. 查询 PG `tasks`；
  3. 检查 `workspace/tasks/<task-id>/files/`、`sessions/`；
  4. 更新状态 `INBOX → ACTIVE → WAITING → DONE`，检查每步合法；
  5. 在 `DONE` 状态尝试非法迁移 `DONE → INBOX`，期望拒绝；
  6. `DONE → ARCHIVED`，检查 `archived_at` 写入；
  7. 取消归档 `ARCHIVED → INBOX`，检查 `archived_at` 被清理。
- 期望：Task 行字段正确；目录存在且属 Principal UID；状态迁移只允许白名单；归档写 `archived_at`，取消归档清 `archived_at`。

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
  2. 审批卡出现，检查 label/brief；同时查 `attention_items`，期望有一条 `kind=APPROVAL`、`state=OPEN`、`session_id=MainSession`；
  3. 批准前查询 `sessions WHERE task_id=<id>`，期望 0；
  4. 点「允许」；查 APPROVAL 待处理项变为 `RESOLVED`；
  5. 同一轮再调 `task_spawn(taskId, "功能对比", brief)`，批准；
  6. 查询 `sessions WHERE task_id=<id>`。
- 期望：批准前 0；批准后 2；每次 `task_spawn` 都先开 APPROVAL 待处理，允许后 RESOLVED；两条 `role=WORKER`、`parent_session_id=MainSession`、`task_id` 正确、`subagent_label` 对应 label；DSH 子智能体分栏出现 2 个。
- 证据：`evidence/t4-spawn.txt`、PG 查询、子智能体分栏截图。

### T5 · 拒绝不创建

- 前置：T2 的 Task；无 Worker。
- 步骤：
  1. 调 `task_spawn`；查 `attention_items` 有一条 OPEN 的 APPROVAL；
  2. 审批卡点「拒绝」；查该 APPROVAL 变为 `CANCELLED`；
  3. 查询 `sessions` 与 `workspace/tasks/<id>/sessions/`，并查 `session_events` 含 `SPAWN_REJECTED`；
  4. 让 MainSession 再尝试同一个提案。
- 期望：没有 Worker 行；没有 child 目录；APPROVAL 为 CANCELLED；工具返回拒绝；不自动重试同一提案。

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
  1. 查 `result_packs`（summary、artifacts、evidence、openQuestions、nextSteps）；
  2. 让 Worker 用 `result_submit` 提交五个字段（summary / artifacts / evidence / openQuestions / nextSteps），查 PG 落库；
  3. 在 `workspace/tasks/<id>/files/` 为空时让 Worker 再完成一轮，查 artifacts 仍保留上一步 `result_submit` 提交的值；
  4. 往 `workspace/tasks/<id>/files/` 写入一个普通文件，再完成一轮，查 artifacts 被扫描结果覆盖；
  5. 查 `attention_items`（REVIEW，OPEN）与 `session_events` 的 `RESULT_READY`（payload 含 `resultId`）；
  6. 查 MainSession 收到的自动结果；
  7. 在「待处理」页面打开 REVIEW，接受；
  8. 查 Attention 状态与 Task 状态。
- 期望：`result_submit` 五字段完整落库；自动派生只填摘要/产物，扫描为空时保留已提交的 artifacts，扫描非空时覆盖为扫描结果；summary 最长 `RESULT_SUMMARY_MAX_CHARS = 2000` 字符，artifacts 最多 `RESULT_ARTIFACT_MAX = 50` 个相对路径；REVIEW 创建；接受后 RESOLVED；没有其他 OPEN 项（不计 APPROVAL）且有 Worker 时 Task 进入 DONE（可先留一条 OPEN APPROVAL 验证）；REVIEW 本身不把 Task 置 WAITING；MainSession 不需要读 child 全文。
- 证据：`evidence/t8-result-attention.txt`、PG 查询、页面截图。

### T8b · Worker 结束派生矩阵

- 前置：一个 `task_spawn` 创建的 Worker（`subagent_label` 非空）。
- 步骤：
  1. 上报 `TURN_ENDED`，`reason.kind=completed` 且带 `lastAssistantMessage`；查 ResultPack 与 REVIEW。
  2. 上报 `completed` 但不带最终文本；查 BLOCKED「会话完成但没有最终文本」。
  3. 上报 `interrupted` / `aborted`；查 BLOCKED「会话已中断」，且 Task 为 `ACTIVE` 时变为 `WAITING`。
  4. 上报 `max-tokens`；查 BLOCKED「会话超出输出上限」，且旧 ResultPack 未被覆盖。
  5. 上报 `blocked`；查 BLOCKED「会话被阻塞」。
  6. 上报 `error` / 未知 reason；查 BLOCKED「会话异常结束」；再上报一次带 `error:{code,message}` 的事件，查待处理正文为 message、`evidence` 含 `errorCode` 与 `error`；只带 `error.code` 时正文为「运行时错误：<code>」。
  7. 手动关联的普通会话（`subagent_label=null`）上报 turn/end，不派生任何一项（ResultPack / REVIEW / BLOCKED）。
- 期望：只有第 1 步写 ResultPack + REVIEW；其余只开 BLOCKED；BLOCKED 若 Task 为 ACTIVE 则置 WAITING；非正常完成不写、不覆盖 ResultPack；BLOCKED 去重键含 session + turn；BLOCKED 正文优先显示 `reason.error.message`（兼容 `reason.message`），非 completed 且无 message 有 code 时显示「运行时错误：<code>」，再回退最后一段文本或通用说明；手动关联会话完全跳过派生。

### T8c · Worker 澄清与用户处理

- 前置：T4 的 Worker 在跑。
- 步骤：
  1. Worker 调 `attention_ask` 提交「选哪家？」；
  2. 查 `attention_items`：`kind=CLARIFICATION`、`state=OPEN`、`task_id/session_id` 正确；
  3. 在「待处理」点「去回答」，再点非 APPROVAL 的「标记已处理」；
  4. 查 Attention 状态。
- 期望：CLARIFICATION 创建并可见；用户处理后置 RESOLVED；APPROVAL 行不出现「标记已处理」。

### T9 · MainSession 不活跃时事件不丢

- 前置：T4 的 Task；不打开/不激活 MainSession。
- 步骤：
  1. 让 Worker 完成；
  2. 查 `session_events`（TURN_ENDED、RESULT_READY、ATTENTION_CREATED），确认 `RESULT_READY` 由派生写入且 payload 含 `resultId`；
  3. 回到 DSH，打开「待处理」；
  4. 检查计数与条目。
- 期望：事件已落库；Attention 可查；不需要 MainSession 在线。

### T10 · Tool Guard root 归因与 child 审批边界

- 前置：T4 的 Worker；Tool Guard on。
- 步骤：
  1. Worker 调一个需要路径的工具（如 `read`）读 `tasks/<id>/files/`（工具 `path` 相对 workspace 根，不带 `workspace/` 前缀）；
  2. 查 `tool_authorizations` 的 actor/session/turn；
  3. Worker 尝试一个需要审批的外部动作（用测试工具/负向用例）；
  4. 检查 child 的 `approval/policy`。
- 期望：授权 actor 是 Principal、root session 是 MainSession；child 不产生独立审批；外部动作审批不在 v14 范围，Tool Guard `ask` 失败关闭并表现为 BLOCKED；不做「root 审批后执行」；`approval/policy=never`。

### T11 · 文件隔离与产物扫描

- 前置：T4 的 2 个 Worker。
- 步骤：
  1. 两个 Worker 同时在各自 cwd（`workspace/tasks/<id>/sessions/<name>/`）写 `same.txt`；
  2. 检查各自文件内容；
  3. 尝试从 Worker 写另一个 Worker 的目录（负向）；
  4. 把结果复制到 `workspace/tasks/<id>/files/`。
- 期望：各自目录不互相覆盖；跨 Worker 写被 POSIX 权限/路径策略拒绝（至少记录为未隔离风险，v14 不是 per-task ACL）；自动结果包只扫描 Task `files/`，`result_submit` 声明的任意路径不作为隔离证明。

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
  4. 查 Task/Worker/Attention/ResultPack，并查重启前的 `session_events`（至少 `TASK_CREATED`、`TURN_ENDED`、`RESULT_READY`）仍在；
  5. 对已完成 Worker 发消息 Resume。
- 期望：数据仍在；MAIN 不新建；Resume 同一 Session id。

### T14 · DSH Web 项目树（e2e）

- 前置：client plugin 已加载；T4/T8 数据存在；有一个未归类 entry Worker 可用于收件箱。
- 步骤：
  1. 打开 DSH Web；
  2. 左栏顶部看到「主会话」；下面「项目」树显示项目；
  3. 项目组下**只有会话行**；没有新建会话/文件子行、没有折叠箭头；默认只展开当前项目；项目行没有状态点；会话行右侧只有 6px 状态点（仅待审批/进行中/完成显示），带 `title` / `aria-label`，没有状态文字；
  4. 项目标题行 hover 出现 `+` / 文件夹 / `…`；「项目」分组标题右边有 `+`；没有顶部整行「新建项目」按钮；
  5. 点项目标题 → 选中并展开/收起，主区显示项目详情；点会话行「打开」→ DSH 原生会话；
  6. 点「项目」分组标题 `+` → 打开「项目名称 / 目标 / 验收标准」对话框；点项目行 hover `+` → 打开 MainSession（标题「让主会话新建会话」），不直接建会话；创建 Worker 时看到 DSH 原生审批卡；
  7. 点项目行文件夹 → 打开项目详情，不直接打开文件目录；`…` 只有归档 / 取消归档，没有重命名 / 复制目录；
  8. 项目详情显示结果卡片摘要和产物路径；有「回到主会话」和归档；
  9. 待处理标题显示「待处理 N」；每行有按类型的主操作（去审批 / 去验收 / 去回答 / 查看原因）；APPROVAL 行只有「去审批」、没有「标记已处理」，其他类型仍有「标记已处理」；点主操作打开对应 Session；上下文里的主会话显示为「主会话」；BLOCKED 行在上下文下显示原因正文（无正文时显示通用说明）；
  10. 打开一个进行中的会话：该会话自己的蓝点消失；切到别的会话，蓝点回来；
  11. 打开一个已完成会话：绿点消失；离开后不再出现；未打开过的完成会话仍显示绿点；
  12. 让一个未聚焦会话进入待审批：父项目自动展开并置顶，会话在项目内置顶；聚焦该会话时橙点消失，离开且未处理时橙点回来；手动收起父项目后轮询不强行展开；
  13. 使用搜索、分组（按项目 / 单列表）、排序（创建顺序 / 最近更新 / 名称），默认创建顺序；单列表也显示收件箱会话并应用当前排序；搜索能命中收件箱会话；主会话标题显示为「主会话」；
  14. 收件箱组显示未归类 entry Worker；没有未归类会话时不显示该组；
  15. 首次加载优先展开当前选中项目，没有选中才展开第一个项目；
  16. 断开某个项目详情请求，确认项目详情显示「无法加载项目。你的登录仍然有效。」+「重试」，会话区「无法加载会话。」、结果区「无法加载结果。」，不出现「还没有结果 / 主会话还没有…」空态；恢复后点「重试」可加载；
  17. 子智能体分栏点进 Worker。
- 期望：主会话置顶；默认只展开当前（选中）项目，状态更新可展开父项目并多开；项目下只有会话；操作在标题行 hover；状态只在会话行右侧用 6px 小圆点（蓝/绿/橙），聚焦中的会话不显示；项目行不挂状态；没有状态文字或彩色 pill；橙色待处理置顶，蓝/绿原位；页面用 DSH 组件；不出现独立三栏。

### T15 · 文档、依赖与审计

- 前置：全部改动。
- 步骤：
  1. `python3 scripts/check_docs.py`；
  2. `mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`；
  3. `ArchitectureTest`；
  4. 检查 ADR / technical-design 与代码一致；
  5. 检查 staging / online 部署脚本把 9 个工作台工具（`task_create`、`task_update`、`task_spawn`、`task_list`、`task_get`、`result_get`、`result_submit`、`attention_list`、`attention_ask`）并集进 `MOSS_PORTAL_TOOL_GUARD_ALLOW`，并检查 `grantWebTools` 按 catalog 风险授予；
  6. 检查没有提交 token/密钥/完整聊天。
- 期望：全绿；文档链接与术语一致；部署 allowlist 含 9 个工作台工具；无敏感信息。

## 5. 执行顺序

1. T0、T1、T2（本地/临时 PG）。
2. T3–T8（真实 DSH Web Host + 测试 Principal）。
3. T9–T13（真实 Host 重启/休眠）。
4. T14（浏览器 e2e）。
5. T15（提 PR 前）。

## 6. 已知边界

- 外部动作审批不在 v14 范围；Tool Guard `ask` 失败关闭，测试按 BLOCKED 断言，不测「root 审批后执行」。
- 项目目录不是安全边界；文件隔离只按每 Principal UID/POSIX 验收。
- 结果派生只针对 `task_spawn` 创建的 Worker（`subagent_label` 非空）；手动关联的普通会话不产生 ResultPack / REVIEW / BLOCKED。
- 同一 Principal 内不做 per-task POSIX ACL；跨 Worker 写保护按「至少记录为未隔离风险」处理，不能当隔离验收。
