# v34 · 主会话调度升级与会话生命周期修正（需求）

> 状态：已确认（2026-12-16 所有者确认；第 1 关锁定）。
>
> 前置：v33 已合并（`origin/main` `7e127de`）；v27 主会话调度台（`session_overview` / `session_continue` / `session_stop`）与 v33 完成/失败回传主会话已在生产可用（见 [v27 需求](../v27-main-dispatch/prd.md)、[v33 需求](../v33-session-report/prd.md)）。

## 用户与场景

- **谁在用**：Moss Web 里的个人使用者（主会话与项目会话的 owner）。他在主会话里同时推进多个项目：把活派给项目会话或子代理，查看谁在跑、谁需要自己决定，决定后继续派发或纠正。
- **场景**：用户只坐在主会话这一个入口里完成“看全局 → 派活 → 看进度 → 拍板/纠偏 → 收结果”。工作台项目树保留为浏览与审计入口，不再要求用户为了找一条活跃会话逐个项目展开、逐条滚动。
- **现在的问题**：
  1. 活跃会话的呼吸灯已经存在（`running` / `needs` / `done`），但藏在按项目分组的项目树和长列表里；用户在主会话工作时不知道后台哪条在跑、哪条刚完成、哪条等自己决定，容易反复催问。
  2. 主会话只能按项目读摘要（每项目默认 3 条、最多 10 条），没有跨项目按状态查看、单会话完整详情与下属子代理只读视图；派发每次新建会话都要逐条弹审批，不支持一次向多个会话/项目并行下发；停止不能撤回已排队消息；待处理只能看不能处理。
  3. **会话生命周期语义有缺陷**：DSH 在 Host 优雅停机、空闲回收（默认 8 小时）或部署重启时会对全部 root 会话发 `session/disposed`，插件上报后 Control 把 Moss ledger 里的会话写成 `ENDED`。之后主会话再调用 `session_continue` 时被 `dispatch-context` 的 `status === 'ENDED'` 挡回 `E_SESSION_ENDED`，即使 DSH 历史 JSONL 与产物都还在、重新 resume 就能继续。安静/空闲被误判成“已结束”，主会话只能建议“新开会话”，历史上下文被迫中断。
- **现在用什么替代**：用户手动展开项目树找活跃会话；主会话用 `session_overview` / `task_get` 查摘要；会话被误判 ENDED 时只能同项目新开会话重述上下文。

## 范围

### 做

1. **会话生命周期与可续性修正（状态语义）**
   - 明确区分两类状态：**运行态**（DSH / `TurnLedger` 的 `running` / 空闲安静）与**生命周期**（Moss ledger 是否可续）。安静/空闲不等于 ENDED。
   - **Host 回收/重启/停机导致的 `session/disposed` 不再把会话永久判成不可续的 ENDED**：历史与结果包仍在的会话，主会话仍可 `session_continue` 唤醒，由 stock `sessionController.prompt` 按持久化历史 resume；ledger 在会话被重新采纳时恢复为可续（ACTIVE）。
   - 正常一轮完成、被 `session_continue` 唤醒完成、被主会话/用户停止当前轮，都不结束会话；停止后仍可继续派下一轮。
   - 只有创建失败（`create-failed`）、历史不可恢复（`history-unavailable`）或 Moss 显式结束路径（如 MAIN 历史丢失时的 `/unresumable` 自结束、Control discard）等真实终态才返回不可续；主会话收到明确错误与下一步建议（同项目新开会话），不再把“休眠可唤醒”误报成“已结束”。（stock DSH 0.2.3-alpha.3 没有用户删除会话 API；`session/disposed` 不区分删除与回收，统一按可续休眠处理。）
   - 读模型能区分运行中、安静可续、休眠可唤醒与真正不可续；历史、结果包、`files/` 产物在不可续后仍可读（不删除）。
2. **侧栏「活跃」视图切换（交互在设计稿定稿）**
   - 在侧栏顶部工具条下方增加「全部 / 活跃 N」切换：选「活跃」时用跨项目平铺列表**替代**项目树显示活跃会话，选「全部」回到现有项目树；同一会话不在同一屏重复出现。
   - 直接复用现有产品状态与呼吸灯，不新增状态语义：需要你（`needs`，黄）→ 进行中（`running`，蓝呼吸）→ 本轮完成未读（`done`，绿）；同组按最近活跃倒序。
   - 每行复用现有单列表会话行形态：状态灯 + 会话名 + 项目名；点击直接进入会话；保留现有右键菜单；打开后绿色未读按现有 `seenDone` 清除并从活跃列表消失；没有活跃会话时不显示切换（只保留项目树）。
   - 原项目树保持完整与稳定顺序；活跃视图不把会话从项目里移走；取消状态变化时强制展开父项目的列表抖动。
   - **不在主会话入口增加全局状态汇总**（与侧栏重复，收敛为唯一状态面）。
