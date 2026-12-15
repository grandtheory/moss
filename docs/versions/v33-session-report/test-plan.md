# v33 · 子会话完成回传主会话 · 测试方案

> 状态：已实现，结果见下（2026-12-16）。

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 | T1 |
| A2 | T2 |
| A3 | T3 |
| A4 | T4 |
| A5 | T5 |
| A6 | T6、T7 |
| A7 | T8 |
| A8 | T9 |
| A9 | T10 |
| A10 | T11 |
| A11 | T12 |

## 用例

### T1 · `session_spawn` 首轮正常完成回传并唤醒主会话

- 前置：`moss-runtime-plugin` 已配置 fake Control 与 fake `sessionController`（记录 `prompt` 调用）；在 fake `mossMainDispatch` 里登记 `{sessionId:'s_worker', requestId:'req-spawn', mainSessionId:'s_main', tool:'session_spawn', taskId:'t_1', taskTitle:'竞品分析', label:'定价收集'}`；worker 是 root 会话（`header.origin !== 'subagent'`）；fake Control 的 `GET /moss/web/session/s_worker/report-context?actorSessionId=s_main` 返回 `taskTitle`、`label`、`latestResult.summary` 等。
- 步骤：
  1. 先发 `agent/inbox/claimed`（主入口，payload `{agent:{session:worker}, message:{id:'m1', source:{kind:'user', rpcId:'req-spawn'}}, turn:1}`），再调用 `agent/pre-step` handler（兜底），payload `{agent:{session:worker}, turn:1, step:1, messages:[{id:'m1', source:{kind:'user', rpcId:'req-spawn'}, content:[{type:'text', text:'brief'}]}]}`，`next` 返回 `{kind:'enter', messages:[]}`。
  2. 依次触发 `session/event`：`turn/start` → `assistant/message`（最终回复「定价：A 12 元，B 15 元」）→ `turn/end` `{turn:1, reason:{kind:'completed'}}`。
  3. `waitFor` Control 收到 `report-context` 与 `SESSION_REPORTED`，且 fake `sessionController.prompt` 被调用。
- 期望：
  - `sessionController.prompt` 收到 `sessionId:'s_main'`、`mode:'queue'`、`requestId:'main-report-s_worker-1'`、有 `AbortSignal`；文本以 `【来自子会话｜项目：竞品分析｜会话：定价收集｜状态：已完成】` 开头，含 `项目 id：t_1；会话 id：s_worker`、`结论：` 与「定价：A 12 元，B 15 元」，含 `task_get` 提示；不含 `待决问题`/`建议下一步`/`产物` 空节。
  - 发送的 `SESSION_REPORTED` 事件：`type:'SESSION_REPORTED'`、`sessionId:'s_worker'`、`eventId:'evt_report_s_worker_1'`、payload 含 `source:'CHILD'`、`mainSessionId:'s_main'`、`status:'completed'`、`reason:'completed'`、`triggerTool:'session_spawn'`、`dispatchRequestId:'req-spawn'`、`reportRequestId:'main-report-s_worker-1'`、`delivered:true`。
  - 另由 `moss-task-tools.test.mjs` 断言 `session_spawn` 自身链路：先 `register`（`sessionId`/`requestId` 与随后 `controller.prompt` 一致、`mainSessionId:'s_main'`、`tool:'session_spawn'`、`taskId/taskTitle/label`）再 `prompt`；`prompt` 抛错时 `cancel(sessionId, requestId)`；`mossMainDispatch` 服务缺失时 warn 后照旧投递。
  - 另有独立用例：不先发 `agent/inbox/claimed`，仅靠 `agent/pre-step` 首步 `messages[].source.rpcId` 命中并正常回传，覆盖兜底分支。

### T2 · `session_continue` 正常完成回传并带 ResultPack 关键字段

