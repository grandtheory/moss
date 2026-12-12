# v20 会话树：持久会话统一为根会话 + 临时子代理 · 测试方案

> 状态：测试方案草稿（2026-12-12），随技术设计一起待 C3 确认。
>
> 关联：[v20 需求](prd.md)（A1–A10）、[v20 技术设计](technical-design.md)、[v20 界面说明](interface.md)。

## 1. 验收映射

| 验收 | 用例 |
|---|---|
| A1 两类 worker 同类、可打开 | T1、T4 |
| A2 ledger/审批/审计不回归 | T1、T2、T5、T16（既有 `MossWebControlTest` 人创建 link 用例覆盖 `WORKER_CREATED`） |
| A3 工具面一致、旧 worker 兼容 | T3、T10 |
| A4 委派与管理工具出现/隐藏 | T8、T9、T10 |
| A5 深度/叶子 | T11、T12 |
| A6 直接子级合并与消息 | T5、T6、T7、T12（`wait_agent`） |
| A7 结果回流与完成 | T4、T12、T13 |
| A8 工作台过滤 | T14 |
| A9 并发/清理 | T11、T15 |
| A10 v14–v19 回归 | T16 |

## 2. 环境与数据

| 项 | 值 |
|---|---|
| JDK / Maven | JDK 25 / Maven 3.9+ |
| Node | 24.x（`node --test`） |
| 本地真实 Host | `LocalWeb` + 内存存储 + DSH `0.2.3-alpha.2`（本地 npx 缓存），`moss-v20` profile |
| 预发/生产 | DSH `0.2.3-alpha.3` + 真实 OIDC；实现后走查 |
| 数据 | 主会话、项目、人创建 worker、`task_spawn` worker、旧子代理 worker（兼容样本）、各自 helper；不写生产 |

## 3. 第一部分用例

### T1 · `task_spawn` 创建根会话

**前置**：假 `ctx`（`workspaceRegistry.create`、`sessionController.create/prompt`、`approval.request`、Control `request`）；项目 `taskId=t_1`，`cwd=<ws>/tasks/t_1`。

**步骤**：主会话调 `task_spawn({ taskId:'t_1', label:'A', brief:'做 A' })`，审批 `allowed-once`。

**期望**：

- 调用顺序：审批 → `workspaceRegistry.create(cwd, title)` → `POST /moss/web/task/reserve`（`taskId/sessionId/parentSessionId/label/cwd`） → `sessionController.create({ workspaceId, sessionId })` → `sessionController.prompt({ sessionId, mode:'queue', content:[{type:'text',text:'做 A'}], requestId })`。
- 不再调用 `ctx.subagents.startActivation`；不再 `mkdir tasks/t_1/sessions/<name>`；不再有 `E_DIR_EXISTS`。
- 返回 `{kind:'activation', sessionId, taskId:'t_1', label:'A'}`；schema 没有 `name` 参数；`create` 返回的 `sessionId` 必须等于预留 id。
- `SPAWN_PROPOSED/APPROVED` 事件与 v19 一致。

### T2 · `task_spawn` 失败与清理

**步骤/期望**：

1. `workspaceRegistry.create` 抛错 → `E_WORKSPACE_UNAVAILABLE` + `SPAWN_REJECTED {outcome:'workspace-failed'}`；不 reserve、不 create。
2. `sessionController.create` 抛错或返回别的 id → `POST /moss/web/task/spawn-failed`；`SPAWN_REJECTED`；抛出 `E_SPAWN_FAILED` / `E_SPAWN_ID_MISMATCH`。
3. `sessionController.prompt` 抛错 → `spawn-failed`；`E_SPAWN_PROMPT_FAILED`；不重复 reserve。
4. `task/reserve` 抛错 → `SPAWN_REJECTED {outcome:'reserve-failed'}`；不 create。
5. 审批拒绝 → 不 reserve、不 create（与 v19 一致）。

### T3 · 角色分类（根 worker / 旧 worker）

**前置**：Node 假 ctx；三种 header：main（cwd=`/ws`）、root worker（cwd=`/ws/tasks/t_1`，无 origin）、旧 worker（`origin=subagent`，cwd=`/ws/tasks/t_1`）。

**步骤**：`agent/created` → 读 deny；`agent/pre-step`。

**期望**：

- 三者分别是 MAIN / WORKER / WORKER；root worker 与旧 worker 的 deny 相同。
- 主会话路径 context 只为 MAIN 注册。

### T4 · 真实 Host：`task_spawn` worker 像普通会话

**前置**：本地真实 Host，主会话建项目。

**步骤**：