3. **主会话全局视图与会话详情（看见）**
   - `session_overview` 支持跨项目按状态/项目筛选并返回计数：运行中、等待输入（待决问题）、需要处理（Attention/待审批/提问）、已完成未读、空闲、休眠可唤醒、不可续等；保留现有摘要字段（标题、最近结果包结论/待决/下一步、最近助手结论、最后活跃、`lastTurn`）。
   - 新增单会话详情读取（工具名在技术设计定）：返回所属项目、标题、生命周期与可续性、是否在跑、`lastTurn`、完整结果包摘要/产物/证据/待决/下一步、最近助手结论、最后活跃、当前关联的待处理事项，以及下属子代理只读列表。
   - **全树只读**：主会话能只读查看项目会话下的子代理（及活动状态）；控制仍只作用于直接子级，主会话不能直接停止孙级子代理（可停止其父项目会话或让父会话处理）。
4. **派发升级：方案级一次确认与并行/批量下发（派得动）**
   - 单条强关联接续保持 v27 规则：用户点名或唯一强关联时自动 `session_continue`，不额外确认；多候选/弱关联仍先问。
   - **新建项目会话、批量派发、一次向多个会话/项目并行下发**：主会话先给出「调度方案」（目标项目/会话、各目标的 brief 与关联理由、交付物、边界、并发/上限），用户在对话里确认一次后整批执行；拒绝则不创建、不发送。
   - 用方案级一次确认替代逐条 `session_spawn` 原生审批；单个方案可包含新建项目、在已有项目新建多条会话、并行接续多条已有会话。每目标消息自包含；执行结果按目标返回；部分失败不静默，明确失败目标与原因。
   - 每批派发有可追踪审计（方案、目标、依据、requestId/批次标识）；仍在同一项目/会话的权限与归属校验内。
   - 上限与并发：一次方案目标数有明确上限（具体数值见技术设计），超出要求拆分或先问；忙碌目标默认按方案选择排队或跳过，不强占/打断正在跑的轮次。
5. **控制与收口（管得住）**
   - `session_stop` 增强：停止目标会话当前轮；可选**清空已排队消息**，确保误派或排队中的接续消息不再启动；可选是否同时结束会话不在本版（见「不做」）。返回真实停止与清空结果；不结束会话，之后仍可继续。
   - 子代理控制：主会话（及项目会话）能停止自己的直接子代理；`subagent_list` 带活动状态；`wait_agent` 保持原生。
   - 待处理在主会话里闭环：用户在主会话回答目标会话的提问后，主会话把答案转达到目标会话并收口对应待处理；审批类事项在主会话展示详情，**只有用户明确同意/拒绝后**才路由决定，主会话不得代用户拍板、不得自行批准不可逆工具。
6. **提示词与文档同步**
   - MAIN 提示词补充：运行态/生命周期/休眠可唤醒的区别、跨项目总览与详情用法、方案级派发与单条自动接续的边界、全树只读/直接子级控制、待处理转达与审批确认规则；WORKER 提示词仅做必要补充（如被唤醒/接续的语义不变）。
   - 同步 `docs/versions/v24-prompt-layers/prompts.md`、`tool-catalog.json`、角色工具可见性、部署工具白名单（如有新工具）、架构文档与必要 ADR。
