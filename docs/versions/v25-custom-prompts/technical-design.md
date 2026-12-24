# v25 提示词自定义 · 技术设计

> 状态：技术设计已实现（2026-12-13，第 3 关；实现与单测已落地，真实 Host 待预发）。
>
> 输入：[v25 需求](prd.md)（C1 已确认）、[界面说明](interface.md)（第 2 关定稿）、[v24 技术设计](../v24-prompt-layers/technical-design.md)、[ADR 0027](../../decisions/0027-default-prompt-layers.md)。
>
> 目标：在不改变平台层事实与授权边界的前提下，让 Principal 可改个人偏好、四个产品层文本，并让项目可带自己的提示词。

## 1. 范围与不变量

本版动三块：

1. **数据面**：新增 Principal 级偏好表；`tasks` 增加 `instructions`；Flyway `V9`。
2. **服务与接口**：偏好领域对象/服务/存储；Control 新增偏好与提示词上下文接口；Task API/工具增加 `instructions`。
3. **Host 与界面**：`moss-session-prompt` 增加个人层、项目层、固定事实层和默认层覆盖；Host 缓存偏好与项目元数据；工作台设置面板新增“偏好”分区，项目弹窗/详情增加项目提示词。

不变量：

1. 平台层固定：DSH stock 提示词、工具清单、安全与权限说明不开放编辑。
2. “当前角色 + 可见工具”由系统单独注入，用户覆盖角色层也不能删除。
3. 提示词不是权限边界；工具可见性仍由 `moss-role-tools` + DSH `restrict` 执行，安全仍由 Tool Guard、Principal UID 与 POSIX 权限负责（[ADR 0001](../../decisions/0001-security-boundary.md)）。
4. 偏好与项目提示词只进入模型上下文，不改变历史消息、工具可见性与授权边界、审批或结果包；`task_*` 仅新增可选 `instructions` 参数。
5. 读取失败回退默认，不阻断会话；写入失败不留下半份状态。
6. 未定制时，v25 的行为与 v24 一致：角色、工具可见性、默认简洁契约不变。

## 2. 数据模型与迁移

### 2.1 `principal_prompt_preferences`

| 列 | 类型 | 约束 | 说明 |
|---|---|---|---|
| `tenant_id` | TEXT | PK | 租户 |
| `principal_id` | TEXT | PK | Principal；偏好只属于一个人 |
| `response_style` | TEXT | NOT NULL, CHECK `CONCISE/STANDARD/DETAILED` | 回答长度档 |
| `language` | TEXT | NOT NULL, CHECK `FOLLOW/ZH/EN` | 输出语言 |
| `formatting` | TEXT | NOT NULL, CHECK `MINIMAL/STANDARD` | 结构档 |
| `instructions` | TEXT | NULL, CHECK `length <= 8000` | 个人自由文本 |
| `common_prompt` | TEXT | NULL, CHECK `length <= 8000` | 公共层覆盖；空 = 内置 |
| `main_prompt` | TEXT | NULL, CHECK `length <= 8000` | MAIN 角色层覆盖 |
| `worker_prompt` | TEXT | NULL, CHECK `length <= 8000` | WORKER 角色层覆盖 |
| `subagent_prompt` | TEXT | NULL, CHECK `length <= 8000` | SUBAGENT 角色层覆盖 |
| `updated_at` | TIMESTAMPTZ | NOT NULL | 最后保存时间 |

- 主键 `(tenant_id, principal_id)`：一个 Principal 一行，跨 Principal 不可见。
- 文本列存 `NULL` 表示“使用内置默认”；空串在写入前归一为 `NULL`，避免“有覆盖但内容为空”的二义。
- 长度按字符计；应用层用 Java `String.length()` 校验，数据库 `length()` 兜底。

### 2.2 `tasks.instructions`

```sql
ALTER TABLE tasks ADD COLUMN instructions TEXT;
ALTER TABLE tasks ADD CONSTRAINT tasks_instructions_length
    CHECK (instructions IS NULL OR length(instructions) <= 8000);
```

