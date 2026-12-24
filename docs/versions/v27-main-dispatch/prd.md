# v27 主会话调度台 · 需求

> 状态：需求定稿（2026-12-13，第 1 关）。

## 用户与场景

一个人同时推进多个项目：调研、写作、代码、运营。每个项目下有多条会话，各自带着上下文。

- **现在**：用户在主会话里提需求，主会话要么直接回答，要么新建项目；想接着之前的工作，只能自己在项目树里找会话、切过去、再打一遍要求。会话一多，找不到“上次那个”的成本比重新说一遍还高。
- **项目太重**：新建项目要填目标、验收、提示词三个字段，哪怕只是临时归类也要面对一张表单；想清理时只有归档，入口也不明显，项目列表越来越重。
- **期望**：主会话能看见“每个项目、每条会话在干什么、在等什么”，在把握足够时直接把延续性需求发回正确的会话，不用每次确认；不确定时才问。项目只是一个轻文件夹，名称必填，描述和提示词可选；建错了能低成本收起来。

## 范围

### 做

1. **项目模型收敛**：`Task` 从 `title / goal / acceptance / instructions` 收敛为 `title / description / instructions`。描述承接原来的目标与验收；新建只要求名称。V10 迁移把旧数据回填进描述，旧列保留一个版本。
2. **项目管理**：新建、编辑、详情、列表、搜索都改用描述；增加归档/恢复入口。空项目可直接归档；有会话或结果包先确认；有运行中会话拒绝；不做硬删除。
3. **主会话路由**：MAIN 按“直接回答 / 子代理 / 接续 / 同项目新会话 / 新项目”五类判断。新增 `session_overview` 读会话摘要，新增 `session_continue` 做窄接续，新增 `session_stop` 用于误派纠正；`message_agent` 收窄为只给子代理用。接续按证据门槛自动发送，多候选或弱关联才问。
4. **会话摘要**：每条会话给标题、状态、是否在跑、最后活跃、最新结果包的结论/待决问题/下一步；没有结果包时用最近一次助手结论。摘要派生，不建表；每项目默认 3 条，每条摘要 ≤200 字。
5. **接续（V1，证据门槛自动）**：用户点名项目/会话，或请求正好对上某个会话的待决问题/下一步且候选唯一时，直接发送；多候选或只有主题相似时先问；没有候选建议新建，不硬塞。消息带关联理由；worker 收到后先判断归属，不属于就停止且不调用工具。发送后主会话点名项目、会话和理由；用户说“不是这个”时停止目标会话、记录误派并重新路由。一轮最多一次，不自动续派。
6. **可见面**：工作台复用现有 running 显示进行中；结果走结果包和待处理；目标会话里“来自主会话”的消息有来源标记；用户可进入会话、可停止。
7. **审计**：新增 `SESSION_CONTINUED` 事件，记录来源、目标、requestId、依据（`EXPLICIT`=点名或用户在多候选里选定；`STRONG`=唯一强关联）、消息预览；通过校验的停止尝试记 `SESSION_CONTINUE_REJECTED`，payload 带 `stopped`。接续不走 DSH 原生审批。
8. **界面**：新建项目弹窗、项目详情、归档入口、搜索；移动端沿用 v25 的粗指针规则（不显示项目提示词编辑）。
9. **文档**：ADR 0029；架构总览与代码地图同步。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 全自动弱关联/多候选（不问直接选一个发） | 误派概率最高；V1 只在有具体关联且唯一时自动，弱关联/多候选先问 | 证据门槛与纠正数据证明可靠后 |
| 每个会话首次续接确认（per-session trust） | V1 先靠证据门槛；需要时再加信任渐进 | 用户反馈自动太激进时 |
| 聊天内接续确认卡 | 要改 DSH 聊天渲染，成本高于收益；V1 不确定时用对话问 | V2 需要更轻的确认形式时 |
| 完成后自动唤醒主会话汇报 | 会形成反向 agent-to-agent 和额外成本；先靠结果包与待处理 | V2/V3 有真实反馈需求时 |
| 一次向多个会话并行下发 | 成本与失控风险高；V1 一轮一次 | 用量证明需要并行时 |
| 硬删除项目 | 级联会话、文件、结果包、待处理，属于破坏性操作 | 单独一版，带软删除与审批 |
| 项目合并 | 不是当前痛点；归档已能清理列表 | 重复项目成为主要问题时 |
| 读取会话全文做路由 | 上下文与隐私成本高；摘要是更便宜的信号 | 摘要不够用时，先补“最近用户消息” |
| 向量/全文检索 | v27 规模不需要 | 项目/会话数量明显增长后 |
| 会话级提示词 | 与项目层/个人层冲突，v25 已排除 | 有明确需求时 |
| 跨 Principal 共享项目/会话 | 现有归属模型不变 | 多 Agent 组织落地时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/domain/Task.java` | 是（domain） | Control、JDBC store、测试 |
| `core/domain/SessionEventType.java` | 是（domain 事件白名单） | runtime 插件、Control、测试 |
| `core/application/TaskService.java` | 否（application） | Control |
| `core/adapters/postgres`（V10 与 JDBC 映射） | 否 | 部署、PG 用例 |
| `core/harness/MossWebControl.java` | 否（Control API） | DSH 插件、工作台 |
| `web/src/moss-task-tools.mjs` | 否 | MAIN 工具面 |
| `web/src/moss-session-tools.mjs`（新增） | 否 | MAIN 工具面 |
| `web/src/moss-agent-tools.mjs` | 否 | MAIN / WORKER 工具面 |
| `web/src/moss-role-tools.mjs` | 否（角色工具目录） | 所有会话 |
| `web/src/moss-session-prompt.mjs` | 否（影响所有会话） | 所有会话 |
| `web/src/moss-workbench-client/client.js` | 否（工作台界面） | 桌面/移动用户 |
| `docs/versions/v27-main-dispatch/*` | 否 | 交付文档 |
| `docs/decisions/0029-*.md` | 否 | 决策记录 |
| `docs/architecture/overview.md`、`code-map.md` | 否 | 架构事实 |

`core/application/port` 预计调整 `KernelPort.stop` 的返回值，并给 `SessionEventStore` 增加 `latestOfType`；不新增端口。若技术设计需要新端口，先在第 3 关标出并按共享面处理。

## 多面对应

| 操作 | 界面 | DSH 工具 | Control API |
|---|---|---|---|
| 新建项目 | 新建项目弹窗 | `task_create` | `POST /moss/web/tasks` |
| 编辑项目 | 项目详情内联编辑 | `task_update` | `PATCH /moss/web/tasks/{id}` |
| 归档 / 恢复 | 项目行菜单、详情 | `task_update`（`archived`） | `PATCH /moss/web/tasks/{id}` |
| 看会话摘要 | 工作台项目树 / 进行中 | `session_overview` | `GET /moss/web/overview` |
| 接续会话 | 主会话对话（自动 + 事后告知） | `session_continue` | 发送前校验走 Control 派生视图 |
| 纠正误派 | 主会话对话（“不是这个”） | `session_stop` | Control 按 sessionId 的停止入口 |
| 看进度 | 工作台进行中、项目详情 | `task_get` | `GET /moss/web/tasks/{id}` |
| 看结果 | 待处理、结果包 | `task_get` / `attention_list` | `GET /moss/web/results/{id}`、`/moss/web/attention` |
| 移动端 | 项目详情只读，提示词编辑隐藏 | 同一 API | 同一 API |

## 验收与指标

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | `Task` 对外只有名称、描述、提示词；goal/acceptance 不再出现在 API、工具和提示词里；旧数据按“目标 + 验收”顺序回填描述，旧列保留；回退旧代码能读到迁移前旧数据的 goal/acceptance，V10 后新建项目的旧列为空 | domain/application/harness 测试 + PG 迁移用例；检查响应字段与提示词文本 | T1 |
| A2 | 新建项目只传名称成功；描述、提示词可省略；缺名称，或描述/项目提示词超过 8000 字符被拒绝并给出错误码 | 工具与 Control 契约测试 | T2 |
| A3 | WORKER 提示词含标题、描述、项目提示词；空描述/空提示词不产生空占位；MAIN 不注入项目提示词；固定事实优先级不变 | 提示词装配测试 + 本地首帧检查 | T3 |
| A4 | MAIN 能按五类形态判断：直接答、子代理、接续、同项目新会话、新项目；点名或唯一强关联时自动调用 `session_continue`，多候选/弱关联先问，无匹配建议新建 | 提示词判断用例 + 本地走查 | T4 |
| A5 | 自动接续后目标会话收到以“来自主会话”开头、带关联理由的消息并继续执行；主会话回复点明项目、会话和理由；`SESSION_CONTINUED` 落库 | 插件/Control 测试 + 本地真实 Host 走查 | T5 |
| A6 | 已结束、正在跑、已归档、非直接子级、投递失败各自返回明确错误，且不静默成功 | 工具与 Control 错误路径测试 | T6 |
| A7 | 工作台能显示进行中与会话状态；结果包/待处理可见；可从主会话进入目标会话；消息来源标记可见 | UI 测试 + 本地走查 | T7 |
| A8 | `SESSION_CONTINUED` 含来源、actor、目标、requestId、依据、消息预览；同一 requestId 不重复落库 | 事件测试 + PG 用例 | T8 |
| A9 | 空项目可直接归档；有会话或结果包先确认；有运行中会话拒绝；归档默认隐藏、可恢复；没有硬删除入口 | Control/UI 测试 | T9 |
| A10 | v25 偏好与默认层、移动端粗指针、既有项目/会话/结果包、子代理 `message_agent` 均不受影响 | 回归测试 + 本地走查 | T10 |
| A11 | worker 收到带关联理由的消息后先判断归属；不属于时回复“不属于本会话”并停止，不调用任何工具 | 提示词用例 + 本地走查 | T11 |
| A12 | 用户说“不是这个”后，主会话能停止目标会话的当前轮次、记录 `SESSION_CONTINUE_REJECTED`、重新路由或询问；误派不会继续执行（已排队的接续消息除外，stock `cancel` 固定 `keepInbox: true`） | 工具/Control 测试 + 本地走查 | T12 |

观测指标（不设数字门槛，只看是否可追踪）：`SESSION_CONTINUED` 按依据分布；worker 自检拒绝次数；用户停止或纠正误路由的次数。

## 依赖与前置

- ADR 0029 在第 3 关落地，记录项目模型收敛与主会话接续的取舍。
- Flyway V10；旧列保留一个版本，下个版本再删。
- DSH stock `sessionController.prompt` 可用；v20 的 `message_agent` 已在用同一接口。
- 目标会话可被主会话停止：Control 现有 cancel 只停身份自己的当前会话；Web Host 拓扑由插件调用 stock `sessionController.cancel({sessionId})` 停指定会话，再把结果交给 Control 记账。这是 A12 的前置。
- WORKER 提示词增加归属自检：收到“来自主会话”的消息，先确认是否属于本会话，不属于就停止且不调用工具。
- `TurnLedger.current(sessionId)` 作为“是否在跑”的权威；Control 与 Host 同进程。
- 结果包已有 `openQuestions` / `nextSteps`；`TURN_ENDED` 事件已带 `lastAssistantMessage`。
- v25 的提示词五层与固定事实优先级不变。
- 本机没有 Docker：PG 迁移与契约用例在本地记为“未执行”，由 CI 补；实现阶段不冒充通过。
- 共享面窗口：本分支占用 `core/domain`，同一时间不再开第二条改 Task/端口签名的分支。
