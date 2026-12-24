# v32 · 停止后插话接续（测试方案）

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 | T1、T9 |
| A2 | T2 |
| A3 | T3 |
| A4 | T4、T13 |
| A5 | T5 |
| A6 | T6、T7、T9 |
| A7 | T8 |

覆盖需求的每一条。T9 是真实 DSH 走查，缺 API key 时记未执行。

补充用例（设计健壮性 / 子代理条款，不计入验收）：T10a–T10c、T11、T12。

## 用例

### T1 · 单条用户插话接续（含 append 发布窗口约束）

- **前置**：`fakeContext()` 带 `agents` 注册表；会话 `s1` 对应 fake agent（id `s1`），`nextStep = [userMessage('steer-1')]`，`nextTurn = []`；fake 的 `remove` / `append` / `followup` 在 `publishing.value === true` 时抛 `session append cannot reenter`，复现 DSH 发布窗口；Control 用 `fakeControl()` 起好。
- **步骤**：`apply(ctx)`；用 `emit()` 在 `publishing.value = true` 下触发 `session/event` 的 `turn/end`（reason `aborted/user`），随后等一个 macrotask 让 `queueMicrotask` 跑完。
- **期望**：`nextStep` 不再包含该消息；`followup` 恰好一次，参数是同一个消息对象（id、内容、`source` 不变）；`nextTurn` 里出现该消息；没有 `warn` 日志。若实现仍在观察者内同步改 inbox，fake 会抛重入错误，本用例失败。

### T2 · 无用户插话不自动继续

- **前置**：同 T1，但 `nextStep = []`。
- **步骤**：触发 `turn/end aborted/user`。
- **期望**：`remove` 0 次、`followup` 0 次；`nextStep` 仍为空；会话不会被插件唤醒。

### T3 · 只有非用户 context 不触发

- **前置**：`nextStep = [contextMessage(source.kind='runtime-context')]`。
- **步骤**：触发 `turn/end aborted/user`。
- **期望**：`remove` 0 次；`followup` 0 次；context 仍在 `nextStep`。

### T4 · 多条用户插话按序接续

- **前置**：`nextStep = [userMessage('u1'), userMessage('u2')]`。
- **步骤**：触发 `turn/end aborted/user`。
- **期望**：`remove` 依次移除 u1、u2；`followup` 调用顺序为 `[u1, u2]`；不丢不重。

### T5 · 非用户停止不触发

- **前置**：`nextStep = [userMessage('u1')]`。
- **步骤**：分别触发 `turn/end` 的 `completed`、`blocked`、`error`、`max-tokens`、`interrupted`、`forked`、`aborted/parent`、`aborted/disposed`、`aborted/hook`、`aborted/legacy`。
- **期望**：每次 `followup` 都是 0 次；`nextStep` 不变。

### T6 · 既有插件测试不回退

- **前置**：本单元改动后的 [`web/test/moss-runtime-plugin.test.mjs`](../../../web/test/moss-runtime-plugin.test.mjs)。
- **步骤**：`node --test web/test/moss-runtime-plugin.test.mjs`。
- **期望**：原有 18 个用例全部通过；新增用例全部通过（当前共 31 个）。

### T7 · 默认插话/停止行为不受影响

- **前置**：同 T1。
- **步骤**：触发 `turn/start`、`assistant/message`、`turn/end completed`。
- **期望**：新增逻辑对这些事件 0 次 `remove` / `followup`；既有事件上报路径仍按原测试通过。

### T8 · 更早排队消息保持 FIFO

- **前置**：`nextTurn = [oldQueued]`；`nextStep = [userMessage('steer')]`。
- **步骤**：触发 `turn/end aborted/user`；fake `followup` 追加到 `nextTurn`。
- **期望**：`nextTurn` 最终顺序为 `[oldQueued, steer]`；`followup` 只对 `steer` 调用一次。

### T9 · 真实 DSH 走查（有 key 时）

- **前置**：本地 `~/.dsh/profiles/moss-web` 可用；`XIAOMI_API_KEY`（或等价 provider key）已设置；能起 `dsh --profile moss-web`。
- **步骤**：打开 Web 会话 → 让 Agent 执行一个较长的 bash 工具 → 在运行中输入一句插话并按 Enter → 按停止按钮（或 Esc Esc）→ 不再发送任何消息。
- **期望**：停止后不手动重发，会话自动出现一轮新的 assistant 回复，且插话内容只在记录里出现一次；原工具确实被中止。
- **结果**：当前 shell 未设置 `XIAOMI_API_KEY`，未执行；所有者补 key 后补跑。

### T10a · followup 入队前失败时放回消息

- **前置**：`nextStep = [userMessage('u10')]`；fake 的 `followup` 抛错。
- **步骤**：触发 `turn/end aborted/user`。
- **期望**：消息回到 `nextStep`（两个队列都没有它时回滚）；`followup` 0 次成功；有包含 `resume steering u10` 的 `warn`。

### T10b · followup 入队后失败时保留消息

- **前置**：`nextStep = [userMessage('u10b')]`；fake 的 `followup` 先写入 `nextTurn` 再抛错。
- **步骤**：触发 `turn/end aborted/user`。
- **期望**：消息留在 `nextTurn`；`nextStep` 为空；有包含 `queued without wake` 的 `warn`。

### T10c · 回滚也失败时报告 restore 错误