`Task` 领域对象在 `acceptance` 之后增加 `String instructions`；`TaskService.create/update` 签名同步增加该参数。现有构造点只有 `TaskService`、`JdbcTaskStore` 与测试，改动可控。v27 起 `goal`/`acceptance` 收敛为 `description`，项目层只读标题/描述/`instructions`。

### 2.3 迁移 `V9__prompt_preferences_and_task_instructions.sql`

- 建 `principal_prompt_preferences`。
- 给 `tasks` 加 `instructions` 与长度约束。
- 不写任何默认行：没有行就表示全部使用内置默认；读取时由服务合成默认对象。
- 不迁移旧数据；v24 项目没有 `instructions`，保持 `NULL`。

## 3. 领域与服务

### 3.1 `PromptPreferences`

新领域记录（`core/domain`）：

```java
public record PromptPreferences(
        String tenantId, String principalId,
        ResponseStyle responseStyle, PromptLanguage language, FormattingStyle formatting,
        String instructions,
        String commonPrompt, String mainPrompt, String workerPrompt, String subagentPrompt,
        Instant updatedAt) {}
```

- `ResponseStyle`、`PromptLanguage`、`FormattingStyle` 为枚举；Control 用 `Enum.valueOf` 解析，非法值抛 `IllegalArgumentException` 并映射 400。
- 构造器校验 Principal、枚举非空、每段文本 ≤8000；空白文本归一为 `null`。
- `PromptPreferences.defaults(tenantId, principalId)` 返回 `CONCISE/FOLLOW/MINIMAL`、全部文本 `null`、`updatedAt=null`。

### 3.2 端口与存储

- 新端口 `PromptPreferencesStore`：`Optional<PromptPreferences> find(tenantId, principalId)`、`save(prefs)`（upsert）。
- `JdbcPromptPreferencesStore`：一条 `INSERT ... ON CONFLICT (tenant_id, principal_id) DO UPDATE`。
- `InMemoryPromptPreferencesStore`：给无数据库的测试与本地模式。
- `PromptPreferencesService`：
  - `get(principal)`：无行返回 `defaults`；
  - `save(principal, draft)`：校验、归一、写库、返回保存后的对象。

服务不读取 Host 环境、不发网络请求；Control 负责身份，Host 负责缓存。

### 3.3 装配

`MossAssembly` 增加 `PromptPreferencesService` 字段与访问器：

- PG 模式：`JdbcPromptPreferencesStore(connections)`；
- 内存模式：`InMemoryPromptPreferencesStore()`；
- `new PromptPreferencesService(store, Clock.system())`；
- 传给 `MossWebControl` 的新构造参数。

## 4. Control API

### 4.1 偏好

```http
GET /moss/web/preferences
PUT /moss/web/preferences
```

`GET` 返回：

```json
{
  "responseStyle": "CONCISE",
  "language": "FOLLOW",
  "formatting": "MINIMAL",
  "instructions": null,
  "commonPrompt": null,
  "mainPrompt": null,
  "workerPrompt": null,
  "subagentPrompt": null,
  "updatedAt": null
}
```

`PUT` 是**完整替换**：请求体同形状；缺省或 `null` 的文本表示恢复该层默认，缺省的枚举表示回到默认档。返回保存后的同一形状。

校验：

| 情况 | 响应 |
|---|---|
| 枚举值非法或类型不对 | 400 `E_PREFERENCE_FIELD` |
| 任一段文本超过 8000 字符 | 400 `E_PREFERENCE_TOO_LONG` |
| 偏好服务未装配 | 503 `E_UNAVAILABLE` |
| 存储异常 | 500 `E_INTERNAL`（沿用现有兜底） |

鉴权：沿用 Host service token + `requireWorkbench()`；偏好按 Control 的固定身份（tenant + principal）归属，请求体不接受 `principalId`。

### 4.2 提示词上下文（Host 专用）

```http
GET /moss/web/prompt-context
```

返回偏好对象，加上该 Principal 全部项目的提示词元数据：

```json
{
  "preferences": { "...": "同 GET /preferences" },
  "tasks": [
    {
      "taskId": "t_...",
      "title": "官网改版",
      "description": "比较三家方案，给出改版范围。",
      "instructions": "先列来源，再给结论。"
    }
  ]
}
```

