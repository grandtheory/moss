# v37 · Assignment 账本地基 · 测试方案

> 状态：第 4 关已过；测试与审计修复已同步（2026-12-24）。
> 关联：[`prd.md`](prd.md) · [`technical-design.md`](technical-design.md)

## 1. 测试范围与目标

验证 v37 的四个事实面：**委托创建幂等、投递事实、Report 归属与幂等、取消/派生/恢复**；同时验证**聊天流信封 block 展示层**（识别/回退、卡片渲染、折叠、复制、产物预览与多产物折叠），并保证旧 v27/v33/v34/v35 行为、读面与既有 UI 不回归。

不做：真实多节点 / WSS / Android / 通知策略 / 调度器 / 外部 A2A。

## 2. 测试层级

| 层 | 位置 | 覆盖 |
|---|---|---|
| 单元 | `core/harness/src/test/.../AssignmentServiceTest`、`core/application/src/test/.../AssignmentStageProjectorTest`、`core/domain/src/test/.../AssignmentReportKindTest` | 取消/ack/fail 不变式、派生阶段纯函数、六种 Report kind 枚举/映射、值对象校验（经服务/投影用例） |
| Store 契约（内存 + PG） | `core/harness/src/test/.../StoreContractTest` | `AssignmentStore` 的幂等、唯一约束、列表、更新、Report 追加 |
| 迁移 / PG 集成 | `core/harness/src/test/.../Postgres*Test` + Testcontainers PostgreSQL 16 | V13 空库/已有库（V12 旧行默认值）、列/索引/外键、重复迁移 |
| Control API | `MossWebControl` 单测 + 集成测试 | 创建/投递/报告/取消/查询/reconcile、鉴权与归属、旧接口 additive |
| Web 插件 / 工具 | `web/test/*.test.mjs` | `session_continue` / `session_spawn` / `session_dispatch` 前建账、Envelope 发送、Report 写入、取消/清队、runtime 事件归因 |
| 工作台展示层 | `web/test/moss-workbench-client.test.mjs` | userText rule 与 keyed renderer、普通文本回退、卡片渲染、折叠、复制正文、产物预览地址、多产物折叠、外壳重置 CSS |
| 回归 | 全量 `mvn verify` + `node --test web/test/*.test.mjs` | v27/v33/v34/v35 事件、报告、DORMANT、待处理、通知 |
| 文档 / 边界 | `python3 scripts/check_docs.py`、`ArchitectureTest`、`next_number.py` | 链接、依赖方向、ADR 编号（`next_number.py`）；V13 编号人工核对 |

## 3. 环境与命令

- 环境：JDK 25、Maven 3.9+、Node（web 测试）、Docker 29+（Testcontainers PG 16；无 Docker 时 PG 用例标记未执行，不冒充通过）。
- 常用命令（仓库根）：

```bash
python3 scripts/check_docs.py
mvn -B -f core/pom.xml verify
node --test web/test/*.test.mjs
```

- 若本机 Docker 不可用，记录为未执行；不得用内存测试替代 PG 迁移/唯一约束验收。
- 真实 DSH / 模型走查：`XIAOMI_API_KEY` 未设置时记录未执行，不阻塞单测与 PG 契约；真实 Host 走查由所有者提供环境。

## 4. 用例表

### 4.1 Store / 迁移

