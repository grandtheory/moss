# Phase 0 Spike · DSH subagent 能否承载 child Session

> 状态：spike 完成；v14 输入，不是契约。
>
> 环境：DSH `0.2.3-alpha.3`，shipped `headless` profile，Xiaomi `mimo-v2.6-flash`，`DSH_HOME=/tmp/moss-spike/dsh-home`。不经过 Moss Web Control，只验证 DSH 内核的 subagent 行为。
>
> **v14 决策更新**：创建子会话改为 `task_spawn` + DSH 原生审批卡；原始 `subagent`/`subagent_fork` 禁用。本文的 spike 证据仍是底层依据。

## 0. 结论

**可以。DSH subagent 足够承载 v14 的 child Session，不需要另造子会话运行时。**

已验证：

- MainSession 可以一次创建多个 child；
- child 有独立 Session、独立 JSONL、`parentSession` / `origin=subagent` / `delegationDepth=1`；
- `send_message` 可以继续已完成的 child（Resume 语义）；
- child 可以 `send_message` 给 parent 提问，parent 回复，child 继续；
- `wait_agent` 可以等 child 结果；child 最终回答自动回到 parent；
- `list_agents` 可以看到 root + child + 容量；
- 默认容量 `limit=8`，默认 `maxDepth=1`；
- `interrupt_agent` 在 dsh-base 默认关闭（`interrupt: false`）；
- child 的 `approval/policy` 固定为 `never`，不能自己发起工具审批。

**最重要的新发现：child 不能做审批动作。** child 的工具审批策略在委派时固定为 `never`；需要审批的动作必须回到 root/MainSession，或者由 child 用 `send_message` 向 parent 提问。

---

## 1. 环境与命令

```sh
export DSH_HOME=/tmp/moss-spike/dsh-home
export XIAOMI_API_KEY="$(cat /path/to/xiaomi.key)"
cd /tmp/moss-spike

# 在 $DSH_HOME/profiles/headless/cordis.patch.yml 里挂 Xiaomi provider
dsh --profile headless --json "Use the subagent tool to create ..."
```

`headless` profile 的 patch（下面这段是 ADR 0019 之前的历史证据；现行 Xiaomi 路由已改走 Anthropic Messages 端点，见 [ADR 0019](../../decisions/0019-mimo-anthropic-messages-endpoint.md)）：

```yaml
- id: llm-pi-ai
  name: '@deepseek-ai/dsh-llm-pi-ai'
  config:
    providers:
      xiaomi:
        apiKeyEnv: XIAOMI_API_KEY
        api: openai-completions
        baseURL: https://api.xiaomimimo.com/v1
        models:
          - id: mimo-v2.6-flash
            name: MiMo V2.6 Flash
            contextWindow: 1048576
- id: llm-deepseek
  disabled: true
- id: llm-deepseek-account
  disabled: true
- id: agent-default-model
  config:
    provider: xiaomi
    model: mimo-v2.6-flash
```

---

## 2. 场景与证据

### 2.1 创建一个 child，等结果

Prompt：

> Use the subagent tool to create one child task whose instruction is exactly: Reply with exactly CHILD-OK and nothing else. Then wait for the child and report its final answer.

关键事件：

```json
{"type":"tool_call","tool":"subagent","input":{"description":"Child replies with CHILD-OK","prompt":"Reply with exactly CHILD-OK and nothing else."}}
{"type":"tool_result","tool":"subagent","result":"started subagent agent-1"}
{"type":"tool_call","tool":"wait_agent","input":{"timeout_ms":300000}}
{"type":"tool_result","tool":"wait_agent","result":"{\"timedOut\":false}"}
{"type":"final","text":"Confirmed — the child task is complete, and its final answer stands:\n\n**CHILD-OK**"}
```

结论：创建、等待、结果回传都成立。

### 2.2 Resume：给已完成的 child 继续发消息

Prompt：