- 只返回 `tenant_id + principal_id` 命中的 Task；不返回会话、结果包或文件。
- `tasks` 包含全部项目（含归档），因为归档项目的 Worker 会话仍可能需要自己的项目层；是否可继续工作由现有归档规则决定。Control 直接通过 `TaskService.list(tenant, principal, ALL)` 组装，不经过额外服务。
- 这是 Host 启动与外部变更后的唯一全量刷新入口；UI 的保存路径不经过它。

### 4.3 Task 的 `instructions`

- `POST /moss/web/tasks`：接受可选 `instructions`，长度校验同上。
- `PATCH /moss/web/tasks/{id}`：接受 `instructions`；空串表示清空；与其他内容字段一样，归档项目不可改。
- `GET /moss/web/tasks/{id}`、`POST`/`PATCH` 的响应、事件 payload 和 `prompt-context` 带 `instructions`；`GET /moss/web/tasks` 列表用摘要投影，不带该字段，避免 `task_list` 等模型工具拉全量提示词。工作台详情仍按需拉完整详情。
- 事件 `TASK_CREATED` / `TASK_UPDATED` 的 payload 使用完整 `taskView`，自动带上该字段。

## 5. Host 侧提示词数据缓存

### 5.1 为什么需要缓存

DSH 的 `systemPrompt.section.text` 只能是字符串或**同步**函数（`PromptSection.text: string | ((context) => string)`），提示词装配路径不能等网络；而偏好与项目提示词在 Control 的数据库里。因此 Host 必须维护一份同步可读的缓存，并在保存路径上主动更新它。

### 5.2 `mossPromptData` 服务

`moss-session-prompt` 在 `apply` 里 `ctx.provide('mossPromptData', ...)`：

```js
{
  preferences(),                 // 当前偏好快照（默认值兜底）
  task(taskId),                  // { title, description, instructions } 或 undefined（v27 起）
  defaults(),                    // 四层内置文本，供界面“自定义”预填
  setPreferences(saved),         // 保存成功后由 Host 写入
  setTask(saved),                // Task 创建/更新后由 Host 写入
  refresh(),                     // GET /moss/web/prompt-context；按存在的字段替换偏好/任务
  whenLoaded(),                  // 首次加载完成（成功或失败）后 resolve
}
```

- 初始状态：偏好 `defaults`，任务空 Map，`loaded=false`。
- `apply` 触发一次 `refresh()`（5 秒超时）；失败只记一次 warn，缓存保留默认值。
- `agent/created` 监听器（`{ global: true }`，覆盖 MAIN/WORKER/SUBAGENT）里 `await whenLoaded()`，最多等 1500ms；超时继续建 agent，首帧用默认值，下一步再刷新。
- `agent/pre-step` 监听器（`{ global: true }`）里若距上次**成功**刷新超过 60 秒，触发一次后台 `refresh()`；失败后 15 秒才允许重试，避免每个步骤都打 Control。不阻塞当前步，供外部直接改 Control 的场景使用。
- `setPreferences` / `setTask` 只替换对应部分，不触发网络。`ensureTask(taskId)` 是插件内部函数（不对外暴露）：缓存缺失时发一次单条 `GET /moss/web/tasks/{id}`。
- 偏好与 Task 各有一个代数计数：`refresh` 发请求前记下两个代数，写回时分别判断。请求期间保存了偏好，只丢弃响应里的偏好；补齐了单条 Task，只丢弃响应里的任务表。不会因为一路变旧而把另一路也丢掉。

### 5.3 谁更新缓存

| 路径 | 更新 |
|---|---|
| 设置面板保存偏好 | `moss-runtime-plugin.savePreferences` → Control `PUT` → `setPreferences(saved)` |
| 项目新建/编辑（UI） | `moss-runtime-plugin.createTask/updateTask` → Control → `setTask(saved)` |
| `task_create` / `task_update`（模型工具） | `moss-task-tools` → Control → `setTask(完整 taskView)`；不能只传 `taskSummary` |
| Host 启动、外部直接改 Control | `refresh()` 全量拉取 |
| 项目会话启动时缓存里没有该 Task | `ensureTask(taskId)`：`GET /moss/web/tasks/{id}` 单条补齐 |

