# 0018 · v14 审计纠偏

- 状态：已接受（2026-12-07）
- 相关：[v14 需求](../versions/v14-personal-workbench/prd.md)、[v14 界面](../versions/v14-personal-workbench/interface.md)、[v14 交互](../versions/v14-personal-workbench/interaction.md)、[v14 技术设计](../versions/v14-personal-workbench/technical-design.md)、[v14 测试方案](../versions/v14-personal-workbench/test-plan.md)、[ADR 0016](0016-personal-workbench-runtime.md)、[ADR 0017](0017-dsh-web-product-surface.md)、[安全边界](0001-security-boundary.md)

## 背景

v14 实现完成后做了一轮代码对文档的审计。初版文档（ADR 0016/0017 与 v14 五份文档：需求、界面、交互、技术设计、测试方案）在几处比代码走得更远：项目行 `+` 直接建会话、`linkTaskSession`、`MOSS_WORKBENCH` feature flag、esbuild 构建、`requireMain` / `onWorkerTurnEnd` / `AttentionService.derive` 等方法名，以及「root 审批后执行外部动作」的表述，在代码里都不存在或已移除。另有若干实现细节（Worker 结束派生、Task 状态、事件生产者、ResultPack 截断与产物扫描、收件箱、部署 allowlist）文档没有写准。

本 ADR 记录以代码为准的纠偏，不改写 0016/0017 的历史决定；两份 ADR 末尾各有一节补记指向本文。

## 决定

### 1. UI 容器叫「项目」，领域仍是 Task

- 用户界面一律称「项目」；领域模型、API、数据库仍用 `Task`。
- v14 版本的五份文档不再出现 UI-facing 的「任务」「任务树」「任务组」「新建任务」；HTML 原型标注为历史可读版，`.md` 为准。ADR 0016/0017 正文保留历史用词，以补记和本文为准。

### 2. 项目行 `+` 只打开 MainSession

- 项目行 `+` 不再直接创建会话，标题改为「让主会话新建会话」；点击打开 MainSession。
- 只有 MainSession 的 `task_spawn` 能在 DSH 原生审批后创建 Worker。
- 移除 `/moss/web/task/session` 与 Remote `linkTaskSession`；不再支持「先在 DSH 建 root Session，再挂到项目」。

### 3. MainSession 工具面

实际注册 9 个工具：

- 写：`task_create`、`task_update`、`task_spawn`；
- 只读：`task_list`、`task_get`、`result_get`、`attention_list`；
- Worker 可用：`result_submit`、`attention_ask`。

只读工具不替用户做决定；`result_submit` 允许 Worker 提交 summary / artifacts / evidence / openQuestions / nextSteps。

### 4. Worker 结束派生

- 只有 `task_spawn` 创建、`subagent_label` 非空的 Worker 参与派生。手动关联的普通会话每轮都产验收项会把待处理变成噪音，不派生。
- `reason.kind=completed` 且有 `lastAssistantMessage`：写 ResultPack（summary 截断 2000 字符），并开 REVIEW「等待验收」。
- artifacts 扫描 `workspace/tasks/<id>/files/`，最多 50 个相对路径（具名常量 `RESULT_ARTIFACT_MAX`）；扫描结果非空才使用，扫描为空传 null，保留 Worker 通过 `result_submit` 已提交的 artifacts。
- `completed` 但无最终文本：BLOCKED「会话完成但没有最终文本」。
- `interrupted` / `aborted`：BLOCKED「会话已中断」。
- `max-tokens`：BLOCKED「会话超出输出上限」。
- `blocked`：BLOCKED「会话被阻塞」。
- `error` / 未知：BLOCKED「会话异常结束」。
- 非正常完成不写、不覆盖 ResultPack。REVIEW / BLOCKED 去重键都含 session，有 turn 时再含 turn。
- 自动派生传 null 的结构化字段会保留已有 ResultPack 的对应值。

### 5. Task 状态

- `markActive`：首次 `task_spawn` 预留（reserve）时把 `INBOX` 置 `ACTIVE`。
- BLOCKED 派生且 Task 为 `ACTIVE` 时置 `WAITING`。
- REVIEW 被置 `RESOLVED`、该 Task 有 Worker Session（`hasWorkers`）且没有其他 OPEN 待处理（不计 APPROVAL）时置 `DONE`；REVIEW 本身不置 `WAITING`（所有者决定）。
- 迁移白名单包含 `ARCHIVED → INBOX`（取消归档）。

### 6. 事件