- 前置：同 T1 的 fake 环境；登记 entry `{sessionId:'s_worker', requestId:'req-cont', mainSessionId:'s_main', tool:'session_continue', taskId:'t_1', taskTitle:'竞品分析', label:'定价收集', reason:'官方价格页待补', basis:'STRONG'}`；fake Control `report-context` 的 `latestResult` 为 `{summary:'补齐官方价格页；两部分已完成', openQuestions:['官方价格页待补','是否包含汇率'], nextSteps:['更新价格对比表','通知用户复核'], artifacts:['files/price-compare.md'], evidence:['已核对官网'], createdAt:'…'}`。
- 步骤：同 T1 以 `rpcId:'req-cont'` 先发 `agent/inbox/claimed`，再调 `agent/pre-step`；`assistant/message` 为「补齐官方价格页；两部分已完成」；`turn/end` `completed`。
- 期望：发给 `s_main` 的简报含 `关联：官方价格页待补`、`结论：` 与其 summary、`待决问题：` 下两条（`- 官方价格页待补`、`- 是否包含汇率`）、`建议下一步：` 下两条、`产物：` 下 `- files/price-compare.md`；`SESSION_REPORTED` 的 `triggerTool:'session_continue'`、`dispatchRequestId:'req-cont'`、`dispatchReason:'官方价格页待补'`、`dispatchBasis:'STRONG'`。
- 另测 `session-tools` 自身：`execute` 顺序是先 `register`（含 dispatch-context 的 `taskId/taskTitle/label`、`actorOf(exec)`、`reason`、`basis`、`requestId`）再 `controller.prompt`，且 prompt 收到的 `requestId` 与登记一致；`prompt` 抛错时调用 `cancel(sessionId, requestId)`；`mossMainDispatch` 服务缺失时仍照旧投递并 warn。另由 runtime 插件用例覆盖 `session/disposed` 清理登记。

### T3 · 主会话触发的轮次失败终态回传并唤醒主会话

- 前置：同 T1 环境；登记 entry `requestId:'req-fail'`，`agent/inbox/claimed`（并走 `agent/pre-step` 兜底）命中。
- 步骤（表驱动多 reason）：
  1. `assistant/message` 最后输出「已读完两页，下一页限流」后，`turn/end` 分别为：
     - `{kind:'error', error:{code:'RATE_LIMIT', message:'模型限流'}}`
     - `{kind:'blocked'}`
     - `{kind:'max-tokens'}`
     - `{kind:'interrupted'}`
  2. 对每个 reason 等待 report-context 与 prompt 调用；另测 `report-context` 返回 HTTP 500 时的退化路径。
- 期望：
  - 每种 reason 都调用 `sessionController.prompt` 到 `s_main`，简报头为 `【来自子会话｜项目：竞品分析｜会话：定价收集｜状态：失败｜原因：{reason.kind}】`，含 `失败原因：`；`error` 时含 `失败原因：[RATE_LIMIT] 模型限流`，并含 `最后输出：` 与「已读完两页，下一页限流」；`blocked`/`max-tokens`/`interrupted` 时 `失败原因：{reason.kind}` 且不混入旧 `latestResult` 的待决/下一步字段。
  - `SESSION_REPORTED` 的 `status:'failed'`、`reason` 为 reason.kind、`delivered:true`。
  - 另测失败终态 + `report-context` 失败（模拟 HTTP 500）：仍用本地最后助手输出与 reason 生成失败简报并投递，`delivered:true`，warn 日志含 report-context 失败。
  - 该轮不写 ResultPack（Control 侧由 T9 验证）。

### T4 · 人直接触发的轮次不回传、不唤醒

- 前置：T1 环境，但 `mossMainDispatch` 只登记了 `req-main`（尚未消费）或没有登记；worker 为 root 会话。
- 步骤：
  1. 触发 `agent/inbox/claimed`（`message.source.rpcId:'req-human'`，不在登记里）与 `agent/pre-step`（`messages` 同 `rpcId`）；`turn` 为 1；随后 `turn/end` `completed`。
  2. 再测混合排队：`req-main` 仍待消费的情况下，先以 `req-human` 跑完 turn 1（expect 不触发）；随后 turn 2 的 `agent/inbox/claimed` / `agent/pre-step` 携带 `req-main`，`turn/end` `completed`（expect 触发回传）。
- 期望：turn 1 没有任何 `report-context` GET、没有 `sessionController.prompt`、没有 `SESSION_REPORTED`，但既有 `TURN_ENDED` 事件照常上报；turn 2 只针对 `req-main` 回传一次，简报来源与 turn 2 对应。

### T5 · 被停止/取消的轮次不回传、不唤醒

