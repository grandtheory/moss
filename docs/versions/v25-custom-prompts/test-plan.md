# v25 提示词自定义 · 测试方案

> 状态：测试方案（2026-12-13，第 4 关；随技术设计一起看）。
>
> 输入：[v25 需求](prd.md)、[技术设计](technical-design.md)、[界面说明](interface.md)、[ADR 0028](../../decisions/0028-prompt-preferences-and-host-cache.md)。
>
> 证据目录：`docs/versions/v25-custom-prompts/evidence/`（实现后生成）。

## 1. 环境

| 项 | 要求 | 说明 |
|---|---|---|
| Node | 20+ | `node --test web/test/*.test.mjs` |
| DSH | 目标 `0.2.3-alpha.3`；本地证据 `0.2.3-alpha.2` | `systemPrompt.section`、`settings.section`；alpha.3 由预发补 |
| 真实 Host | `npx` + `XIAOMI_API_KEY` + 本地 profile | 验证“下一步生效”与角色隔离 |
| Java | JDK 25 + Maven 3.9+ | 领域/服务/Control/Task 变更 |
| PostgreSQL | 本地或 Testcontainers | V9 迁移与 JDBC store；Docker 不可用时 PG 用例标“未执行”，不冒充通过 |
| 浏览器 | Chromium | 设置分区、项目弹窗/详情、窄屏 |

## 2. 用例映射

| # | 需求 | 用例 | 期望 | 证据 |
|---|---|---|---|---|
| T1 | A1 | 领域/服务/契约：无行返回默认；保存后读取一致；两个 Principal 互不可见；PUT 完整替换 | 默认 `CONCISE/FOLLOW/MINIMAL`；跨 Principal 查不到；缺省字段回到默认 | `evidence/mvn-verify.txt` |
| T2 | A2 | 提示词断言 + 真实 Host：`CONCISE` / `STANDARD` / `DETAILED` 问同一个复杂问题 | 简洁 1–3 句/≤8 行；标准 2–5 句/≤15 行；详细按需展开；第一句都是结论 | `evidence/web-tests.txt`（装配）、`evidence/local-host-walkthrough-2026-12-13.md`（STANDARD 实时；CONCISE/DETAILED 仅装配） |
| T3 | A3 | 提示词断言 + 真实 Host：`FOLLOW/ZH/EN` | `FOLLOW` 跟随用户；`ZH` 即使英文提问也用中文；`EN` 反之 | `evidence/web-tests.txt`（装配）、`evidence/local-host-walkthrough-2026-12-13.md`（ZH/EN 实时） |
| T4 | A4 | 提示词断言 + 真实 Host：`MINIMAL` vs `STANDARD` 同一问题 | 极简不主动使用标题/加粗/表格（明确要求时可用），默认不用列表，并列时用 `1) 2) 3)`；标准允许小标题与列表；长度档不变 | `evidence/web-tests.txt`（装配）、`evidence/local-host-walkthrough-2026-12-13.md`（MINIMAL 实时；STANDARD 格式仅装配） |
| T5 | A5 | 装配断言 + Host：个人 `instructions` 在 MAIN/WORKER 首帧出现，SUBAGENT 不出现 | MAIN/WORKER 含原文；SUBAGENT 不含 | `evidence/web-tests.txt`（装配）、`evidence/local-host-walkthrough-2026-12-13.md`（MAIN/WORKER 首帧；SUBAGENT 仅装配） |
| T6 | A6 | Control + 装配：覆盖公共层、清空恢复默认；其他层不受影响 | 覆盖文本替换；置空后回到 `COMMON_TEXT`；角色层不变 | `evidence/web-tests.txt`、`evidence/mvn-verify.txt` |
| T7 | A7 | 装配 + Host 首帧：覆盖 MAIN 角色层为“自定义角色” | 覆盖文本生效；“当前角色：MAIN”与 Moss 工具面仍在固定事实层 | `evidence/web-tests.txt`（装配）；真实 Host 未执行 |
| T8 | A8 | API + 工具：`task_create`/`task_update`/`task_get` 带 `instructions`；空串清空；8001 字符拒绝 | 四处一致；清空后 `NULL`；超长 400 且不落库 | `evidence/web-tests.txt`、`evidence/mvn-verify.txt` |
| T9 | A9 | 装配 + Host：Worker 带项目提示词；MAIN 不带；标题/目标/验收始终在；保存后下一步生效 | Worker 项目层含四项；MAIN 无项目层；修改后下一次 Worker 步骤读到新值 | `evidence/web-tests.txt`（装配）、`evidence/local-host-walkthrough-2026-12-13.md`（Worker 首帧含四项、MAIN 无项目层；编辑后下一步未覆盖） |
| T10 | A10 | 装配：固定事实 > 角色职责 > 项目 > 个人 > 公共层 | 冲突文本按顺序与“优先于”说明生效；固定事实不被覆盖 | `evidence/web-tests.txt` |
| T11 | A11 | 失败路径：Control 不可达、`prompt-context` 非法 JSON、偏好行缺失、Task 缓存缺失、PUT 保存失败 | 读取失败回退默认、会话继续、记录 warn/debug；保存失败 Control 报错且缓存不更新（UI 错误条由 T12 覆盖；保存失败界面仍未覆盖） | `evidence/web-tests.txt`、`evidence/mvn-verify.txt` |
| T12 | A12 | 浏览器：设置 → 偏好；保存/取消/恢复默认/超长/读取失败；项目新建/详情编辑；窄屏 | 字段、状态、计数、错误条与 [interface.md](interface.md) 一致 | `evidence/local-host-walkthrough-2026-12-13.md`（保存/取消/高级/超长/项目/粗指针；读取失败与保存失败未覆盖） |
| T13 | A13 | 回归：不设置任何偏好，跑 v24 用例 | 角色工具面、默认简洁契约、项目/会话/结果包不变；个人层为空 | `evidence/web-tests.txt`、`evidence/mvn-verify.txt` |