| ID | 用例 | 对应验收 | 预期 |
|---|---|---|---|
| T1 | `V13__assignments.sql` 在空库与含 v12 数据的库上迁移（含 `target=12` 后 history 仅含 12，再升至 13 且历史各版本仅一条）；旧 `tasks` / `sessions` 得到默认 `node_id='server'`（含旧 MAIN 与 worker 会话 `node_id` 持久化/保留），旧 `session_events` 得到默认 `source='SYSTEM'` 且 `assignment_id`/`message_id` 为空；`attention_items.assignment_id` 可空且外键指向 `assignments`；`session_events` / `assignment_deliveries` / `assignment_reports` / `assignments` 外键与 CHECK 定义存在 | A1 | 迁移成功；旧行可读；新列/约束/索引存在；重复迁移幂等 |
| T1b | 同 `(tenant, principal, requestId)` 幂等创建（内存顺序重复 + PG 唯一约束）；不同目标参数冲突；真正并发压测未做（见已知问题） | A1、A2 | 只有一条；一致参数返回已有；不一致报冲突 |
| T1c | `assignment_reports` 同 `(assignment_id, message_id)` 重复追加；同 Session 两笔 Assignment 各自 Report | A1、A4 | 不重复插入；互不覆盖 |
| T1d | 内存 store 与 PG store 跑同一 `AssignmentStore` 契约；会话 `node_id` 保存/adopt 往返与晚到 root 不覆盖；Report 六种 kind 追加/查询往返 | A1 | 行为一致；PG 用真实唯一约束 |

### 4.2 Control API / 领域

| ID | 用例 | 对应验收 | 预期 |
|---|---|---|---|
| T2 | `POST /assignments`：目标必须属于当前 scope、必须是 WORKER；`mode`、`title`、`requestId` 校验；`requestId` 重复返回已有 | A2 | 成功返回 assignment；越权/不存在 403/404；重复不新增 |
| T3 | Envelope v1 校验：字段完整；`kind=ASSIGNMENT/REPORT`；人类消息不带 envelope；`session_events` 写入 `assignmentId`/`source`/`messageId`；旧 9 参 `SessionEvent` 仍可用 | A3 | 字段/默认值正确；不复制正文 |
| T4 | `POST /assignments/{id}/reports`：正确目标 Session；错误 Session 拒绝；重复 `messageId` 幂等；`summary`/`artifact_refs` 存储；六种 kind（progress/waiting/ready/blocked/failed/dropped）枚举/终态映射；`AssignmentReportKindTest` 覆盖枚举，Store 契约追加并读回全部六种，PG 迁移断言 CHECK 包含全部六种（WAITING/READY/FAILED/PROGRESS 另有行为用例） | A4 | 归属正确、重复不覆盖；错误归属被拒；六种 kind 均被接受且索引/约束一致 |
| T5 | `latestReport` 与 `result_packs` 并存：旧 `/results` / `lastTurn` 读取不变；同 Session 多笔 Report 可从 Assignment 查询 | A4、A9 | 旧读面不变；新读面按 assignment 独立 |
| T6 | `POST /cancel`、`stopSession`（stopped）、`clearQueue`（queue-cleared）、prompt 失败（delivery-failed）：取消事实与原因；已终态不被影响；不删除事实；取消后同 Session 可新 Assignment | A5 | 取消原因正确；终态/Report 保留；新 Assignment 可创建 |
| T7 | Attention 关联：`assignment_id` 写入/读取；等待阶段派生；人类 turn `source=HUMAN` 不建 Assignment；Subagent 不建 Assignment；不新增待处理 UI | A6 | 关联可查；无 Assignment 的人类/子代理轮次保持旧行为 |
| T8 | 派生阶段纯函数：七种阶段的 fact 组合；取消/终态/等待/运行/投递/UNKNOWN 优先级；无 `status`/`stage` 列；同一事实变化后重算 | A7 | 阶段符合表；DB 无状态列 |
| T9 | `reconcile` / Host 重启：已终态不重复；dispatched 无 ack 且 lease 过期 → `UNKNOWN`；迟到 Report → `REPORTED`；不自动重发/改派；重复 turn/end 不重复 | A8 | 对账结果正确；无重复写入/唤醒 |
| T10 | 查询接口：按 id、requestId、dispatcher、target、task 过滤；跨 Principal/租户拒绝；`session_overview` / `session_detail` / `task_get` additive 字段不破坏旧字段 | A9 | 归属/过滤正确；旧字段兼容 |
| T11 | 内容边界：PG 表无 prompt/回复/思考/工具输出/完整 Report；`session_dispatch` plan 不落库；无 `assignment_events` 表；`attention_items` 只加关联 | A10 | 代码/迁移审查通过 |
| T12 | `ArchitectureTest`、PG 迁移、Store 契约全绿；`node_id` 默认 server；`attention_items.assignment_id` 外键 | A1、A11 | 构建通过 |
| T13 | 旧回归：v27/v33/v34/v35 的派发、回传、DORMANT、待处理、通知、`result_packs`、`lastTurn`；无数据库模式；`check_docs`；`next_number.py` | A11、A12 | 全绿；文档/编号正确 |