7. **验收与指标**：见下方验收表；观测指标记录方案审批结果、批量派发目标数与失败数、休眠会话唤醒成功数、待处理转达/审批路由次数。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 在主会话入口再加“进行中/待处理”全局汇总 | 侧栏已是唯一状态面，重复会形成两个事实面；已确认收敛到侧栏「全部 / 活跃」切换视图 | 不做 |
| 新增颜色/呼吸灯语义或独立“调度台”页面 | 复用现有 `running` / `needs` / `done` 与行样式，降低认知与实现成本；项目树仍是完整列表 | 现有灯无法表达关键状态且经真实使用证明时 |
| 自动弱关联/多候选直接派发 | v27 证据门槛；误派风险高 | 证据门槛与纠正数据证明可靠后 |
| 对每次完成/每次工具步骤都自动唤醒主会话，或新增中途 `progress` 上报/进度流 | v33 已对主会话触发的项目会话轮次完成/失败回传并唤醒；人触发轮次按 v33 不回传；进度感知由现有呼吸灯 + 活跃区 + 详情最近进度承担，控制成本与噪音 | 真实使用证明 v33 简报 + 详情仍不够时，再评估结构化 progress 与按需查询 |
| 主会话读取完整 transcript / 实时工具流 / 挂载上游 session-query | 简报、结果包、`lastTurn`、最近助手结论与活跃状态已够主会话决策；全文进入上下文成本高 | 简报字段被证明不够用时再另立 |
| 大范围会话整理（主会话改名、移项目、分支、结束、硬删除） | 本版聚焦调度与生命周期可续；工作台现有右键改名/分支/归档继续保留；硬删除是破坏性操作 | 有明确的“在主会话里整理会话”需求时单独设计 |
| 递归控制：主会话直接停止/管理项目会话下的子代理 | 用户已确认全树只读 + 直接子级控制；绕过父会话责任会制造第二套控制面 | 多级编排成为主场景时另立 |
| 项目/会话级定时调度（绑定 DSH `schedule_*`） | 与本次主会话调度闭环解耦；DSH schedule 没有 taskId 归属模型 | 有明确自动化/定时需求时 |
| 搜索/向量检索、会话历史全文搜索工具 | 当前项目/会话规模用状态筛选与列表足够；侧栏已有会话内容搜索入口 | 项目/会话数量明显增长或主会话查询成本变高时 |
| 自动重试、自动续派、主会话代替用户批准不可逆动作 | 保持用户拍板与可逆动作边界；误派可停可纠正 | 有明确自动恢复策略与授权模型后 |
| 跨 Principal / 多主会话 / 子代理深度 > 2 | 现有归属与安全边界不变 | 多 Agent 组织落地时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `web/src/moss-workbench-client/client.js`（侧栏「全部 / 活跃」切换视图、状态展示、会话直达；无后端新状态） | 否（工作台界面；当前无并行分支在用） | 桌面/移动 Web 用户 |
| `web/src/moss-session-tools.mjs`（`session_overview` 扩展、`session_detail`、`session_continue` 休眠可续、`session_stop` 清排队） | 否 | MAIN 工具面 |
| `web/src/moss-main-dispatch.mjs`（新增独立模块：`session_dispatch` 方案级派发、plan 草稿、并发池、审计） | **是**（新 Host 插件，profile 共用） | MAIN 工具面、Host |
| `web/src/moss-pending-interactions.mjs`（新增独立模块：`mossPendingInteractions` 桥、`attention_answer`/`attention_decide`） | **是**（新 Host 插件，profile 共用） | MAIN 工具面、待处理 hooks/approvals |
| `web/src/moss-task-tools.mjs`（保留 `session_spawn` 单条兼容、`attention_list` 等既有职责） | 否 | MAIN 工具面 |
| `web/src/moss-agent-tools.mjs`（`subagent_list` 状态、`subagent_stop`） | 否 | MAIN / WORKER 工具面 |
| `web/src/moss-runtime-plugin.mjs`（`session/disposed` 与唤醒/resume、来源登记/审计） | **是**（所有 profile 共用运行时插件） | Host、插件、测试 |
| `web/src/moss-session-prompt.mjs` | **是**（所有会话提示词装配） | 所有会话 |
| `docs/versions/v24-prompt-layers/prompts.md` | **是**（提示词活文档，与 `moss-session-prompt.mjs` 逐字同步） | 提示词源 |
| `web/src/moss-role-tools.mjs`（新工具角色可见性） | **是**（所有 profile 共用） | 所有会话 |
| `web/src/moss-attention-hooks.mjs`、`web/src/moss-attention-approvals.mjs`（挂起交互登记桥、payload） | **是**（所有 profile 共用） | 待处理、MAIN 工具 |
| `web/src/moss-tool-guard.mjs` | 否（本版不改策略规则） | Tool Guard |
| `core/harness/.../MossWebControl.java`（overview/detail、dispatch 方案、stop/清排队、attention 转达、生命周期读模型） | **是**（Control API） | Host 插件、工作台、CLI |
| `core/application/.../SessionService.java`、`TenancyService.java` 及必要端口/适配器（dispose/revive/可续性语义） | **是**（application / port / adapters） | Control、测试 |
| `core/harness/.../MossServer.java`（disposeAdoptedSession 委托） | **是**（harness 入口） | Control、测试 |
| `core/adapters/postgres/.../V11__session_dormant.sql`（扩展 status CHECK 允许 DORMANT） | **是**（唯一数据库迁移） | PG 部署、测试 |
| `core/domain/.../SessionStatus.java`、`SessionEventType.java`、必要时 `Session.java`；独立模块 `SessionState.java`、`SessionStateProjector.java`（状态分桶与计数） | **是**（domain / 事件白名单 / 读模型） | 全内核、测试 |
| `web/src/install-profile.mjs`、`web/src/cordis.patch.yml`（装配新独立插件） | **是**（插件装配） | 部署、Host、测试 |
| `core/harness/src/main/resources/tool-catalog.json`、`core/portal/src/main/resources/application.yml`、`.github/workflows/*`（新工具名/白名单如有） | **是**（工具目录 / 部署白名单） | Tool Guard、部署流水线 |
| `web/test/*.test.mjs`、`core/**/src/test/**` | 否 | CI |
| `docs/versions/v34-main-session/{prd,interface,technical-design,test-plan}.md` | 否 | 本交付单元 |
| `docs/decisions/0035-*.md`、`docs/architecture/overview.md`、`code-map.md`、`README.md` | 是（决策/架构/状态文档） | 所有人 |