- 前置：T1 环境，`req-main` 已登记且 `agent/inbox/claimed`（并走 `agent/pre-step` 兜底）命中。
- 步骤：依次让 `turn/end` 的 reason 为 `{kind:'aborted', reason:{kind:'user'}}`、`{kind:'aborted', reason:{kind:'parent'}}`、`{kind:'aborted', reason:{kind:'disposed'}}`、`{kind:'forked'}`。
- 期望：四种 reason 都不产生 `report-context` GET、`sessionController.prompt` 或 `SESSION_REPORTED`；既有 `TURN_ENDED`/`turn/ended` 上报与 `scheduleUserSteeringResume` 行为不变；`session_stop` 产生的 `aborted/user` 走同一路径（Control 侧 stop 记账由既有测试覆盖）。

### T6 · 恰好一次与失败降级

- 前置：T1 环境，登记 `req-main`，`agent/inbox/claimed`（并走 `agent/pre-step` 兜底）命中。
- 步骤：
  1. 同一 turn 连续两次触发 `session/event` `turn/end`（相同 `turn`、`completed`）。
  2. 另起会话/轮次：让 fake `sessionController.prompt` 抛错。
  3. 另起会话/轮次：让 `ctx.get('sessionController')` 返回 undefined。
- 期望：
  - 步骤 1：`sessionController.prompt` 只被调用一次，`reportRequestId` 固定为同一值；`SESSION_REPORTED` 事件只发一次（或同 `eventId`，由 Control 幂等兜底）。
  - 步骤 2/3：不向事件监听器抛错；记录 warn 日志；`SESSION_REPORTED` 照写但 `delivered:false`；无第二次重试。

### T7 · 主会话运行中排队与多条回传顺序

- 前置：T1 环境；fake `sessionController.prompt` 记录所有调用；fake Control 支持给指定 worker 的 `report-context` 加延迟；DSH 0.2.3-alpha.3 的 `mode:'queue'` → `followup` → `next-turn` 行为以本地 upstream 源码核实（本仓不依赖 DSH 包，v33 未单独跑 DSH `agent-loop` 夹具，结果中如实记为未执行）。
- 步骤：
  1. 给 `s_w1` 的 `report-context` 设 80ms 延迟、`s_w2` 不延迟；登记两个 MAIN 派发。
  2. 连续让 `s_w1`、`s_w2` 以 MAIN 触发的 `turn/end(completed)` 结束，顺序 `s_w1` → `s_w2`。
- 期望：
  - 插件对主会话的两次 `prompt` 都使用 `mode:'queue'`、目标 `s_main`；即使 `s_w1` 的 report-context 更慢，仍按 `main-report-s_w1-1` → `main-report-s_w2-1` 顺序投递（`reportQueues` 按主会话串行），不丢不乱。
  - DSH 层：`ReactLoopInbox.claim('next-turn', turn)` 一次消费一个 `next-turn` 消息且运行中投递不中止当前 turn（源码事实；真实 DSH 夹具未执行）。

### T8 · 回传消息自包含与长度/空字段边界

- 前置：T1 环境；输入构造：summary 为 2500 字符超长文本；`latestResult` 含 5 条 openQuestions、4 条 nextSteps、11 条 artifacts（覆盖 10 条截断上限，每项含长字符串）以及空 `evidence`；另测 `report-context` 模拟 HTTP 500 + 本地有 final assistant 文本；另测空 assistant 文本；另测 `report-context` 的 `lastTurn.turn` 不对应当前轮（含改名的 `taskTitle`/`label`）、以及 `lastTurn` 对应本轮但无本轮助手文本且带旧 ResultPack。
- 步骤：触发 `claim`/`pre-step` 与 `turn/end(completed)`；对比生成的 `prompt` 文本。
- 期望：
  - 简报文本含固定前缀与项目/会话 id；summary 截断到 2000 字符；openQuestions 最多 3 条、nextSteps 最多 2 条、artifacts 最多 10 条，每条 ≤200 字符；空数组整节省略。
  - `report-context` 失败时仍生成简报（使用登记 entry 的 taskTitle/label + 本地最后助手回复）并投递；空助手文本输出固定占位 `（无最终回复）`（不出现悬空空行）。
  - `report-context.lastTurn.turn` 不等于当前 turn 时忽略其 `lastAssistantMessage`/`latestResult`/`taskTitle`/`label`，改用本地本轮输出与登记 entry；本轮无助手文本时不采信会话旧 ResultPack（不回显旧结论/旧问题/旧产物）。
  - 从模板可读到来源、状态、摘要/失败原因，满足“主会话不调工具即可决定如何回复用户”的字段齐全性。

### T9 · Control 读模型、report-context 与事件

