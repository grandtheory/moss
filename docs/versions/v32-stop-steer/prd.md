# v32 · 停止后插话接续（需求）

## 用户与场景

- **谁在用**：Moss Web 里的个人使用者（主会话与项目会话的 owner）。他们在 Agent 跑工具时用「插话发送」调整方向；发现方向不对时按停止。
- **场景**：Agent 正在执行一个较长的工具（bash、构建、搜索），用户输入一句纠正并按 Enter（DSH `mode: 'steer'`，进入 `next-step`），随后按停止按钮或 Esc Esc 结束当前轮次。
- **现在的问题**：停止会 abort 当前 turn 并中止工具，但那条插话留在 `next-step` 队列里，没有 driver 再去 claim；会话回到 idle，插话永远不回复。用户只能再发一条消息，才会把旧插话一起带出来。
- **现在用什么替代**：停止后重新发一遍；或先发消息再停止（顺序反过来）。这两种都不是用户的心智模型，而且旧插话在排队条里也看不到。

## 范围

### 做

1. 用户主动停止（`turn/end` 的 reason 为 `aborted/user`）后，把 `inbox.nextStep` 里**用户来源**（`source.kind === 'user'`）的插话按原顺序移入 `next-turn` 并唤醒 agent，使它们立即作为后续轮次执行。按 reason 判定、不区分停止发起者：`session_stop` 工具或其他插件用 `cancel({kind:'user'})` 停止时同样命中；子代理会话不处理。
2. 停止语义不变：当前 turn 中止，正在执行的工具仍被 abort。
3. 没有用户插话时，停止后不自动开新轮次，会话保持 idle。
4. 非用户来源的 `next-step` 消息（工具注入的 context、运行时上下文）不移动、不触发唤醒；混排时它们会被新 turn 的 `preStep` 正常 claim，这是 DSH 既有顺序，插件不主动移动它们。
5. 只改 Moss 的 DSH 插件 `web/src/moss-runtime-plugin.mjs`，不改 DSH 包、不改 Java core。
6. 同步更新插件测试、`code-map` 的插件职责说明和本版本三份文档。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 不做 Ctrl+B / 把当前工具调用转后台 | 需要改 DSH 工具/job 层；所有者已决定本单元只做停止后插话 | 另立交付单元，等 DSH 提供 detach seam |
| 不改默认插话投递时机 | 不按停止时，插话仍等当前工具批结束（与 Claude Code 默认一致） | 不需要 |
| 不改停止按钮 / Esc Esc 的 UI、快捷键、文案 | 本次只改停止后的消息投递 | 不需要 |
| 不改 DSH 核心 / 工具包，不 fork | Moss 部署 stock DSH；插件足够 | 若上游提供显式 wake 原语 |
| 不处理「插话已被 claim、又退回 next-turn」的 pre-step / 压缩边界 | 此时它与更早的排队消息无法区分，唤醒会误启用户未预期的轮次；`next-step` 的用户插话可凭 `source.kind` 区分，故只对它接续 | 需要 DSH 在 claim 上标注来源，或上游提供显式 wake |
| 不处理子代理会话的停止 | 子代理不是用户直接操作的会话；父级停止子代理的 cause 是 `parent`，本来就不命中 | 需要用户直接停止可继续子代理并接续插话时 |
| 不自动恢复被中止的工具 / 重跑命令 | 停止的语义就是中止，不做隐式重试 | 若以后做工具级 checkpoint |
| 不改飞书卡片 / 其他渠道的停止交互 | 验收面是 Web；agent 层行为可能被其他渠道继承，但不改界面、不单独验收 | 渠道需要时另定 |
| 不改 `next-turn` 里更早排队消息的顺序 | 插话接在已有排队消息之后，保持 FIFO | 若用户明确要求插队 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| [`web/src/moss-runtime-plugin.mjs`](../../../web/src/moss-runtime-plugin.mjs) | **是**（所有 profile 共用的运行时插件；本次唯一改它的分支） | root 会话采纳、turn 审计、偏好/项目 Remote、提示词缓存写回 |
| [`web/test/moss-runtime-plugin.test.mjs`](../../../web/test/moss-runtime-plugin.test.mjs) | 否 | 插件单测 |
| [`docs/architecture/code-map.md`](../../architecture/code-map.md) | **是**（架构文档；只改插件职责的那一行） | 所有人 |
| [`docs/versions/v32-stop-steer/`](.) | 否 | 本交付单元 |

## 多面对应

| 操作 | Web | 飞书 / 其他渠道 |
|---|---|---|
| 停止后接续已发插话 | 停止按钮 / Esc Esc 后自动接续 | agent 层继承同一行为；不改卡片，不单独验收 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 停止时 `next-step` 有一条用户插话：停止后自动开新一轮，插话内容只出现一次，并收到回复 | 插件单测：fake agent 的 `nextStep` 含用户消息，`turn/end` `aborted/user` 后该消息从 `nextStep` 移除且 `followup` 被调用一次；有 API key 时用真实 DSH 走查，断言出现新的 assistant 回复 |
| A2 | 停止时 `next-step` 没有用户插话：不自动开新轮次，保持 idle | 单测：`followup` 未被调用 |
| A3 | 只有非用户来源的 `next-step` 消息：不移动、不唤醒 | 单测：context 留在 `nextStep`，`followup` 未被调用 |
| A4 | 多条用户插话：按原顺序逐条接续，不丢不重 | 单测：`followup` 的调用顺序与消息 id 一致 |
| A5 | 非 `aborted/user` 的收尾（parent / disposed / hook / legacy / completed / blocked / error / max-tokens / interrupted / forked）：不触发 | 单测：各 reason 都不调用 `followup`（T5 覆盖全部 10 种） |
| A6 | 停止本身与默认插话行为不回退：工具仍被 abort；不按停止时插话仍等工具批结束 | 既有插件测试不回退；工具中止由 DSH 既有行为保证（T9 有 key 时验，未执行时以代码评审确认）；默认插话时机不在本单元代码路径内 |
| A7 | 更早的 `next-turn` 排队消息顺序不变，插话接在其后 | 单测：已有 `nextTurn` 行时，`followup` 追加在尾部，最终顺序为“旧排队 → 插话” |

## 依赖与前置

- 机制细节（`cancel` 的 `keepInbox`、`steer` → `next-step`、abort 后 `followup` 的 latch 唤醒、`session/event` 的 append 发布窗口）以 [technical-design.md](technical-design.md) 的「数据流的关键事实」为准；DSH 0.2.3-alpha.3 的行为已用真实 agent-loop 用例确认，Web 端到端走查未执行（缺 key）。
- 版本号：v31 已被 `feat/web-egress-search`（提交 `c50c46a`，`docs/versions/v31-web-egress-search/`）占用，故本单元取 v32。
- 本单元不新增 ADR；若后续需要，ADR 0033 已被 `feat/web-egress-search` 占用，取 0034。
- 与 `feat/web-egress-search` 并行：不碰 `web/src/install-profile.mjs` 与 `web/src/cordis.patch.yml`；`docs/architecture/code-map.md` 两边都会改（v32 改插件职责一行，egress 改九行），合并时保留两边的职责行。
- 真实模型走查需要 API key；当前 shell 未看到 `XIAOMI_API_KEY`，单测与 DSH agent-loop 集成用例为主证据，真实走查记为未执行或由所有者补 key 后执行。