UI 保存路径在返回前完成缓存更新，因此“保存后下一次模型步骤”就能读到新值。

### 5.4 Task 归属识别

Worker 的 `session.header.cwd` 在 `<workspace>/tasks/<taskId>` 下。提示词插件用同一套 canonical + 相对路径规则取 `taskId`：

```js
const relative = path.relative(canonical(workspace), canonical(cwd))
const parts = relative.split(path.sep)
if (parts[0] !== 'tasks' || !parts[1]) return undefined
return parts[1]
```

取不到时项目层返回空，不影响角色层/个人层。这里只用于“读哪个项目的提示词”，不是归属或授权事实。

种子会话或从项目行分支出来的 Worker，`cwd` 可能不在 `tasks/` 下。此时用 Session ledger 兜底：`agent/created`（以及缺失时的 `agent/pre-step`）调 `GET /moss/web/session/{id}/project` 取 `taskId`，记在 `sessionTaskIds` 里，再 `ensureTask` 补详情；`agent/disposed` 清理映射。项目层优先用 cwd 解析结果，取不到才用映射。

## 6. 提示词装配

### 6.1 section 与顺序

在 v24 两个 section 之后新增三个：

| section | order | 角色 | 内容 |
|---|---|---|---|
| `moss:session-common` | base+100 | 全部 | 公共层：覆盖文本或内置默认 |
| `moss:session-role` | base+200 | 全部 | 角色层：覆盖文本或内置默认 |
| `moss:session-facts` | base+210 | 全部 | 固定事实：当前角色 + Moss 工具面 |
| `moss:session-project` | base+220 | WORKER | 项目标题/描述 + 项目提示词（v27 起） |
| `moss:session-personal` | base+230 | MAIN/WORKER | 风格/语言/格式 + 个人自由文本 |

`base = getSectionOrder('DEPLOYMENT_PERSONA_SUFFIX')`，回退 10200。所有 section 仍 `interpolate: false`。

组装结果：

```text
DSH stock（身份、工具、安全、persona）
→ 公共层（默认或覆盖）
→ 角色层（默认或覆盖）
→ 固定事实（角色 + 可见 Moss 工具，不可覆盖）
→ 项目层（仅 WORKER，标题/描述 + 项目提示词；v27 起）
→ 个人层（MAIN/WORKER，仅在至少一项非默认或有自由文本时注入）
```

### 6.2 固定事实层

角色已知时注入，内容由角色决定，不读用户文本：

```text
## 平台固定事实
- 当前角色：WORKER。
- 平台注入的 Moss 工具面：result_submit、agent_spawn、list_my_agents、message_agent、wait_agent。
- 工具授权与可见性由平台执行；公共层、角色层、项目层和个人偏好都不能改变它们。
- 文本冲突时按：平台固定事实 > 角色职责与工具面 > 项目提示词 > 个人偏好 > 公共层（覆盖或默认）。
```

- MAIN：`task_create、task_update、task_spawn、task_list、task_get、attention_list、create_goal、get_goal、update_goal、present、agent_spawn、list_my_agents、message_agent、wait_agent`。
- WORKER：`result_submit、agent_spawn、list_my_agents、message_agent、wait_agent`。
- SUBAGENT：`无（只有平台提供的通用工作工具）`。
- 角色未知（PENDING）时该层返回空，与 v24 角色层一致。

这层保证：即使把角色层覆盖成空白或删掉工具名，“当前角色 + 可见工具”事实仍在。

### 6.3 项目层（仅 WORKER）

> v27 已把目标/验收收敛为 `description`，空项不再写“未填写”；当前以 [v27 技术设计](../v27-main-dispatch/technical-design.md) 与 `docs/versions/v24-prompt-layers/prompts.md` §7.1 为准。

```text
## 项目说明
- 项目：<title>
- 描述：<description>（非空才出现）
- 项目提示词：<instructions>（非空才出现）
```

- 标题始终注入；描述与项目提示词为空时整行省略。
- 项目提示词是用户文本，原样追加；不解释、不改写。
- 找不到 Task 或缓存为空时整层返回空，记录一次 debug 日志；不阻断会话。
- MAIN 不注入项目层；MAIN 仍通过 `task_get` 读结果。

### 6.4 个人层（MAIN/WORKER）