- 前置：`MossWebControlTest` 的内存工作台（Task/Session/ResultPack/SessionEvent 内存实现 + `TurnLedger`）；准备 Principal MAIN `s_main`、WORKER `s_worker`（`parentSessionId=s_main`、`taskId=t_1`，Task 标题「竞品分析」）。
- 步骤：
  1. 依次向 `s_worker` 写入 `TURN_ENDED` 事件 payload（不同 `reason`）：`{turn:1, reason:{kind:'completed'}, lastAssistantMessage:'结论…'}`、`{turn:2, reason:{kind:'error', error:{code:'RATE_LIMIT', message:'模型限流'}}}`、`{turn:3, reason:{kind:'blocked'}}`、`{turn:4, reason:{kind:'max-tokens'}}`、`{turn:5, reason:{kind:'aborted', reason:{kind:'user'}}}`、`{turn:6, reason:{kind:'aborted', reason:{kind:'parent'}}}`；每次后调用 `GET /moss/web/overview?actorSessionId=s_main` 与 `GET /moss/web/tasks/t_1?actorSessionId=s_main`，断言 `s_worker` 的 `lastTurn`。
  2. 记录 turn 1 后 ResultPack 的 `resultId/summary/createdAt` 与 `RESULT_READY` 计数，turn 2–6 写完后再断言三者均未变。
  3. 写 `turn:7` completed 带 2500 字 `lastAssistantMessage`；调 `GET /moss/web/session/s_worker/report-context?actorSessionId=s_main`，断言截断到 2000 字且 `latestResult` 为当前轮包；再写一条模拟下一轮中途的 `POST /moss/web/results`（不同 summary），断言 `lastTurn.turn` 仍为 7 且 `latestResult` 为 null；再写 `turn:8` `forked`，断言 overview 为 `CANCELLED/forked`。
  4. 调 `POST /moss/web/events` 写 `SESSION_REPORTED` 两次相同 `eventId`，记录前后 `SESSION_REPORTED`/`RESULT_READY` 事件数与 ResultPack 条数；再分别用非 MAIN actor、无 actor、不存在的 session、已归档 Task 调 `report-context`。
- 期望：
  - `lastTurn` 映射：completed → `COMPLETED/reason=completed`；error → `FAILED/reason=error/errorCode=RATE_LIMIT/errorMessage=模型限流`；blocked → `FAILED/reason=blocked`；max-tokens → `FAILED/reason=max-tokens`；aborted/user → `STOPPED/reason=aborted/user`；aborted/parent → `CANCELLED/reason=aborted/parent`；forked → `CANCELLED/reason=forked`；没有 `TURN_ENDED` 时 `lastTurn` 为 null。`overview` 与 `task_get` 两处都带该字段，既有字段不变。
  - `report-context` 200 返回 task/session 标识、`lastTurn`、截断到 2000 字的 `lastAssistantMessage`、与当前轮绑定的 `latestResult`（无结果包/不一致/下一轮中途 result_submit 覆盖后为 null）；错误路径覆盖 `E_NOT_MAIN_SESSION`（非 MAIN actor）、`E_ACCESS_DENIED`（缺 actor；单 MAIN 模型下不同 parent 分支与 `E_SESSION_UNASSIGNED`/`E_TASK_NOT_FOUND` 为防御性分支，未单独构造）、`E_SESSION_NOT_FOUND`；归档项目仍可读。
  - `SESSION_REPORTED` 同 eventId 只落库一次（`listAfter` 计数 = 1）；不新增 ResultPack、不新增 `RESULT_READY` 事件；失败轮次不覆盖既有 ResultPack 也不新增 `RESULT_READY`；正常完成的 ResultPack 派生与 `RESULT_READY.payload.turn` 不回退。

### T10 · 子代理不受回传链路影响

- 前置：T1 环境；subagent session `{id:'s_sub', header:{origin:'subagent', parentSession:'s_worker'}}`；登记表含 `s_sub` 的 `req-sub`（验证 claim 事件也不会匹配）。
- 步骤：
  1. 对 subagent session 触发 `agent/inbox/claimed`、`agent/pre-step`、`session/event`：`turn/start`、`assistant/message`、`turn/end` `completed`。
  2. 运行现有 runtime plugin 全部既有用例回归。
- 期望：子代理 `turn/end` 不触发 `report-context`、`sessionController.prompt(s_main)` 或 `SESSION_REPORTED`；既有 `TURN_ENDED` 上报行为（若适用）与子代理 `wait_agent`/收件箱相关测试全部通过。