- `session_events` 仍 append-only；生产者覆盖 `TURN_STARTED` / `TURN_ENDED`、`SESSION_ADOPTED` / `SESSION_ENDED`、`SPAWN_PROPOSED` / `SPAWN_APPROVED` / `SPAWN_REJECTED`、`TASK_CREATED` / `TASK_UPDATED`、`ATTENTION_CREATED` / `ATTENTION_RESOLVED`、`RESULT_READY`。
- Task 级事件没有真实 Session，用 `task-<taskId>` 填 `session_id`；既无 Task 又无 Session 的 Attention 事件用 `principal-<principalId>`。该列保持 NOT NULL，不加 schema 列。
- 命中已有去重待处理项时，不重复写 `ATTENTION_CREATED`。
- Host 上报的 `eventId` 只含 `[A-Za-z0-9_.@-]`：DSH `event.id`（若有）或 `session:seq` 中的非法字符替换为 `_`（如 `session-child_3`）。

### 7. Attention 来源

- `task_spawn` 在 DSH 原生审批前为父 MainSession 开 APPROVAL；审批结果后置 RESOLVED（允许）或 CANCELLED（拒绝 / 不可用）。
- Worker 的 `attention_ask` 为当前 Worker Session 开 CLARIFICATION。
- REVIEW / BLOCKED 由 Worker 结束派生；REVIEW 的「等待验收」与 BLOCKED 的标题见 §4。

### 8. 收件箱与 UI 范围

- `GET /moss/web/session/entry` 返回未归类 entry Worker；`getWorkbench` 返回 `inbox`；左栏渲染「收件箱」组。收件箱在单列表分组和搜索命中也可见，并随当前排序菜单排序。
- `getWorkbench` 按 tasks / attention / main / entry 分别返回 `errors`；单个项目详情失败给该 Task 标 `detailError`，不伪装成「没有会话」。
- 左栏加载失败：`errors.tasks` / `errors.main` →「无法加载项目。你的登录仍然有效。」+ 重试；`errors.entry` →「无法加载收件箱。」+ 重试。待处理页 `errors.attention` →「无法加载待处理。你的登录仍然有效。」+ 重试。项目详情 `detailError` →「无法加载项目。你的登录仍然有效。」+ 重试；会话区「无法加载会话。」，结果区「无法加载结果。」。
- 项目行 hover：`+` 打开 MainSession，文件夹打开项目详情（不直接打开文件），`…` 归档 / 取消归档；不做重命名 / 复制目录。
- 新建项目只用「项目」分组标题右边的 `+`，对话框含项目名称 / 目标 / 验收标准；不做顶部整行「新建项目」按钮。
- 搜索、分组（按项目 / 单列表）、排序（创建顺序 / 最近更新 / 名称）已实现，默认创建顺序；拖拽不做。
- 状态点 6px，带 `title` / `aria-label`；加载态是文字「正在读取项目…」/「正在读取待处理…」，不是骨架屏。
- 项目详情有编辑配置 / 保存配置 / 刷新、归档、会话行「打开」、结果卡片显示产物；「回到主会话」；打开会话时展开父项目、选中并滚动到可见区域；手动收起后轮询不强行展开。
- 待处理标题显示计数「待处理 N」；APPROVAL 行只有主操作「去审批」，不显示次要「标记已处理」（避免与 DSH 原生审批结果矛盾）；其他类型仍有「标记已处理」。
- 待处理上下文和搜索里的主会话称谓是「主会话」；首次加载优先展开当前选中项目，没有选中才回退第一个项目。
- 轮询遇到 `detailError` 不更新状态键，避免恢复时强制展开。

### 9. 客户端包与安装

- 包入口 `index.mjs`（Host half 空实现），浏览器 half 为 `client.js`；`package.json` 用 `main: index.mjs`、`exports["./client"]: client.js`。
- 浏览器 half 直接按 DSH 的 `window.__ModuleLoader__.load(...)` 形状编写，不引入 esbuild，也不需要 profile 安装 npm 依赖。
- `install-profile.mjs` 把整个包目录复制到 `$DSH_HOME/profiles/<profile>/plugins/moss-workbench-client`；`cordis.patch.yml` 用 path entry 挂载。
- 「待处理」panellist id 为 `moss-attention`；主会话在 `sidebar.session.action`，项目树在 `sidebar.workspaces`。

### 10. 没有 `MOSS_WORKBENCH` feature flag

- 代码里不存在 `MOSS_WORKBENCH`；v14 工作台随 profile 插件一起启用。文档删除「关闭 flag 保留单会话行为」的表述。

### 11. 安全口径（A9 / A10）