- **前置**：`nextStep = [userMessage('u10c')]`；fake 的 `followup` 与 `append` 都抛错。
- **步骤**：触发 `turn/end aborted/user`。
- **期望**：`followup` 0 次成功；有包含 `restore steering u10c failed` 的 `warn`。

### T11 · 会话已释放时不抛错

- **前置**：不给 `ctx.agents` 注册 `s11`。
- **步骤**：触发 `turn/end aborted/user`。
- **期望**：不抛错；因为没有 agent，inbox 方法不可达。

### T12 · 子代理会话不接续（做 #1 子代理条款的补充用例，不计入 A5）

- **前置**：会话 `s12` 的 `header.origin === 'subagent'`；`nextStep = [userMessage('u12')]`。
- **步骤**：触发 `turn/end aborted/user`。
- **期望**：`remove` 0 次、`followup` 0 次（观察者的既有早退）。

### T13 · followup 同步启动新轮时多条插话仍按序

- **前置**：`nextStep = [userMessage('u13a'), userMessage('u13b')]`；fake 的 `followup` 在 idle 时会同步 claim 全部 `nextStep`。
- **步骤**：触发 `turn/end aborted/user`。
- **期望**：`claimed` 为空（两段式先全部 remove）；`followup` 顺序为 `[u13a, u13b]`；`nextTurn` 顺序为 `[u13a, u13b]`。

## 环境与数据

- **单测**：本机实测 Node v24.22.3；`node --test` 需 Node 24+（依据 `web/src/moss-mobile-ui/package.json` 的 engines 与本机实测）；在仓库根跑 `node --test web/test/moss-runtime-plugin.test.mjs`，以及全量 `node --test web/test/*.test.mjs`。用文件内的 `fakeControl()` / `fakeContext()`，不连真实 Control、不写数据库。
- **数据**：测试内构造 fake agent（`inbox.nextStep` / `nextTurn` / `followup` / `remove`）与 fake session；`publishing` 标志模拟 DSH 的 append 发布窗口；每个用例用独立对象，跑完即弃。
- **真实走查**：按 `.dev-sop/profile.md` 的环境条，`dsh` profile 位于 `~/.dsh/profiles/moss-web`；用临时会话，结束后删除会话记录；不动生产。
- **DSH 机制集成证据**：在 `dsh-desktop-upstream`（0.2.3-alpha.3）用真实 `ReactLoopAgent` + 脚本化 LLM 跑一次「停止 → 插话 → 新轮」；该用例是临时验证，不入库，输出记入结果。
- **清理**：单测无持久化；真实走查只影响本地 profile。

## 结果

- T1–T8、T10a–T10c、T11–T13：**通过**。`node --test web/test/moss-runtime-plugin.test.mjs` → `tests 31 / pass 31 / fail 0`；全量 `node --test web/test/*.test.mjs` → `tests 220 / pass 220 / fail 0`。
- T9：**未执行**（当前 shell 未设置 `XIAOMI_API_KEY`，无法起真实模型走查）。
- DSH 机制集成证据（临时用例，未入库）：在 `dsh-desktop-upstream` 0.2.3-alpha.3 用真实 `ReactLoopAgent` + 脚本化 LLM 跑「停止 → 插话 → 新轮」：延迟 `remove` + `followup` 后 `userTexts=["go","steer text"]`、`requests=2`、最终 idle、两个队列都清空；同步在 `turn/end` 观察者里改 inbox 被 Session 以 `cannot reenter` 拒绝。2/2 通过。命令与输出见 [`evidence/dsh-agent-loop-stop-steer.txt`](evidence/dsh-agent-loop-stop-steer.txt)。
- 真实 Web e2e（临时用例，未入库）：**通过**——真实 Web Host + 真实 Session + Chromium，通过 overlay 插入本插件，Control 用假服务、模型用 replay（bash `sleep 30` → `RESUMED_AFTER_STOP`）；发送 prompt → steer → 停止后自动出现 `RESUMED_AFTER_STOP`，且恰有 1 条用户插话和 `turn/end aborted/user`。反向对照（不插入插件）失败：`RESUMED_AFTER_STOP` 超时，replay 只消费 1/2 次调用。命令与输出见 [`evidence/web-e2e-stop-steer.txt`](evidence/web-e2e-stop-steer.txt)。
- `python3 scripts/check_docs.py`：通过（退出 0）。
- `git status --porcelain`：只有 3 个预期修改 + 新版本目录，无 `target/` 入库。
- `mvn -B -f core/pom.xml verify`：**通过**（BUILD SUCCESS，2026-12-14 01:27，总耗时 24.5s；Harness 与 Portal 全绿）。

## 已知问题

- 停止发生在 `pre-step`/压缩阶段、插话已被 claim 又退回 `next-turn` 时，本单元不自动接续（所有者已确认保持现状）。
- `session_stop` 工具、其他插件的 `cancel({kind:'user'})` 也会产生 `aborted/user`，若目标会话有用户插话会继承同一接续行为；不区分发起者。
- `remove` 与 `followup` 之间若进程崩溃，消息可能停在已移除状态；本单元不做插件侧待重试集合。
- 混排时 `next-step` 的非用户 context 会先于 `next-turn` 的插话进模型，这是 DSH 的 claim 顺序，本单元不改变。
- A1 的「收到回复」半句只能由 T9 证明；T9 未执行时 A1 只算单测部分通过。