### T11 · 提示词与活文档同步

- 前置：`web/src/moss-session-prompt.mjs`、`docs/versions/v24-prompt-layers/prompts.md`、`web/test/moss-session-prompt.test.mjs`。
- 步骤：运行 `node --test web/test/moss-session-prompt.test.mjs`；断言 MAIN 文本含 `【来自子会话` 及 `task_get` / `session_overview` 说明，WORKER 文本含本轮最终回复作为摘要自动回传、待决问题/建议下一步/产物通过 result_submit 提供、停止不回传说明；逐字同步测试解析 `prompts.md` 的 4 个代码块与 `PROMPT_TEXTS` 比较。
- 期望：测试通过；4 个块逐字一致；提示词文本包含上述语义。

### T12 · 回归与整体验证

- 前置：工作区依赖齐全；Docker 29+（本机 colima 可用，跑 PG 用例需 `DOCKER_HOST` + `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE`），JDK 25.0.4.1 / Maven 3.9.16 / Node v24.22.3。
- 步骤：
  1. `node --test web/test/*.test.mjs`
  2. `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock mvn -B -f core/pom.xml verify`（PG Testcontainers 用例需要该环境变量；无 Docker 时如实记为未执行）
  3. `python3 scripts/check_docs.py`
  4. （可选，需真实环境）真实 Host 走查：在本地 profile 安装本分支插件并起 Host，主会话 `session_spawn`/`session_continue` 派发 → worker 完成 → 断言主会话收到 `【来自子会话｜…】` 并自动生成回复；本地已用私有 env 中的 API key 完成走查（见结果与 `evidence/local-service-2026-12-16.txt`）。
- 期望：1–3 全部退出 0；既有 `session_spawn` / `session_continue` / `session_stop`、ResultPack 自动派生、审批/收件箱、人工创建会话相关测试无回退；可选用例如实记录通过/未执行。

## 环境与数据

- 仓库与工作区：`/Users/lijinzhao/Developer/moss-v33-session-report`（分支 `feat/v33-session-report`，基于 `origin/main` `5be7151`；当前 `origin/main` 已前进到 `e0427ae`，仅改 `deploy/egress` 与两个 workflow，与本单元文件无交集）。
- 工具：Node v24.22.3、JDK 25.0.4.1、Maven 3.9.16、Docker 29+（本机 colima，`docker info` 退出 0）；`mvn verify` 的 PG 用例依赖 Testcontainers 检测 Docker：本机需设置 `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` 与 `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`，否则 PG 用例会整体 skipped。
- 插件用例数据：每个 `web/test/moss-*.test.mjs` 用 `createServer` 起 127.0.0.1 fake Control，服务端在测试结束 `afterEach` 关闭；`moss-runtime-plugin.test.mjs` 的 fake ctx 通过 `services`/`provide`/`get` 提供 `mossMainDispatch` 与 fake `sessionController`；无需外网与真实 key。
- Control 用例：`MossWebControlTest` 使用内存 store（Task/Session/ResultPack/SessionEvent）与 `InMemoryTurnLedger`，临时目录由测试创建清理；无需 PG 容器。
- 真实 Host 走查（可选）：需要本地安装 DSH profile（共享安装目录 + `node web/src/install-profile.mjs`）与模型 API key；当前检查 `XIAOMI_API_KEY` 未设置，且不打印任何密钥；若所有者提供环境后执行，记录命令与观察结果到 `evidence/`。
- 清理：测试临时目录由测试 `afterEach` 删除；fake HTTP 服务在 `afterEach` 关闭；不写真实 Control/DB/生产环境。

## 结果