> Create one subagent whose task is exactly: Reply with exactly CHILD-ONE. Wait for it. Then use send_message to that same subagent with exactly: Reply with exactly CHILD-TWO. Wait for the result and report both answers and the subagent name.

关键事件：

```json
{"type":"tool_call","tool":"subagent","input":{"name":"child-one","prompt":"Reply with exactly CHILD-ONE"}}
{"type":"tool_result","tool":"subagent","result":"started subagent child-one"}
{"type":"tool_call","tool":"wait_agent","result":"{\"timedOut\":false}"}
{"type":"tool_call","tool":"send_message","input":{"agent":"child-one","message":"Reply with exactly CHILD-TWO"}}
{"type":"tool_result","tool":"send_message","result":"message delivered to agent child-one"}
{"type":"tool_call","tool":"wait_agent","result":"{\"timedOut\":false}"}
{"type":"final","text":"Done. The subagent name is **child-one**.\n\n- First task reply: **CHILD-ONE**\n- Second task reply (after send_message): **CHILD-TWO**"}
```

结论：已完成 child 可以继续，同 `session_id`，不需要新建 Session。对应产品上的 **Resume**。

### 2.3 两个 child 并行 + list_agents

Prompt：

> Create two subagents: one named alpha with task 'Reply ALPHA', one named beta with task 'Reply BETA'. Wait for both. Then call list_agents and report the raw tool result.

关键输出：

```text
Subagent capacity: running=1, limit=8
lead [running] — root agent
alpha [running] — Reply ALPHA task
beta [inactive] — Reply BETA task
```

稍后：

```text
Subagent capacity: running=0, limit=8
lead [running] — root agent
alpha [inactive] — Reply ALPHA task
beta [inactive] — Reply BETA task
```

结论：

- 多个 child 可以并行创建；
- `list_agents` 给出 root + child + 状态 + 描述；
- 默认容量 8，足够 3 个 Task × 2 个 child。

### 2.4 child 向 parent 提问，parent 回复

Prompt：

> Create one subagent named asker. Its task: First use send_message to lead asking exactly 'NEED-INPUT: which color?'. Then wait for the lead's reply. When the lead replies, answer with exactly the color the lead gave. As lead, after creating asker, wait for the message, reply with 'blue', then wait for asker and report its final answer.

关键事件：

```json
{"type":"tool_call","tool":"subagent","input":{"name":"asker",...}}
{"type":"tool_result","tool":"subagent","result":"started subagent asker"}
{"type":"tool_call","tool":"wait_agent","result":"{\"timedOut\":false}"}
{"type":"tool_call","tool":"send_message","input":{"agent":"asker","message":"blue"}}
{"type":"tool_result","result":"message delivered to agent asker"}
{"type":"tool_call","tool":"wait_agent","result":"{\"timedOut\":false}"}
{"type":"final","text":"asker's final answer: **blue**"}
```

结论：child 可以通过 `send_message` 向 parent 提问，parent 回复后 child 继续。**这就是「Session 提问 → MainSession → 用户」的底层能力。**

### 2.5 child Session 的持久化元数据

child 的 JSONL 头：

```json
{"type":"session","id":"d1d9ed07-...","cwd":"/private/tmp/moss-spike","parentSession":"session-72a6afce-...","isSeeded":false,"origin":"subagent","delegationDepth":1}
{"type":"subagent/descriptor","data":{"version":3,"mode":"continuable","provider":"spawn","label":"Reply BETA task"}}
{"type":"model/selection","data":{"provider":"xiaomi","model":"mimo-v2.6-flash"}}
{"type":"sandbox/mode","data":{"mode":"workspace-write","source":"delegation"}}
{"type":"approval/policy","data":{"policy":"never","source":"delegation"}}
```

结论：