## 3. 单元测试

### 3.1 领域与服务（Java）

`PromptPreferencesTest`：

- 默认对象：`CONCISE/FOLLOW/MINIMAL`、文本全 `NULL`、`updatedAt=null`。
- 枚举字段非空；Control 的字符串解析由 `MossWebControlTest` 覆盖。
- 每段 8000 通过、8001 拒绝；空白文本归一为 `NULL`。
- 构造器拒绝空 tenant/principal。

`PromptPreferencesServiceTest`：

- 无行 `get` 返回默认；`save` 后 `get` 返回保存值（含 `updatedAt`）。
- 同一 Principal 重复保存是 upsert；不同 Principal 互不影响。
- PUT 完整替换由 `MossWebControlTest` 覆盖：第二次省略 `instructions` 后为 `NULL`。

`TaskServiceTest`：

- `create` 带/不带 `instructions`；`update` 修改与清空；超长拒绝。
- 归档项目仍不能改内容字段。

`StoreContractTest`：

- `JdbcPromptPreferencesStore` 与内存实现在同一套契约下行为一致。
- `PostgresMigrationTest` 断言 V9 后 `tasks` 有 `instructions` 列；偏好表为空时默认读取正常。

### 3.2 Control（Java）

`MossWebControlTest`：

- `GET /moss/web/preferences` 默认形状；`PUT` 保存后 `GET` 一致。
- 非法枚举/超长返回 400 与 `E_PREFERENCE_FIELD` / `E_PREFERENCE_TOO_LONG`；未装配偏好服务返回 503。
- `GET /moss/web/prompt-context` 只含当前 Principal 的偏好与 Task；非 GET 返回 405；不泄露会话/结果包。
- Task `POST/PATCH` 带 `instructions`；`PATCH ""` 清空；详情带字段，列表摘要不带。
- PUT 完整替换：第二次省略文本字段后回到默认。
- 跨 Principal：另一个身份读不到前一个的偏好与 Task。

### 3.3 插件（Node）

`moss-session-prompt.test.mjs`：