不新增数据库表；若技术设计认为生命周期语义需要持久化区分原因，优先复用 `session_events` 或增加只读派生字段；确需迁移须在技术设计列明并走 Flyway。

## 多面对应

| 操作 | 界面 | 模型工具 / Control API |
|---|---|---|
| 看跨项目活跃/待处理/已完成 | 侧栏「全部 / 活跃 N」视图 + 原项目树呼吸灯 | `session_overview`（状态/项目筛选、计数）；`GET /moss/web/overview` |
| 看单个会话进度与产物 | 会话页/项目详情 | 会话详情工具（`GET /moss/web/session/{id}/...` 读模型）；`task_get` |
| 新建/批量/并行派发 | 主会话对话里的「调度方案」确认 | `session_dispatch`（plan/execute）；`session_spawn` 仅兼容保留；Control 归属校验 |
| 单条接续已有会话 | 主会话对话（自动、事后告知） | `session_continue`（保持 v27 证据门槛） |
| 停止当前轮 / 清空排队消息 | 工作台停止 + 主会话对话 | `session_stop`（可选清排队）；Control stop 记账 |
| 查看/停止直接子代理 | 会话执行详情（只读）；主会话对话 | `subagent_list` / `subagent_stop`；主会话查看孙级只读 |
| 回答提问 / 审批决定 | 主会话对话 + 待处理面板 | `attention_list` + 转达/路由接口；审批必须用户明确确认 |
| Host 回收/重启后续跑休眠会话 | 主会话对话 / 打开会话 | `session_continue` 走 stock prompt resume + ledger 可续恢复 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | 正常完成一轮、被 `session_stop` 停止当前轮、被 `session_continue` 唤醒完成，都不把项目会话变成不可续；主会话可以继续 `session_continue` | Control/插件单测 + 真实 Host 走查 | T1 |
| A2 | Host 优雅停机 / 空闲回收 / 重启触发 `session/disposed` 后，项目会话历史仍可续：主会话 `session_continue` 能唤醒并 resume 同一会话（ledger 恢复可续），历史/结果包/files 产物仍可读；不再返回误导性 `E_SESSION_ENDED` | Control 单测：dispose → dispatch-context/continue 路径；真实 Host 走查：回收后继续 | T2 |
| A3 | 创建失败（`create-failed`）、历史不可恢复（`history-unavailable`）等真实终态仍拒绝继续，返回明确错误与“同项目新开会话”建议；历史与产物只读可查 | Control/插件单测 | T3 |
| A4 | 侧栏顶部「全部 / 活跃 N」切换：选「活跃」显示跨项目平铺列表并替代项目树（不重复），顺序需要你（黄）→ 进行中（蓝呼吸）→ 本轮完成未读（绿），同组按最近活跃倒序；每行显示状态灯、会话名、项目名；点击进入；打开后绿点清除并从活跃列表消失；无活跃时切换隐藏、只保留项目树；原项目树与顺序不变；主会话入口没有新增全局状态 | 前端单测 + 本地/真实 UI 走查 | T4 |
| A5 | `session_overview` 支持跨项目按状态/项目筛选并返回计数，包含运行中、等待输入、需要处理、已完成未读、空闲、休眠可唤醒、不可续；既有默认字段（结果包摘要、最近助手结论、`lastTurn`、最后活跃）不回退 | Control/插件单测 | T5 |
| A6 | 会话详情工具返回项目、标题、可续性/运行态、`lastTurn`、完整结果包（summary/artifacts/evidence/openQuestions/nextSteps）、最近助手结论、最后活跃、关联待处理与下属子代理只读列表；主会话能读项目会话下的子代理但不能对其发控制命令 | 工具/Control 单测 + 真实 Host 走查 | T6 |
| A7 | 方案级一次确认：单个方案可含新建项目/批量新建项目会话/并行接续多目标；方案展示目标、brief、关联理由、交付物、边界与上限；用户确认一次后整批执行；拒绝不创建/不发送；单条强关联 `session_continue` 仍自动不额外确认 | 工具/Control/审批单测 + 真实 Host 走查 | T7 |
| A8 | 批量/并行派发按目标返回结果；超出上限被拒或要求拆分；部分目标失败时报告失败目标与原因、不静默成功；忙碌目标按方案排队或跳过；审计记录方案与各目标 requestId | 工具/Control 单测 | T8、T9 |
| A9 | `session_stop` 停当前轮并返回真实结果；`clearQueue` 时已排队的接续消息被清空、之后不会自动启动；不结束会话，随后仍可继续派发；不传 `clearQueue` 行为与既有回归一致 | 工具/Control 单测 + 真实 Host 走查 | T10 |
| A10 | 直接子代理可被其父会话（含主会话）停止；`subagent_list` 返回活动状态；项目会话下的孙级子代理对主会话只读，不可被主会话直接停止 | 插件单测 | T11 |
| A11 | 待处理在主会话可闭环：用户回答被转达到目标会话并使对应待处理收口；审批类事项展示详情，仅在用户明确同意/拒绝后路由，主会话自行批准的路径被拒绝并有审计；模型无法伪造用户确认 | 插件/Control 单测 + 真实 Host 走查 | T12 |
| A12 | MAIN/WORKER 提示词与 `prompts.md` 同步；tool-catalog、角色工具可见性、部署白名单（如有新工具）同步；既有 v14–v33 行为（项目/结果包/Attention、v27 接续/停止、v33 回传唤醒）回归通过 | 提示词/目录/角色测试 + `mvn verify` + web tests | T13 |