### 4.3 Web 插件 / 工具

| ID | 用例 | 对应验收 | 预期 |
|---|---|---|---|
| T14 | `session_continue`：先 POST Assignment 再 prompt；同 requestId 重试不重复 prompt；prompt 失败写 delivery failed + cancel delivery-failed；注册表带 assignmentId/messageId | A2、A3、A5 | 顺序/幂等/失败事实正确 |
| T15 | `session_spawn`：新会话取得 childId 后建 Assignment；spawn 失败不建或清理；首条 prompt 带 envelope | A2、A3 | 仅成功创建有 Assignment；信封字段完整 |
| T16 | `session_dispatch execute`：每个目标独立 Assignment；queue/skip/busy 分支正确；plan 不落账本；批次元数据仅在事件 payload；失败目标写 cancel | A2、A5 | 目标数与 Assignment 数一致；无 plan 表 |
| T17 | runtime plugin：`agent/inbox/claimed`/`pre-step` 按 requestId 匹配 origin；按 stock DSH 顺序（`turn/start` → `inbox.claim` → `pre-step` → `step/start` → `turn/end`）挂起并补发 TURN_STARTED，TURN_STARTED/TURN_ENDED 带 assignmentId/source/messageId 且顺序正确（含 TURN_STARTED 慢响应时 turn/end 等待、失败不产生 unhandled rejection）；人类直接轮 source=HUMAN；Subagent 不带 | A3、A6 | 事件归因准确 |
| T18 | `deliverTurnReport`：先写 Report（ready/failed）再唤醒 MAIN；重复 report/turn/end 幂等；Report 不覆盖同 Session 其他 Assignment；aborted/user、forked、stopped 不产生正常 Report；迟到 report 按 requestId 找回 assignmentId | A4、A5、A8 | 幂等/顺序/归属正确 |
| T19 | Attention：从主会话触发轮次创建 Attention 时带 assignmentId；人类直接触发/无 Assignment 时不伪造；待处理响应 additive `assignmentId` | A6、A9 | 关联正确；旧 UI 不破 |
| T20 | `stopSession` / `clearQueue` 插件的 `stopped`/`clearedQueue` 结果与 Control 取消事实一致；已 REPORTED 不受影响 | A5 | 结果/事实一致 |
| T21 | 无数据库模式 / 内存 store：MossAssembly 启动、Control API、插件基本链路不回归；日志无声明全文/密钥 | A11 | 功能可用；日志脱敏 |
| T22 | 工作台信封展示规则：只匹配「旧前缀 + 末尾 canonical `moss.agent.v1`」；前缀与 kind 一致；人类消息、旧前缀无信封、损坏/非 canonical、缺前缀/伪造 JSON 回退普通文本；节点展示字段与渲染/复制文本不含 `assignmentId`/`requestId`/`messageId`/内部 session id（隐藏路由字段 `artifactSessionId` 允许保留在节点数据中，但不渲染、不复制，并 trim）；REPORT 仅剥离发送方生成的头部 ID 行、尾部 `task_get` 提示及（信封 `artifacts` 非空时）尾部 `产物：` 生成块与其前导空行；正文中间/自带的产物列表、多空行、失败输出与总结保留；旧前缀多行字段/字段内 `】`/字段清洗兼容；裸产物路径补 `files/`、拒绝绝对路径/盘符（含 `./C:` 与反斜杠）/`..`/空段/换行与 Unicode 控制字符/孤立代理项；`sanitizeLegacyPrefixField` 清洗换行/控制字符/`｜`/`】`；fallback/摘要/状态/原因字段清洗控制字符并归一空白，fallback 标签清洗后比较与内部 ID 形状隐藏，合法 `t_shirt`/`s_plan` 等名称不被误隐藏；失败报告即使信封 `artifacts` 非空也保留 Worker 产物列表；`artifactTotal` 支持截断总数；`task_get` 后尾随空行移除 | A12、A13 | 匹配/回退、清洗与剥离符合规格；内部字段与非法路径不展示 |
| T23 | block 渲染与交互：ASSIGNMENT/REPORT/失败/中性状态卡片；长指派与长回报 12 行/1000 字符折叠、展开/收起（尾换行不计行，折叠时正文 `aria-hidden="true"`、展开移除）；纯图标复制只复制完整干净正文并切换对勾/提示、textarea 回退（readonly、fixed top/left 0、`finally` 移除与焦点恢复）；产物点击使用 trim 后 `fromSessionId` 构造 `dsh-resource://file/session/...` 地址调用 `sidebarRight.openResource`；slot `inject` 在服务缺失或 `openResource` 缺失、调用同步抛错/rejected Promise/返回 false 时均提示 `无法打开该产物`（宿主未提供 `sidebarRight` 依赖时插件不激活）；产物 5–20 项前 4 项 + 展开全部、20 项边界、>20 `等共 N 项`；`interactive:false` 单行紧凑预览；外壳重置 CSS 源级断言包含 user/steering（`.userStack` 实际容器、`display:contents` anchor 不承载宽度）与纯文本回退存在 | A13 | 结构、文案、边界与地址正确 |