1. 主会话 `task_spawn` → worker 出现在项目列表。
2. 刷新页面，从侧栏点开该 worker → 普通会话页，历史完整。
3. 在 worker 里继续发一条消息 → 正常执行；工具面是 WORKER（无 `task_spawn` 等）。
4. worker 正常结束 → `task_get` 出现 ResultPack、完成未读点亮；主会话收件箱**没有** DSH 父子投递。

**期望**：以上成立；worker 的 session header 无 `parentSession`。

### T5 · Control `GET /moss/web/session/{id}/children`

**前置**：内存 store：主会话、两个项目（各 1–2 个 worker，parent=主会话）、一个 worker 的 helper 不写 ledger。

**步骤**：以主会话 id 调用；再以某个 worker id 调用；再以跨 Principal 的 id 调用。

**期望**：

- 主会话返回所有 `parentSessionId=主会话` 的 worker（含人创建与工具创建），带 `taskTitle`；不含 helper、不含 MAIN 自己。
- worker 调用返回空数组。
- 跨 Principal/未知 id → 404。

### T6 · `list_my_agents` 合并

**前置**：假 Control children（2 个 worker）+ 假 `ctx.subagents.listDescendants`（root + 1 个直接 helper + 1 个孙级 + 别的父级）；再加一个旧 worker 的重复行（ledger 与 catalog 同 id，catalog 有 name）。

**步骤**：主会话调用；worker 调用；helper 调用。

**期望**：

- 主会话：2 个项目子级（kind=project）+ 1 个 helper（kind=helper）；不含孙级/别的父级；旧 worker 只出现一条 project 行，catalog 的 name 合并到该行。
- worker：ledger 子级为空，只返回自己的 helper。
- helper：工具不存在（T9）。
- `live` 由 `ctx.agents.get` 决定；未知子级不产生条目。

### T7 · `message_agent` 路由与拒绝

**前置**：同 T6；假 `sessionController.prompt`、`ctx.subagents.sendMessage`；含旧 worker 的重复行。

**步骤/期望**：

1. 目标是项目子级 → 调用 `prompt`，文本带来源前缀，`requestId` 存在，返回 `messageId`。
2. 目标是 helper → 调用 `sendMessage`，不调用 `prompt`。
3. 目标是孙级/兄弟/未知 → `E_NOT_DIRECT_CHILD`。
4. 目标项目子级是旧子代理 worker（`prompt` 抛 `session/agent-busy` + "owned by subagent routing"）→ `E_LEGACY_SUBAGENT`，不调用 `sendMessage`；按 id 或 name 结果一致。
5. catalog 读不到时，按项目子级 id 仍走 `prompt`；按 name 才 `E_CATALOG_UNAVAILABLE`。

## 4. 第二部分用例

### T8 · `moss-helper` preset 组合

**前置**：读 `web/src/cordis.patch.yml`（或安装后的 profile patch）。

**步骤**：解析 `preset-moss-helper` 的 plugins。

**期望**：含 persona、time-context、tool-bash（`enableRunInBackground:false`、`promoteOnTimeout:false`）、tool-fs、tool-fs-search（`sampleOverCapGlobResults:false`）、skill-filesystem、tool-skill、tool-todo（`allowParallelInProgress:false`）、tool-web；不含 tool-pwsh、jobs、schedule、ask-user、goal、present、office、cordis、plugin-manager、subagent、subagent-control、workflow；`id` 与 `agent_spawn` 一致；没有 `!!js` YAML 标签/表达式（注释除外）。后两个必填配置缺失会让 preset 在真实 Host 挂载失败。

### T9 · HELPER 角色分类与工具面

**前置**：假 ctx；header `{agentPreset:'moss-helper', origin:'subagent', delegationDepth:1}`（以及 depth 2 变体）。

**步骤**：`agent/created` → 读 deny；`agent/pre-step`。

**期望**：

- 分类 HELPER；deny 含 `task_*`、`result_submit`、`agent_spawn`、`list_my_agents`、`message_agent`、Goal、`present`、`list_agents`、`send_message`、`wait_agent`；`schedule_*`、`job_*`、`ask_user_question` 由 preset 不挂载保证不可见（不在 deny 集合里）。
- 不含干活工具（`bash`/`read`/`read_image`/`write`/`edit`/`glob`/`grep`/`web_fetch`/`web_search`/`skill`/`todo_write`）。
- 不注册主会话路径 context；不查 Control。

### T10 · MAIN / WORKER 工具面

**前置**：同 T3；另测 v19 的 REMOVED。

**期望**：

