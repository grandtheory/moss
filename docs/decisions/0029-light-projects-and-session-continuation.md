# 0029 · 项目收敛为名称/描述/提示词，主会话按证据门槛接续

- 状态：接受（2026-12-13）
- 日期：2026-12-13
- 关联：[v27 需求](../versions/v27-main-dispatch/prd.md)、[v27 技术设计](../versions/v27-main-dispatch/technical-design.md)、[v27 界面](../versions/v27-main-dispatch/interface.md)、[0016](0016-personal-workbench-runtime.md)、[0023](0023-session-role-tool-visibility.md)、[0026](0026-persistent-sessions-as-roots.md)、[0028](0028-prompt-preferences-and-host-cache.md)

## 背景

v14 把项目（Task）做成工作台里的归类单位，字段是标题、目标、验收标准；v25 又加了项目提示词。v20 的会话树让 MAIN 可以通过 `message_agent` 给直接子会话发消息，项目会话会被唤醒继续执行。

实际使用暴露两个问题：

1. **项目太重**：新建一个临时归类也要填目标、验收、提示词；项目列表越来越重，想清理时只有归档且入口不明显。
2. **找不到会话**：用户在 MAIN 提延续性需求时，只能自己在项目树里找会话、切过去、再打一遍要求；MAIN 明明知道项目和会话，却不能直接把下一步接回去。

同时又不能把“接续”做成每次审批：用户会变成路由器，主会话只剩填表；也不能让 MAIN 随便给任意会话发消息，否则误派会污染错误的项目上下文。

约束：

- 项目是文件夹，会话是执行上下文；真正的工作发生在会话里。
- Control 是 Task / Session / ResultPack 的唯一事实源；DSH 的 `sessionController.prompt` 仍是执行入口。
- 平台保留“审批给不可逆动作”的边界；接续本身可停止、可纠正，属于可逆动作。
- 不新增表；摘要从现有数据派生。

候选方案：

- **A**：保留 goal/acceptance，再加一个 description。两个事实会漂移，拒绝。
- **B**：接续只做显式指令，推断一律先问。安全，但用户仍要自己找会话，价值有限。
- **C**：每次接续走 DSH 原生审批。打断多、审批疲劳，拒绝。
- **D**：直接把 `message_agent` 开放成通用会话消息通道。太宽，难审计，拒绝。
- **E**：项目收敛为标题/描述/提示词；MAIN 用窄工具 `session_continue`，按证据门槛自动、不确定才问；worker 先自检；发错可停。

## 决定

采用 **E**。

1. **项目模型**
   - `Task` 收敛为 `title / description / instructions`；描述承接原目标与验收。
   - Flyway `V10` 加 `description` 并按“目标 + 空行 + 验收”回填；旧列保留一个版本，新代码不读不写。
   - 归档是清理方式；v27 不做硬删除。

2. **主会话工具面**
   - 新增 `session_overview`：读每个项目下会话的标题、状态、是否在跑、最后活跃、最新结果包的结论/待决问题/下一步、最近助手结论。
   - 新增 `session_continue`：只接受 `taskId`、`sessionId`、`reason`、`basis`、`message`、`queued`；目标必须是本项目、未归档、可续跑、当前是直接子会话。
   - 新增 `session_stop`：按 sessionId 停止目标会话的在途轮次，不结束 Session。
   - `message_agent` 收窄为只给子代理；项目会话统一走 `session_continue`。

3. **接续策略**
   - 用户点名，或请求正好对上某个会话的待决问题/下一步且候选唯一：直接发，事后告知目标与理由。
   - 多候选或只有主题相似：先问；没有候选：建议新建。
   - 不引入 DSH 原生审批；一次用户输入最多发一次，不自动续派。
   - 消息带 `【来自主会话｜关联：…】` 前缀；worker 先判断归属，不属于就停止且不调用工具。
   - 用户说“不是这个”：停止目标会话、记录 `SESSION_CONTINUE_REJECTED`、重新路由。
   - 审计：`SESSION_CONTINUED` 记来源、actor、目标、requestId、`basis`、`reason`、消息预览。

4. **摘要与事件**
   - `GET /moss/web/overview` 派生读模型，不建表；每项目默认 3 条会话，摘要 ≤200 字。
   - `SessionEventStore` 增量增加 `latestOfType`，用于取最近一次 `TURN_ENDED` 的助手结论；`KernelPort.stop` 的返回值由 `void` 改为 `boolean`，让 `MossServer.stopSession` 能如实回报是否真有 Runtime 被停止。不新增端口。

## 理由

- **一个事实一个家**：目标/验收合并进描述，Task、API、工具和提示词只保留描述；旧列只做迁移兜底。
- **可逆动作不审批**：接续可以停止、可以纠正，错派成本是一条消息加一次停止；真正不可逆的工具调用仍走既有审批。每次审批会把主会话的价值削掉。
- **证据门槛防乱派**：自动发送只认具体关联（同一个待决问题、同一份产物、同一轮下一步）且候选唯一；标题相似不算。多候选直接问，避免“猜一个”。
- **worker 自检是第二道闸**：目标会话最清楚自己是不是这件事；自检发生在任何工具调用之前，误派不会先写错项目文件。
- **Control 仍是事实源**：插件只通过 Control 校验归属、归档、状态与在跑；DSH 仍是执行面，边界不混。
- **摘要派生**：不新增表，复用 Task、Session、ResultPack、SessionEvent 四张持久化表和进程内 TurnLedger；数据量在个人工作台范围内。

## 后果

- `Task`、`TaskService`、`JdbcTaskStore`、Control task 契约、`task_create/update`、提示词项目层、工作台项目弹窗/详情/搜索同步修改；`goal`/`acceptance` 从代码中消失。
- `SessionEventStore` 加一个增量方法，`KernelPort.stop` 返回值改为 `boolean`；JDBC、DSH 适配器与内存/测试实现同步，架构测试不改变依赖方向。
- 新增 `moss-session-tools` 插件与三个工具；`moss-role-tools`、`tool-catalog.json`、`cordis.patch.yml`、`install-profile.mjs` 同步。
- MAIN 提示词增加路由判断表；WORKER 提示词增加来源自检；项目层不再输出 `未填写` 占位。
- 误派纠正依赖按 sessionId 取消在途轮次：Host 拓扑里插件调用 stock `sessionController.cancel`，再把结果交给 Control 记录；CLI 拓扑没有该字段时才回退 `MossServer.stopSession → SessionKernelRegistry.stop`。两种路径都不结束 Session。stock `cancel` 固定 `keepInbox: true`（alpha.2 源码实测；alpha.3 由预发确认），已排队的接续消息不会被撤回；`stopped:true` 只表示当前轮次被中止。
- V10 后回退旧代码时，新项目的 goal/acceptance 为空；回退用前向修复或恢复备份（开放问题 Q4）。
- v28 再做弱关联/多候选自动、per-session trust、聊天内确认卡、完成回呼与并行派发。