## 5. 验收映射

| PRD 验收 | 用例 |
|---|---|
| A1 | T1、T1b、T1c、T1d、T12 |
| A2 | T1b、T2、T14、T15、T16 |
| A3 | T3、T14、T15、T17 |
| A4 | T1c、T4、T5、T18 |
| A5 | T6、T14、T16、T18、T20 |
| A6 | T7、T17、T19 |
| A7 | T8 |
| A8 | T9、T18 |
| A9 | T5、T10、T19 |
| A10 | T11 |
| A11 | T12、T13、T21 |
| A12 | T13、T22 |
| A13 | T22、T23 |

## 6. 通过门禁

- 第 5 关实现后：`python3 scripts/check_docs.py`、`mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs` 全绿（无 Docker 的 PG 项明确记为未执行，不能冒充通过）。
- 新 ADR 编号：本单元已占用 `0038`（`next_number.py --claim 0038` 现应返回已占用）；后续新 ADR 先用 `python3 scripts/next_number.py` 取号再 `--claim`。Flyway `V13` 编号由人工核对（`next_number.py` 只扫描 ADR）。
- 运行 `lijinzhao/code-audit` 一轮并复审修复；无未处理 blocker / high。
- 预发/真实 Host 的 UI 走查（含窄屏、明暗主题、真实产物预览与 steering 行）由所有者在部署前确认；若环境未就绪，在 PR 已知问题记录未执行，不以源级 CSS/单测冒充真实走查。
- PR 模板五节齐：改了什么 / 关卡清单 / 证据 / 没做什么 / 已知问题。
- 已知未执行项（如真实 DSH 模型走查、Docker 不可用）写进 PR 的已知问题/证据，不隐藏。

## 7. 证据与不冒充

- 单测/契约测试输出保存原始日志；PG 用例注明 Testcontainers 是否起得来。
- 真实 Host 走查若未执行，不写成已通过；记录环境缺失原因。
- 若 S1 Spike 尚未返回，envelope 多 text part 的 stock DSH 行为按本版单测固定；真实远端代理验证留给 S1/v38，并在 PR 已知问题注明。
- WORKER 提示词补「新建项目会话」初始任务归属澄清后，`prompts.md` 逐字同步单测通过；按 `web/test/prompt-regression-cases.md` 触发条件的最小集模型回归（P1/P3/P4）需真实本地 Host + 模型环境，未在本机执行时在 PR 已知问题注明。
- `requestId` 真正并发的 PG 压测未做（已覆盖内存/PG 顺序幂等与唯一约束）；属已知残余，多节点实现时补并发用例。