只在 `responseStyle != CONCISE || language != FOLLOW || formatting != MINIMAL || instructions` 非空时注入。一旦注入，完整写出当前三项，避免只改风格时其他项回落到模型默认：

```text
## 个人偏好
以下偏好优先于公共层的风格与语言（无论是否覆盖）；不能改变平台固定事实。

- 回答风格：标准。简单问题 2–5 句；复杂任务不超过 15 行；结论先行，依据最多 5 条。
- 语言：中文。正文、进度、结论、结果摘要固定用中文；代码、命令、路径保持原样。
- 格式：极简。不主动使用 Markdown 标题、加粗、表格；默认不用项目符号；正文用短段落，必须并列时用 1) 2) 3)。
- 用户补充：<instructions>
```

三档文本：

| 维度 | 值 | 注入文本 |
|---|---|---|
| 风格 | `CONCISE` | 简单问题 1–3 句；复杂任务不超过 8 行；结论 → 依据 → 下一步 |
| 风格 | `STANDARD` | 简单问题 2–5 句；复杂任务不超过 15 行；结论先行，依据最多 5 条 |
| 风格 | `DETAILED` | 按需展开，结论先行；不重复、不堆过程 |
| 语言 | `FOLLOW` | 跟随用户最新一条消息的语言（与公共层一致） |
| 语言 | `ZH` | 正文、进度、结论、结果摘要固定中文；代码/命令/路径保持原样 |
| 语言 | `EN` | 正文、进度、结论、结果摘要固定英文；代码/命令/路径保持原样 |
| 格式 | `MINIMAL` | 不主动使用标题/加粗/表格；默认不用列表；正文用短段落；并列用 `1) 2) 3)`；用户明确要求时可使用 |
| 格式 | `STANDARD` | 允许小标题、列表，必要时表格；仍遵守风格档长度 |

- SUBAGENT 不注入个人层（C1）。
- 自由文本为空时不写“用户补充”行。

### 6.5 默认层覆盖

- `commonPrompt` 非空 → 替换公共层文本；否则内置 `COMMON_TEXT`。
- `mainPrompt` / `workerPrompt` / `subagentPrompt` 非空 → 替换对应角色层；否则内置 `ROLE_TEXT[role]`。
- 覆盖文本只替换职责说明，不替换固定事实层、项目层或个人层。
- 覆盖文本仍受个人偏好约束（顺序在覆盖之后）。
- 空白覆盖按“未设置”处理；`恢复默认` 在 UI 里清空字段，保存后回到内置。

## 7. 界面接线

### 7.1 设置分区

- `moss-workbench-client` 在客户端 `apply` 里先 `ctx.slots.inject('settings.section', ...)`，再注册：
  ```js
  ctx.slots.inject('settings.section', () => ctx.slots.register({
    name: 'settings.section',
    id: 'moss-preferences',
    order: 20,
    label: () => '偏好',
  }, PreferencesSection))
  ```
  需要图标时另注册 `settings.section.icon`（id 与分区一致），不把图标塞进 section 选项。
- 使用宿主设置壳：桌面 824×800、左侧 212px 导航；窄屏全屏、横向导航。组件内部单列、最大宽度约 640px，字段顺序与 [interface.md](interface.md) 一致。
- 注册不需要新侧栏行；入口仍是左下角设置。
- 窄屏由宿主设置壳统一处理，组件不另写移动端页面；`moss-mobile-ui` 只需确认新分区在窄屏导航里可点、字段可编辑，不新增路由。

### 7.2 偏好组件状态