- 五个 section 的名称、顺序（+100/+200/+210/+220/+230）、`interpolate:false`。
- 无自定义：公共层=`COMMON_TEXT`，角色层=`ROLE_TEXT[role]`，固定事实含角色与工具，项目/个人层为空；个人层 section 仍注册、文本为空。
- 公共层覆盖：只替换公共层；其他层默认。
- 角色层覆盖：MAIN/WORKER/SUBAGENT 各自只影响自己；固定事实仍含角色与工具名。
- 项目层：WORKER 有 Task 时含标题/目标/验收/instructions；MAIN/SUBAGENT 返回空；Task 缺失返回空。
- 个人层：MAIN/WORKER 在任一非默认或 `instructions` 非空时注入三项 + 补充；SUBAGENT 返回空；全默认返回空。
- 角色未知：固定事实/项目/个人层为空；公共层仍注入。
- `mossPromptData` 缺失/抛错：只丢自定义层，不阻断装配。
- 8000 字符边界与换行保留。

`moss-session-prompt.test.mjs`（缓存部分）：

- `refresh` 成功替换偏好与 Task；失败保留旧缓存并 warn；非法 JSON 不替换；失败后下一步不立即重试。
- 请求期间有本地保存时，旧响应不能覆盖新缓存；偏好与 Task 分开判断。
- 部分响应（缺 `preferences` 或 `tasks`）不会清空另一部分缓存。
- `setPreferences`/`setTask` 立即生效，不触发网络。
- `whenLoaded` 在成功/失败后都 resolve；`agent/created` 最多等 1500ms（1500ms 超时分支未覆盖）。
- `taskId` 从 cwd 解析：`tasks/t_x`、分支 cwd、越界路径、无 cwd。
- cwd 不在 `tasks/` 下时，`agent/created` 从 `/moss/web/session/{id}/project` 取 taskId 并补详情。
- `agent/pre-step` 60 秒成功节流、失败 15 秒后重试（用假时钟覆盖窗口）。
- 配置了非法 Control URL 时 warn，不静默当作默认。
- `defaults()` 返回四层内置文本，供界面预填。

`moss-runtime-plugin.test.mjs`：

- `workbenchDescriptors` 含 `getPreferences`/`savePreferences`/`getPromptDefaults`。
- 保存成功后调用 `mossPromptData.setPreferences`；失败不调用。
- `getPromptDefaults` 读取 `mossPromptData.defaults()`。
- `createTask/updateTask` 转发 `instructions` 并调用 `setTask`；详情失败时不让列表摘要覆盖完整字段。

`moss-task-tools.test.mjs`：

- `task_create` 接受 `instructions` 并转发；`task_update` 支持修改/清空；`task_get` 透传 `instructions`；超长由 Control 拒绝。
- 成功后调用 `mossPromptData.setTask`；缓存缺失时 no-op。

`moss-workbench-client.test.mjs`：

- 客户端 descriptor 与服务端一致。
- 设置分区注册：id/order/label/inject（load/save/defaults）。
- 偏好组件的读取/保存/超长/取消等交互未做组件级单测；由浏览器走查 T12 覆盖（见 `evidence/local-host-walkthrough-2026-12-13.md`）。

## 4. 真实 Host 走查

准备：本地 profile 安装 v25 插件，启动 Host，打开主会话。

1. **默认不回归**：不设置偏好，问“用一句话说明你能做什么”。确认中文、1–3 句、第一句是结论；首帧没有个人层。
2. **风格**：设置 `STANDARD` 后问一个复杂问题；确认简单问题 2–5 句、复杂任务不超过 15 行，结论先行、依据最多 5 条。再切 `DETAILED`，确认按需展开、不重复过程。
3. **语言**：`ZH` + 英文提问；确认正文中文。`EN` + 中文提问；确认正文英文。
4. **格式**：`MINIMAL` 问“比较 A/B 并给建议”；确认不主动用标题/加粗/表格，默认不用列表，必须并列时用 `1) 2) 3)`；再明确要求“用表格对比”，确认可用表格。切 `STANDARD` 重问；确认允许小标题与列表，长度仍受风格档限制。
5. **个人提示词**：写“每条回答结尾加一行‘来源：…’”；确认 MAIN 与 Worker 都有，SUBAGENT 没有。
6. **公共层覆盖**：把公共层改成“只用一句话回答”；确认 MAIN/WORKER 生效；清空后恢复默认。
7. **角色层覆盖 + 固定事实**：把 MAIN 层改成“你是测试角色”；确认首帧仍含“当前角色：MAIN”和工具面；模型仍能调用 `task_create`/`task_spawn`。
8. **项目提示词**：新建项目写“先列来源，再给结论”；从项目行起 Worker，确认首帧含项目层；主会话首帧不含。编辑后不重启，下一步 Worker 读到新值。
9. **项目提示词清空**：编辑为空；确认项目层只保留标题/目标/验收，提示词显示“未填写”。
10. **失败回退**：停掉 Control 或改错 URL，启动 Host；确认会话可建、默认层工作、日志 warn 一次；保存偏好显示失败且不更新界面缓存。