- A9：外部动作审批不在 v14 范围。Tool Guard `ask` 失败关闭，表现为 BLOCKED；不声称「root 审批后执行」。
- A10：项目目录（`workspace/tasks/<id>/`）不是安全边界；文件隔离只靠每 Principal UID + POSIX 权限。
- Worker 合法形态：entry（`task_id` / `parent_session_id` 都为 null）与 task-worker（两者非 null）。

### 12. 部署 allowlist 与授权风险

- 默认 Web allowlist（`application.yml`）12 项：`read,glob,grep` 加 9 个工作台工具 `task_create,task_update,task_spawn,task_list,task_get,result_get,result_submit,attention_list,attention_ask`。
- `MossAssembly.grantWebTools` 按 `tool-catalog.json` 每个工具的 `risk` 授予，不再一律授 READ：写 / 结果工具（`task_create`、`task_update`、`task_spawn`、`result_submit`、`attention_ask`）是 `INTERNAL`，只读工具（`task_list`、`task_get`、`result_get`、`attention_list`）是 `READ`。
- staging / online 部署脚本把上述 9 个工作台工具并集进 `MOSS_PORTAL_TOOL_GUARD_ALLOW`（并集后去空白），即使部署方显式设置了该变量。

### 13. 第二轮审计补记

本轮以代码为准补齐以下实现细节：

- **eventId 规范化**：见 §6。含 `:` 的 `session:seq` 曾导致整轮事件 400、Worker 派生全断。
- **Portal 生产接线**：`DshHostLauncher` 向 `MossWebControl` 注入 taskService / attentionService / resultPackService / workbenchEventService / sessionService，与 `moss web` 一致；Portal 下工作台端点不再 503。
- **角色由服务端强制**：`task_create` / `task_update` 的工具请求带 `actorSessionId`；Control 见到该字段就要求会话是 MAIN，否则 403 `E_NOT_MAIN_SESSION`。`POST /moss/web/attention` 的 `APPROVAL` 必须带 MAIN 会话，否则 403。UI / Remote 不传该字段，仍按 Principal 归属。Worker 的 `task_spawn` 在开 APPROVAL 时即被拒，不会先弹审批再在 reserve 失败。
- **ResultPack 产物语义**：见 §4。summary 截断用 `RESULT_SUMMARY_MAX_CHARS`（2000），产物上限用 `RESULT_ARTIFACT_MAX`（50）；`resultId` 一个 Session 一个，更新内容不换 id（内存与 JDBC 一致）。
- **任务 PATCH 语义**：显式 `goal:""` / `acceptance:""` 清空字段；`title:""` 400；空 PATCH 不写 `TASK_UPDATED`；非法迁移 409、归档态内容编辑 409 不变。
- **派生容错**：`deriveWorkerOutcome` 的 sessions / tasks 读取也在 try 内；事件已落库时派生失败只记日志，仍返回 200。
- **前端错误与状态**：见 §8。detailError 不再伪装空态；APPROVAL 行不显示「标记已处理」。`errors.tasks` 用「无法加载项目…」，`errors.main` 单独用「无法加载主会话…」；收件箱错误在分组、单列表、搜索都带重试。
- **task_spawn 审批异常**：`ctx.approval.request` 抛异常时也把 APPROVAL 置 CANCELLED 并写 `SPAWN_REJECTED`（outcome=`approval-error`）。
- **事件伪会话 id**：见 §6；`principal-<principalId>` 覆盖既无 Task 又无 Session 的 Attention。
- **listEntry 次键**：内存实现补 `sessionId` 次键，与 JDBC 一致。
- **REVIEW→DONE**：见 §5，补 `hasWorkers`。
- **取消归档**：`ARCHIVED → INBOX` 合法，`archived_at` 清理。

### 14. 第三轮审计补记