观测指标（不设数字门槛，只看是否可追踪）：方案确认/拒绝次数与批量目标数、并行派发失败目标数、休眠会话唤醒成功/失败次数、待处理转达与审批路由次数、`session_disposed` 后仍可续的比例。

## 依赖与前置

- 基于 `origin/main` `7e127de`（v33 已合并：子会话完成/失败回传主会话并唤醒、`lastTurn`、`report-context`、`SESSION_REPORTED`）；v27 的 `session_overview` / `session_continue` / `session_stop`、v20 会话树、v14 工作台/Attention/ResultPack 为基线。
- 依赖 stock DSH 0.2.3-alpha.3 `sessionController.prompt` 能从持久化历史 resume 冷会话（`commands.prompt → resolveAgent → resume`）；`SessionService.adoptRoot` 已有 ENDED → ACTIVE 的 revive 路径，本版要把主会话接续入口与 dispose 原因对齐。
- 依赖现有 DSH `session/disposed`、`turn/end`、`sessionController.cancel({keepInbox:true})` 行为；清空排队消息需要技术设计确认 DSH 可用的队列移除/剪裁接口，必要时通过 Moss 侧记录与 cancel 组合实现。
- 依赖现有前端状态源：DSH `useSessionStatus` 的 `running` / `pendingInteraction` / `completionUnread`、Moss `snapshot.attention`、`seenDone`、原生 `useWorkspaces` 置顶/归档；活跃视图不得另起一套后端状态。
- 新 ADR 编号预计 `0035`（`python3 scripts/next_number.py` 已验证下一个为 0035；创建前再 claim）。
- 本机 JDK 25 / Maven 3.9.16 / Docker 可用；真实 DSH Host 走查需可用的 profile 与 API key，缺条件时按 `profile.md` 如实记为未执行。
- 共享面窗口：本分支占用的共享面以上方「拥有面」与 [technical-design §1.4](technical-design.md) 为准（含新增独立插件、hooks/approvals、Control/domain/迁移、提示词与工作台）；并行分支不得同时改这些面。