- MAIN deny 含 `result_submit`、`list_agents`、`send_message`、v19 REMOVED；不含 `wait_agent`、`agent_spawn`、`list_my_agents`、`message_agent`。
- WORKER deny 含 MAIN_ONLY 与 REMOVED；不含 `wait_agent`、`agent_spawn`、`list_my_agents`、`message_agent`、`result_submit`。
- PENDING deny 含 `agent_spawn`、`list_my_agents`、`message_agent`。

### T11 · `agent_spawn` 参数、深度与调用

**前置**：假 `ctx.subagents.startActivation`、假 `workingDirectory.get`。

**步骤/期望**：

1. 主会话（depth 0）调 `{brief:'查一下'}` → `startActivation` 收到 `{provider:'spawn', agentPreset:'moss-helper', maxDepth:2, delivery:'parent', cwd:<父当前目录>}`，返回 `{kind:'activation', sessionId, label}`；不调 Control、不弹审批。
2. helper（`agentPreset='moss-helper'`）调用 → `E_HELPER_LEAF`，不调用 `startActivation`。
3. `delegationDepth=2` 的会话调用 → `E_HELPER_LEAF`。
4. `brief=''` → `E_BAD_ARGS`。
5. `workingDirectory` 不可用时退回 header cwd。
6. `startActivation` 抛 `ACTIVATION_LIMIT_REACHED` → `E_CAPACITY`；`DUPLICATE_AGENT_NAME` → `E_NAME_TAKEN`；`DEPTH_EXCEEDED` → `E_DEPTH`；`agent-preset/not-found` → `E_HELPER_PRESET`。

### T12 · 真实 Host：helper 生命周期

**步骤**：

1. 主会话开 helper → helper 第一帧工具 11 个（T9 清单）。
2. helper 完成 → 父会话收到结果消息；`wait_agent` 能等到。
3. 项目子会话（根）开 helper → helper 在项目目录里干活；完成后项目子会话收到结果，再 `result_submit`。
4. helper 尝试开下一级 → 工具不存在；伪造调用按深度拒绝。
5. `task_get` 看不到 helper 的结果包。

### T13 · 完成边界

**步骤/期望**：

- 项目子级（人创建 / 工具创建）结束 → ResultPack + 完成未读；主会话不收到父子投递。
- helper 结束 → 父会话收件箱消息；`task_get.results` 不含 helper。
- helper 不能 `result_submit`（工具没有；伪造时 Control 403/404）。

### T14 · 工作台过滤（走查）

**前置**：客户端已有 `visibleContentHits`：内容命中只保留主会话与 ledger 项目会话；标题命中同样只遍历 ledger 会话。

**步骤**：真实 Host 里让主会话和项目子会话各开一个 helper，然后搜索 helper 的正文关键词与名称。

**期望**：搜索结果、侧栏、项目区、待处理都不出现 helper；父会话 DSH 子代理切换器仍可见；主会话/项目/项目子会话列表与 v19 一致；客户端无代码改动。

### T15 · 失败与清理

**步骤/期望**：

- 缺 `moss-helper` preset → `agent_spawn` 返回 `E_HELPER_PRESET`，无半成品会话。
- DSH 并发满 → `E_CAPACITY`，父会话可重试。
- 父会话结束/取消 → DSH 释放 helper；未完成 helper 不再投递；不留下侧栏/待处理残留。
- Host 重启 → helper 结束；根 worker 可 resume；旧子代理 worker 只能看历史。

### T16 · 完整回归

1. `mvn -B -f core/pom.xml verify`（本地 DSH `0.2.3-alpha.2`；`sessionController.create` / preset / `maxDepth` / `listDescendants` 的 alpha.3 行为由预发走查复核，对应 T4/T12/T15 的预发版本）
2. `node --test web/test/*.test.mjs`
3. `python3 scripts/check_docs.py`
4. `code-audit`（R1–R13）
5. v14–v19 的 `task_spawn` 审批、`result_submit`、待处理、`schedule_*`、断线恢复、分支

## 5. 结果

自动化与审计结果见 [evidence/local-2026-12-12.md](evidence/local-2026-12-12.md)。真实 Host 已跑通 T4/T12/T14/T15 的非 UI 核心链路（stock `sessionController` 建根、worker 继续、helper 工具面/释放、ledger 子级过滤）；模型工具包装、审批卡、浏览器点击级走查与预发 `alpha.3` 未执行，见证据文件「未覆盖」。

## 6. 已知问题

- 项目 worker 的完成信号仍是 ResultPack/完成未读，无父子投递（Q1）。
- 旧子代理 worker 不能被 `message_agent`（`E_LEGACY_SUBAGENT`），只能看历史；它与 catalog 行按 id 去重，按 name 也不会走子代理通道。
- helper 的 `bash` 关闭后台运行与超时转后台；需要长任务时同步跑完。
