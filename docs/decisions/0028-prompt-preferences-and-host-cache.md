# 0028 · 提示词自定义由 Control 存偏好、Host 缓存装配，固定事实单独注入

- 状态：接受（2026-12-13）
- 日期：2026-12-13
- 关联：[0027](0027-default-prompt-layers.md)、[v25 技术设计](../versions/v25-custom-prompts/technical-design.md)、[v25 需求](../versions/v25-custom-prompts/prd.md)、[0001](0001-security-boundary.md)、[0023](0023-session-role-tool-visibility.md)

## 背景

v24 把 Moss 产品层提示词固定成四段：公共层 + MAIN/WORKER/SUBAGENT 角色层，由 `moss-session-prompt` 通过 `systemPrompt.section` 注入。v25 要让 Principal 自定义：

- 个人偏好：回答长度、语言、格式、自由文本；
- 四个默认产品层的文本覆盖；
- 每个项目的项目提示词。

约束：

1. **装配路径是同步的**：DSH `PromptSection.text` 只接受字符串或同步函数，不能在每次组装时 `await` Control。
2. **Control 与 Host 是两个进程**：偏好存在 Control 的 PostgreSQL；Host 插件只持有 `MOSS_WEB_CONTROL_URL/TOKEN`。
3. **保存后下一步生效**：用户保存后不新建会话、不重启 Host。
4. **平台事实不可删**：用户可改职责说明，但不能删掉“当前角色 + 可见工具”；工具面仍由 `moss-role-tools` + `restrict` 执行。
5. **未定制不回归**：没有自定义时，v24 的角色、工具面和默认回答契约不变。

候选方案：

- **A**：`systemPrompt.section.text` 里直接查 Control。不可行，装配是同步的。
- **B**：Control 保存时把偏好写进 Host 可读的文件，插件每次同步读文件。跨进程、跨 UID，权限与竞态都难收口；也绕开了数据库这个唯一事实源。
- **C**：Host 维护内存缓存；保存路径经 Host Remote 写回缓存；启动/外部变更用 `GET /moss/web/prompt-context` 刷新。
- **D**：不做固定事实层，只靠角色层默认文本。用户覆盖后事实会被删掉，违反约束 4。

## 决定

采用 **C**，并新增固定事实层：

1. **数据**
   - 新增 `principal_prompt_preferences`，主键 `(tenant_id, principal_id)`；每段文本 ≤8000，空串归一为 `NULL`（= 内置默认）。
   - `tasks` 增加 `instructions`（≤8000）。
   - Flyway `V9` 只加表/列，不回填；无偏好行表示全部默认。
2. **Control**
   - `GET/PUT /moss/web/preferences`：按 Control 固定身份读写，完整替换语义。
   - `GET /moss/web/prompt-context`：Host 专用，返回偏好 + 该 Principal 全部项目的标题/目标/验收/项目提示词。
   - Task 的创建/更新/详情带 `instructions`。
3. **Host 缓存**
   - 新 `moss-session-prompt` 提供 `mossPromptData`：同步读偏好与 Task 元数据，`refresh()` 拉 `prompt-context`。
   - `moss-runtime-plugin.savePreferences` 在 Control 保存成功后 `setPreferences(saved)`；`createTask/updateTask` 与 `moss-task-tools` 在成功后 `setTask(saved)`。
   - `apply` 时刷新一次；`agent/created` 最多等 1500ms；`agent/pre-step` 超过 60 秒后台刷新。
4. **装配**
   - 顺序：stock → 公共层（默认/覆盖）→ 角色层（默认/覆盖）→ 固定事实 → 项目层（仅 WORKER）→ 个人层（MAIN/WORKER）。
   - 新增 `moss:session-facts`：平台生成，列出当前角色与 Moss 工具面，不可覆盖。
   - 项目层注入标题/目标/验收 + 项目提示词，只对 WORKER。
   - 个人层仅在至少一项非默认或有自由文本时注入；一旦注入，完整写出风格/语言/格式，避免只改一项时其他项回落。
5. **界面**
   - 复用宿主设置壳，在 `settings.section` 注册 `偏好` 分区；桌面与窄屏同一组件。
   - 项目提示词在新建项目弹窗与项目详情内联编辑；移动端只读。

## 理由

- **同步装配 + 异步权威**：缓存是唯一能在同步 section 里读到 Control 数据的方式；数据库仍是偏好与项目提示词的唯一事实源。
- **保存即时生效**：UI 与模型工具都经 Host，保存成功后在同一进程更新缓存，下一次装配立刻可见；不需要轮询或重启。
- **跨进程边界不变**：不让 Control 写 Principal 文件，也不让 Host 直连数据库；仍走已有的 service token + Control API。
- **事实不可删**：固定事实层与用户可编辑层分开，覆盖角色层不会删掉角色与工具面；工具面本身仍由 `restrict` 执行，提示词只是描述。
- **默认不回归**：未定制时个人层文本为空（section 仍注册）；固定事实层只增加平台事实描述，不改变工具与长度契约。
- **项目隔离**：项目提示词只注入 WORKER，MAIN 仍通过 `task_get` 读结果，避免主会话被项目指令污染。

## 后果

- 偏好与项目提示词成为数据库状态；备份/迁移随现有 PostgreSQL 流程。
- 外部直接调用 Control 修改偏好时，Host 缓存最多滞后约 60 秒；UI 路径即时。文档与测试按此口径。
- `Task` 记录与 `TaskService` 签名增加 `instructions`；Jdbc/内存 store、Control、Task 工具、客户端表单同步修改。
- `moss-session-prompt` 从纯静态插件变为带缓存与一次网络刷新的插件；网络失败只丢自定义层，角色/固定事实/默认层仍工作。
- 覆盖文本不参与权限判断；Tool Guard、Principal UID 与 POSIX 权限仍是安全边界（[0001](0001-security-boundary.md)）。
- 回滚应用版本可保留 `V9`；新表/列对旧代码无影响。若必须回滚迁移，先导出偏好与项目提示词。