- **清理不复用已 abort 的信号**：`task_spawn` 的拒绝 / 取消 / 审批异常路径改用独立信号关闭 APPROVAL 并写 `SPAWN_REJECTED`；此前 `exec.signal` 已 abort，清理请求失败会留下永久 OPEN 的 APPROVAL。
- **孤儿 APPROVAL 不再阻塞验收**：REVIEW→DONE 的“其他 OPEN 项”统计排除 APPROVAL（APPROVAL 由 `task_spawn` 流程收口，UI 不提供手动解决）。
- **非 MainSession 的 `task_spawn` 硬失败**：APPROVAL 创建返回 401/403 时不再 bestEffort；工具在写 `SPAWN_PROPOSED`、请求 DSH 原生审批之前就失败，错误为 `E_NOT_MAIN_SESSION`。
- **产物扫描按真实路径**：`files/` 经 `toRealPath()` 校验仍在 workspace 内，符号链接不能把目录外文件名带进 ResultPack；summary 截断不切开代理对。
- **`task_update` 可清空**：显式传 `goal:""` / `acceptance:""` 清空；`title` 空串仍拒绝。
- **部署 allowlist**：staging 在去空白后再次判空；online 有默认值。
- **界面错误面补齐**：单列表与搜索都显示收件箱错误（带重试）；主会话加载失败单独文案；任务列表失败时详情主区显示错误而不是“未选中项目”；项目树对 `detailError` 显示「无法加载会话。」，单列表显示「部分项目详情无法加载。」+ 重试；详情失败期间只冻结该任务的状态键，其他项目照常自动展开。
- **孤儿 APPROVAL 收口**：`taskReserve` 只接受 INBOX/ACTIVE 项目（否则 409 `E_TASK_NOT_ACTIVE`）；项目进入 DONE / ARCHIVED 时把该 Task 仍 OPEN 的 APPROVAL 自动置 CANCELLED。创建 APPROVAL 不转发 `exec.signal`，保证总能拿到 id 清理。
- **401/403 硬失败落地**：`request()` 给错误补 `statusCode`，`openApprovalAttention` 对任意 401/403 硬失败，而不是只有 `E_NOT_MAIN_SESSION`。
- **online 部署**：allowlist 去空白后为空时回退 `read,glob,grep`。
- **措辞**：角色约束是 Control API 护栏（同 Principal 共享 Host token），不是跨进程安全边界；HTML 原型的 banner 改为列出“仍展示的旧行为”，不再声称“不包含”。

### 15. Staging 实测补记（2026-12-07）

- **Task 目录根修正**：`PosixTaskFiles` 曾把目录建在 `<principal>/tasks/<id>`，而 `task_spawn` 的 Worker cwd 与 ResultPack 扫描都在 `<principal>/workspace/tasks/<id>`。现统一到 `Workspace.RUNTIME_DIR` 下，并在隔离模式下把中间目录 `workspace/tasks` 显式设为 700、chown 到 Principal UID；`principal` 的 workspace 必须已由 provision 建立，不再静默重建。
- **端口语义**：`TaskFiles.TaskLocation` 的 `workspaceRelativePath` 改名为 `principalRelativePath`，明确它是 Principal 目录（`Workspace.relativePath()`），Task 相对路径以 DSH Runtime workspace 根为基准。
- **BLOCKED 可诊断**：Worker 的 `TURN_ENDED` 带 `reason.error.message`（兼容旧的 `reason.message`）时，待处理正文优先显示该原因，`evidence` 增加可选 `errorCode` / `error`；只有 code 时显示「运行时错误：<code>」。正文受 `ATTENTION_BODY_MAX_CHARS` 限制。
- **待处理界面**：BLOCKED 行在上下文下展示原因正文（`interface.md` §3.3 / `interaction.md` §4 同步），仍只提供「查看原因」导航与「标记已处理」。

## 理由

- **以代码为准。** 文档描述不存在的方法或入口，会让验收和后续维护建立在假事实上。
- **派活必须闭环。** 项目行直接建会话绕过了 MainSession、Task 归属与审批；`task_spawn` 是唯一入口。
- **结果与状态要能解释。** 非正常完成不能静默成功；REVIEW 不置 WAITING、验收完成置 DONE 是产品决定。
- **少写未实现的东西。** Feature flag、esbuild、重命名 / 复制目录、顶部新建按钮都没有实现，不应写进 v14 规格。

## 后果

- ADR 0016/0017 增加补记，指向本文；正文不改写。
- v14 五份文档与 HTML 原型统一口径：HTML 顶部标注历史可读版，`.md` 为准。
- 测试方案增加 Worker 结束派生矩阵、部署 allowlist 检查，并把 T14 改为项目树 e2e。
- 后续如要恢复「项目行直接建会话 / 重命名 / 复制目录 / feature flag」，需要新的 ADR 和代码，不在 v14。

## 补记（v15，2026-12-07）

v15 恢复了「项目行直接建会话」：人从项目行 `+` 创建 Worker，重新引入 `/moss/web/task/session` 与 Remote `linkTaskSession`；§2「`+` 只打开 MainSession」与 §4「只有 `subagent_label` 非空才派生」由 [ADR 0020](0020-human-created-project-worker.md) 取代。§6 的事件生产者增加 `WORKER_CREATED`（人创建）。其余纠偏继续有效。