- child 有独立 Session 与独立 JSONL；
- `parentSession` / `origin=subagent` / `delegationDepth=1` 可直接用于产品 ledger；
- `subagent/descriptor.label` 是创建时的 description，可作为 Task/child 的显示名；
- child 的 approval policy 是 `never`。

child 的最终回答也在自己的 JSONL 里：

```json
{"type":"assistant/message","data":{"turn":1,"step":1,"message":{"role":"assistant","content":[{"type":"text","text":"CHILD-ONE"}]}}}
{"type":"turn/end","data":{"turn":1,"reason":{"kind":"completed"}}}
```

结论：ResultPack 可以从 child 的最后一条 `assistant/message` + `turn/end` 提取。

### 2.6 配置：容量、深度、中断

`dsh --profile headless --dump-config` 相关行：

```yaml
- id: subagent
  name: '@deepseek-ai/dsh-subagent'
- id: subagent-spawn-in-process
  name: '@deepseek-ai/dsh-subagent-spawn-in-process'
  config:
    providerName: spawn
- id: tool-subagent-control
  name: '@deepseek-ai/dsh-tool-subagent-control'
  config:
    interrupt: false
- id: tool-subagent
  name: '@deepseek-ai/dsh-tool-subagent'
  config:
    provider: spawn
    toolName: subagent
- id: tool-subagent-fork
  name: '@deepseek-ai/dsh-tool-subagent'
  config:
    provider: fork
    toolName: subagent_fork
```

结论：

- `interrupt_agent` 默认不可用；v14 要 cancel 需在 profile patch 打开 `interrupt: true`，或先只做「停止当前轮」。
- `maxActiveSubagents` 未显式配置，默认 8；`maxDepth` 默认 1。
- 一个 Host 内所有 child 共享同一个 patch/模型/persona。

---

## 3. 对 v14 的直接结论

1. **child Session 用 DSH subagent，不另造运行时。**
2. **Task 是产品层文件夹**：child 通过 `parentSession` + 产品 `task_id` 归类；不要映射到 DSH `team_task`。
3. **Resume = `send_message`**：同一 child session，不新建，不需要审批。
4. **Create = `subagent` / `subagent_fork`**：需要在产品层加一道 spawn consent；DSH 本身不审批创建。
5. **child 不能做审批动作**：`approval/policy=never`。需要审批的外部动作必须回到 root/MainSession；child 只能：
   - 用 `send_message` 向 parent 提问；
   - 或在最终结果里报告 blocked。
6. **ResultPack 可从 child 的最后 assistant message 提取**；parent 也会收到自动结果通知。
7. **UI 可以先用 DSH 的 subagent 分栏**：child 可点击、可继续、可 Stop（当前轮）。
8. **v14 先接受一个 Host 一个模型/persona**；per-session 配置放后续。

---

## 4. 仍需在 Moss Web Host 里验证的接缝

headless spike 不经过 Moss 插件与 Tool Guard，因此以下需要在真实 Web Host 里补验：

- `moss-runtime-plugin.mjs` 当前对 `origin=subagent` 直接 return；改成采纳 child 后，`session/created` / `subagent/start` 是否都能稳定拿到 `parentSession` 与 label；
- `moss-tool-guard.mjs` 是否仍把 child 的工具调用归到 root；
- spawn consent 放在 `tools/execute` 拦截，还是 action card；
- Web UI 的 subagent 分栏是否在 Moss session controller 投影下正常显示；
- child 的 `approval/policy=never` 在 Web Host 是否一致；
- child JSONL 是否落在 Principal 的 `sessions/` 根下（预期是）。

---

## 5. 建议的下一步

1. 在 Moss Web Host 做一次最小 Web spike：MainSession → `subagent` → 子智能体分栏出现 → 点进去继续 → 结果回 MainSession。
2. 通过后再进 v14 需求/技术设计：`tasks`、`sessions` 角色、`attention_items`、`session_events`。
3. spawn 审批 MVP 用 DSH action card；产品级「需要你」队列后续接管。