- 挂载时 `mossWorkbench.getPreferences()`；加载中字段禁用，顶部 `正在读取偏好…`。
- 读取失败：错误条 `无法读取偏好，已使用默认值。` + `重试`；字段用默认值仍可编辑，保存会覆盖。
- 本地状态包含三项枚举、`instructions`、四个覆盖文本；任何改动置 dirty，启用 `保存`。
- `保存` → `mossWorkbench.savePreferences(snapshot)`；按钮 `保存中…`；成功提示 `偏好已保存`，失败错误条并保留输入；成功时清除读取失败错误条。
- `取消` → 回到最近一次读取/保存的快照，清 dirty 与保存错误；读取失败提示保留，不写 Control。
- 高级四项：默认折叠；展开后 `自定义` 用 `mossWorkbench.getPromptDefaults()` 预填该层内置文本再显示 textarea，`恢复默认` 清空该项并收起；固定提示“当前角色”和“可见工具”由系统注入。
- 8000 字符计数；超长时计数变红、显示 `最多 8000 字符`、禁用保存。项目提示词同样不设浏览器 `maxLength`，超长时禁用创建/保存并提示。
- 宿主设置壳没有关闭拦截 API：关闭分区会丢弃未保存修改；dirty 时注册 `beforeunload`，刷新/关闭页面由浏览器提示。已在 [interface.md](interface.md) 明示这个限制。

### 7.3 项目提示词

- `createTask` / `updateTask` 的请求对象增加 `instructions`；Host 服务转发到 Control。
- 新建项目弹窗在“项目描述”后增加多行输入，占位、计数与提示按界面说明。
- 项目详情增加“项目提示词”块；无内容显示 `未填写`。桌面点详情顶部 `编辑配置` 内联编辑描述和项目提示词，不另开编辑弹窗；移动端项目详情只读。
- 详情拉取失败（`detailError`）时不把未知的 `instructions` 当空串提交；保存只发送已加载的字段，避免清空已保存内容。
- 创建/更新成功后，Host `setTask(saved)` 更新缓存；无需重新拉全量。

### 7.4 Remote 方法

客户端与 Host 的 `workbenchDescriptors` 同步增加：

- `getPreferences()`
- `savePreferences(SavePreferencesRequest)`
- `getPromptDefaults()`：直接读 `mossPromptData.defaults()`，不走 Control。

Host 实现：

```js
async getPreferences() {
  return controlRequest('GET', '/moss/web/preferences')
},
async savePreferences(request) {
  const saved = await controlRequest('PUT', '/moss/web/preferences', request)
  ctx.get('mossPromptData')?.setPreferences(saved)
  return saved
},
async getPromptDefaults() {
  return ctx.get('mossPromptData')?.defaults() ?? null
},
```

`createTask/updateTask` 在 Control 返回后调用 `ctx.get('mossPromptData')?.setTask(saved)`。

## 8. 失败与兼容

| 情况 | 行为 |
|---|---|
| Control 不可达（启动） | 缓存保持默认；偏好/项目层不注入；角色与固定事实仍工作；warn 一次 |
| Control 不可达（保存） | UI 显示 `保存失败，请重试。`；缓存不更新，不出现“界面已保存但模型没收到” |
| 偏好行不存在 | 返回默认对象；不写空行 |
| 偏好字段非法 | 400；不写入任何字段（整份 PUT 原子） |
| `prompt-context` 返回非法 JSON | 保留旧缓存；warn |
| Task 缓存缺失 | 项目层为空；`ensureTask` 单条补齐；失败只记 debug |
| 角色未知（PENDING） | 固定事实/项目层/个人层都为空；公共层照旧 |
| `mossPromptData` 缺失 | 运行时插件与任务工具的空调用 no-op；提示词用默认值 |
| 覆盖文本为空 | 按内置默认处理；不生成空 section |
| v24 遗留数据 | `tasks.instructions` 为 NULL；偏好无行；行为不变 |
| Host 重启 | 重新 `refresh()`；数据库是权威 |

兼容性：目标 DSH `0.2.3-alpha.3`；`systemPrompt.section`、`settings.section`、`typert` 都是现有公开面。若 `settings.section` 注册变化，按 DSH 迁移说明调整，不 fork。

## 9. 安全

- 偏好按 `(tenant_id, principal_id)` 读写；请求不能指定 Principal，跨 Principal 不可见。
- 偏好与项目提示词只进入模型上下文，不作为授权依据；工具面仍由 `moss-role-tools` + `restrict` 决定，文件隔离仍由 Principal UID + POSIX 权限决定。
- 固定事实层不可覆盖，防止用户删掉“当前角色/可见工具”后模型误判工具面。
- 项目提示词只注入 WORKER；MAIN/SUBAGENT 看不到，避免跨角色污染。
- 自由文本不扫描密钥；UI 给“不要放密钥或生产凭据”提示（PRD“不做”已记录）。
- 日志不打印偏好/项目提示词正文；只记录长度、字段名与错误码。