## 5. 界面走查

1. 左下角设置 → `偏好`：默认值、字段顺序、说明行、保存/取消按钮状态。
2. 读取失败：断开 Control 后打开；错误条 + 重试；字段仍可编辑。
3. 超长：粘贴 8001 字符到“我的提示词”、任一覆盖层和项目提示词；计数变红、保存/创建禁用。
4. 高级：四项默认 `使用内置默认`；点 `自定义` 预填当前文本并显示 `已自定义`；`恢复默认` 清空并收起；保存后重新打开状态一致。
5. 未保存关闭：改一项后点 `取消` 回到上次保存值；直接关闭分区则丢弃（宿主壳没有关闭拦截 API）；刷新页面时浏览器出现离开确认。
6. 项目：新建弹窗字段、详情 `编辑配置` 内联预填、详情展示/`未填写`；详情拉取失败时保存不改项目提示词。
7. 窄屏（<768px）：设置全屏、横向导航、`偏好` 可点、字段单列、保存可用；粗指针设备（≤1023px）项目详情只读。

## 6. 回归

- `node --test web/test/*.test.mjs`：全绿（角色工具面、task 工具、tool guard、workbench、提示词、运行时）。
- `mvn -B -f core/pom.xml verify`：全绿；PG/Testcontainers 不可用时明确标注 skipped。
- 浏览器回归：项目创建/编辑、`task_spawn` 审批、结果包、待处理、`schedule_*`、分支、断线恢复。
- v24 用例：默认层文本、角色工具面、PENDING 补分类不变。
- 文档：`python3 scripts/check_docs.py`。

## 7. 证据与判定

- 单元/契约证据按聚合文件留：`evidence/web-tests.txt`、`evidence/mvn-verify.txt`；真实 Host 与浏览器用例未执行时在 §8 单列，不伪造逐用例文件。
- 判定：T1–T13 全部通过，或未执行项明确标注原因；不允许把未执行写成通过。
- 第 6 关循环审计：用 `lijinzhao/code-audit` 跑到一轮无新的 blocker/high，再提 PR。

## 8. 实现后已执行（2026-12-13）

| 项 | 结果 | 证据 |
|---|---|---|
| 全量 Web 测试 | 158 pass / 0 fail | `evidence/web-tests.txt` |
| `mvn -B -f core/pom.xml verify` | BUILD SUCCESS；domain 18、application 17（1 skipped）、harness 300（32 skipped）、portal 94，0 fail | `evidence/mvn-verify.txt` |
| 文档链接 | 通过 | `evidence/docs-check.txt` |
| 改动范围 | 见 `evidence/diff-stat.txt`（只统计已跟踪文件，新增文件见同文件 status） | 同左 |
| 本地真实 Host 走查 | 已执行：偏好页、项目提示词、粗指针只读、MAIN/WORKER 首帧与回答行为（ZH/EN、MINIMAL、个人层与项目层） | `evidence/local-host-walkthrough-2026-12-13.md` |
| 仍未覆盖 | SUBAGENT 实时首帧、Control 读取失败/保存失败界面、CONCISE/DETAILED 与 STANDARD 格式实时回答、角色层覆盖实时首帧、编辑项目提示词后同一 Worker 下一步 | 预发补 |
| PostgreSQL 迁移/契约 | 未执行：本机没有 Docker；CI/预发补 | — |