- T1–T6、T8–T11：**通过**（`node --test web/test/*.test.mjs` 260/260 通过；新增/更新的 runtime 插件用例覆盖 spawn/continue 登记、pre-step 兜底、失败 4 种 reason、失败+report-context 失败、human 触发、aborted 3 种 cause + `forked` 合成边界、pre-step error 未启动保留登记并重放、重复 turn/end 与唤醒失败、主会话串行顺序与队列拒绝隔离、陈旧 context（含名称）/ResultPack、空助手占位、子代理、disposed 清理；session/task tools 用例覆盖登记、cancel、服务缺失 warn）。
- T7 插件侧（`mode:'queue'` 与按主会话串行顺序）：**通过**；T7 的 DSH `agent-loop` 真实夹具见下方未执行项。
- T9：**通过**（`mvn -B -f core/pom.xml verify` BUILD SUCCESS；`MossWebControlTest` 覆盖 `lastTurn` 全部映射含 `forked → CANCELLED`、overview/task_get、report-context 鉴权/错误码/截断、下一轮中途 `result_submit` 后 `latestResult:null`、失败轮次不覆盖 ResultPack/不新增 RESULT_READY、`SESSION_REPORTED` 幂等）。
- T12：**通过**——`node --test web/test/*.test.mjs`（260/260 通过）、`DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock mvn -B -f core/pom.xml verify`（BUILD SUCCESS；Harness 309 运行 0 失败 0 跳过、Portal 118 运行 0 失败 0 跳过；PG Testcontainers 用例实际执行）、`python3 scripts/check_docs.py`（退出 0）、`git diff --check`（退出 0）；code-audit 循环审计完成（见 PR 描述/终报）。
- 真实 Host 走查（T12 第 4 步）：**通过**（2026-12-16，本地 MossWeb v33 + DSH 0.2.3-alpha.3 + MiMo，T12 场景）——主会话通过 `session_overview`/`session_continue` 向项目「v33回传验证」会话派发，worker 回复 `V33_WORKER_OK` 后主会话自动收到带来源/项目/会话/关联/结论的 `【来自子会话｜…｜状态：已完成】` 简报并自动回复；随后在 worker 人工发消息 `HUMAN_WORKER_OK`，主会话 `【来自子会话】` 消息数保持 1（不回传）；再调 `session_overview`/`task_get` 读到 `lastTurn={COMPLETED, completed, null, null, turn:2}` 与结果包 `summary=HUMAN_WORKER_OK`。证据见 [`evidence/local-service-2026-12-16.txt`](evidence/local-service-2026-12-16.txt)。
- T7 的 DSH 0.2.3-alpha.3 `agent-loop` 真实夹具：**未执行**（本仓不依赖 DSH 包；`mode:'queue'`/`followup`/`next-turn` 与运行中不打断的行为以本地 upstream 源码核实并写在技术设计，插件侧已验证 `mode:'queue'` 与串行顺序）；本地真实 Host 走查已覆盖单轮派发→回传→唤醒主会话。
- 证据文件：[`evidence/verification-2026-12-16.txt`](evidence/verification-2026-12-16.txt)、[`evidence/local-service-2026-12-16.txt`](evidence/local-service-2026-12-16.txt)（截图 `local-service-main-report.png`、`local-service-readmodel.png`）。

## 已知问题

- Host 重启后，重启前已排队未执行的主会话派发消息在重启后执行时不会回传（进程内来源登记不持久化；技术设计 Q1）。
- 主会话当前轮以 error 结束或被停止时，排队的回传消息不会自动开启下一轮，会等用户下一次发消息时先执行（stock DSH 行为；技术设计 Q7）。
- 被 `aborted`（3 种 cause）或合成边界 `forked` 结束的轮次不回传，登记保留到 `session/disposed`；若 `error` 发生在 `step/start` 之前，DSH 会把消息退回 inbox，本轮发失败简报并保留登记，重放轮随后按新轮再回传一次（技术设计 Q2）。
- 主会话唤醒失败只写 `SESSION_REPORTED(delivered:false)` 与 warn 日志，不重试、不改投（技术设计 Q3）；`prompt` 进入 admission/resume 后 `AbortSignal` 超时无法中断，长期不 settle 会阻塞同一主会话后续回传队列（技术设计 Q8）。
- 同一 worker 的两个 MAIN 派发轮次在同一主会话队列中且后一轮先完成时，前一轮 `report-context` 可能对应不上而丢失该轮 ResultPack 关键字段（摘要仍用本地最终回复；技术设计 Q9）。
- 主会话派发轮次中用户中途在 worker 里 steer 插话，仍按主会话触发回传（技术设计 Q4）。
- 回传简报不包含子会话完整 transcript；需要更多细节走 `task_get`/`session_overview`（技术设计 Q5）。
- 回传消息经 stock prompt 以用户侧消息样式出现在主会话对话中，无专门 UI 样式（技术设计 Q6）。
- 正常 completed 但本轮无最终助手文本时，回传摘要用固定占位 `（无最终回复）`，不采信旧 ResultPack；失败轮次不写 ResultPack，只在 `lastTurn` / 简报里体现。