## 10. 测试策略

| 层 | 测什么 | 文件 |
|---|---|---|
| 单元 | 偏好枚举/长度/空白归一/默认对象 | `core/domain` 测试 |
| 单元 | 偏好服务 get/save/upsert、Principal 隔离 | `PromptPreferencesServiceTest` |
| 契约 | JDBC/内存 store 同行为；V9 迁移后 `tasks.instructions` 存在、旧数据可读 | `StoreContractTest`、`PostgresMigrationTest` |
| 单元 | Control GET/PUT 校验、完整替换、默认回退、prompt-context 形状与跨 Principal 隔离 | `MossWebControlTest` |
| 单元 | Task `instructions` 创建/更新/清空/超长；task 工具与 API 一致 | `TaskServiceTest`、`moss-task-tools` 测试 |
| 单元 | 提示词装配：五层顺序、覆盖、固定事实、项目仅 WORKER、个人仅 MAIN/WORKER、默认无个人层 | `moss-session-prompt.test.mjs` |
| 单元 | 缓存：refresh 成功/失败、setPreferences/setTask、偏好与 Task 代数守卫、Task id 解析 | 同上（whenLoaded 1500ms 超时分支未覆盖） |
| 集成 | 保存偏好后同一会话下一步生效；保存项目提示词后 Worker 下一步生效 | 真实 Host 走查 |
| 界面 | 设置分区、字段、校验、恢复默认、项目弹窗/详情 | 浏览器走查 |
| 回归 | v24 角色/工具面/默认回答契约不变 | `node --test` + `mvn verify` |
| 文档 | 相对链接 | `scripts/check_docs.py` |

详细用例映射见 [test-plan.md](test-plan.md)。

## 11. 部署与回滚

- 迁移 `V9` 随部署执行；只加表/列，不回填，不锁旧行。
- Host 刷新 profile 后加载新插件版本；数据库是偏好权威。
- 回滚应用版本可保留 `V9`（新表/列对旧代码无影响）；若必须回滚迁移，先导出偏好与项目提示词，再删列/表。
- 上线后检查：
  1. 设置 → 偏好能读默认值并保存；
  2. 简单问题在 `CONCISE` 与 `DETAILED` 下长度不同；
  3. 项目提示词只影响 Worker，不影响 MAIN；
  4. 覆盖 MAIN 角色层后固定事实仍在。

## 12. 风险

| 风险 | 影响 | 缓解 |
|---|---|---|
| 同步装配读不到最新偏好 | 保存后下一步仍用旧值 | 保存路径写回 Host 缓存；`prompt-context` 启动/周期刷新 |
| 外部直接改 Control | Host 缓存最多滞后 60 秒 | `agent/pre-step` 周期刷新；文档注明 UI 是即时路径 |
| 覆盖文本删掉关键工具说明 | 模型不会调用工具 | 固定事实层单独注入；测试 T7 |
| 项目提示词过长/注入冲突 | 上下文膨胀、指令冲突 | 8000 上限；优先级写进固定事实层；测试 T10 |
| 项目层重复 brief | token 增加 | 只注入标题/描述/项目提示词；Worker brief 仍自包含 |
| 默认 MINIMAL 与 v24 文本不同 | 回归误判 | 未定制时不注入个人层；A13 按行为与装配断言 |
| 设置分区在窄屏不可见 | 移动端无法编辑偏好 | 复用宿主设置壳；窄屏走查 T12 |

## 13. 技术设计结论

1. 偏好与项目提示词进数据库；Control 暴露偏好、提示词上下文和 Task `instructions`。
2. Host 用 `mossPromptData` 同步缓存；保存路径主动写回，启动/外部变更走 `prompt-context` 刷新。
3. 提示词五段：公共、角色、固定事实、项目（仅 WORKER）、个人（MAIN/WORKER）；固定事实不可覆盖。
4. 默认层覆盖只替换职责文本；未定制时不注入个人层，保持 v24 行为。
5. 设置面板复用宿主 `settings.section`；项目提示词只桌面编辑，移动端只读。
