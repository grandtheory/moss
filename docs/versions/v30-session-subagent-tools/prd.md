# v30 · 会话与子代理工具命名统一（需求）

> 修正说明：初稿基于旧 main 的代码，误以为 `message_agent` 仍同时处理项目会话与子代理。核对 `fa19cf0` 后确认 v27（ADR 0029）已完成消息拆分：`message_agent` 只发子代理，项目会话走 `session_continue`，另有 `session_overview` / `session_stop`。本单元因此收敛为**命名统一 + `list` 收窄**。

## 用户与场景

- **谁在用**：Moss 平台里的模型会话——主会话（MAIN）负责派项目会话（WORKER）、开临时子代理（Subagent）、给它们发消息、看会话摘要；项目会话负责做项目内的活并开自己的子代理。其次是维护这套工具的开发者。
- **场景**：主会话把一件事拆给项目会话或子代理后，需要**看见**它们、给它们**发消息**、等它们**回到本会话**。
- **现在的问题**：能力已经齐了，但命名和对象对不上，模型容易误判：
  - `task_spawn` 名字是 `task_`，实际创建的是项目**会话**；而项目会话的其它工具已经是 `session_overview` / `session_continue` / `session_stop` 一族。
  - `agent_spawn` / `message_agent` 名字是 `agent`，实际只操作**子代理**。
  - `list_my_agents` 同时列**项目会话**和**子代理**，`my` 里还包含人创建的项目会话，名不副实；项目会话其实已有 `session_overview` / `task_get` 两条发现路径。
- **现在用什么替代**：模型只能靠工具描述和返回里的 `kind` 字段自己区分，树变深或语义重叠时容易误判“我能看到谁、能给谁发消息”。

## 范围

### 做

1. **session 族命名对齐（沿用现有 `session_*` 前缀）**：
   - `task_spawn` → `session_spawn`（创建一个项目会话；行为不变）。
2. **subagent 族命名统一**：
   - `agent_spawn` → `subagent_spawn`（行为不变）；
   - `list_my_agents` → `subagent_list`，**只列本会话的子代理**，不再返回项目会话；
   - `message_agent` → `subagent_message`（行为不变：只发子代理，项目会话目标仍回 `E_USE_SESSION_CONTINUE`）。
3. **发现路径归位**：项目会话继续由 `session_overview`（摘要）与 `task_get`（会话 + 结果包）发现；`subagent_list` 不再承担项目会话发现。
4. **角色可见性**：session 族（`session_spawn`、`session_overview`、`session_continue`、`session_stop`）**只给 MAIN**；subagent 族（`subagent_spawn`、`subagent_list`、`subagent_message`）给 MAIN 与 WORKER；`wait_agent` 保持现状（原生工具，只等子代理收件箱）。
5. **同步面**：`tool-catalog.json` 基线、`ToolCatalogBaselineTest`、角色提示词（MAIN/WORKER 工具面文案）、审批跳过规则（原 `task_spawn`）、部署/门户工具白名单（`.github/workflows/*`、`core/portal/.../application.yml`）、相关测试、架构文档指针、新 ADR 0032。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 不新增 `message_session` | 项目会话的发送/继续已由 `session_continue` 覆盖（v27 / ADR 0029），再建一个是第二套真相 | 无 |
| 不改 `message_agent` → `session_continue` 的路由行为 | v27 已完成拆分，本单元只改名，不改语义 | 无 |
| 不改工作台 GUI | 本次只动模型工具面，界面没有变化 | 无 |
| 不新增会话可观测（上游 `dsh-tool-session-query` 的 `session_*` 工具） | 这是另一类能力（读会话历史/事件），与命名统一解耦 | 需要“主会话看项目会话在干嘛”时，另立 v31 |
| 不改 `task_create` / `task_update` / `task_list` / `task_get` 的名字 | 它们管理的是**项目**（task 容器），不是会话；改名会把项目和会话混在一起 | 无 |
| 不改 `session_overview` / `session_continue` / `session_stop` 的名字 | 它们已经是正确的 session 族命名 | 无 |
| 不保留旧工具名的别名或兼容层 | 这是内部模型工具面，可一次性切换；保留双名会让模型和测试出现第二套真相 | 若有外部脚本依赖旧名（暂未发现） |
| 不改 Control 的 HTTP 端点 | 本次只改模型工具名与 web 插件内部路由，端点契约不变 | 无 |
| 不改写 v14–v29 历史版本文档（prd / technical-design / test-plan 等记录）里的旧名 | 历史文档记录的是当时的事实；但提示词活文档 `v24-prompt-layers/prompts.md` 与 `moss-session-prompt.mjs` 逐字同步，属实现正文，必须随新名更新 | 无 |
| `wait_agent` 不改名为 `wait_subagent` | 它是 DSH 原生工具；改名要额外包一层并藏原生，收益小、风险高 | 若后续要做彻底对称的 subagent 命名 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `web/src/moss-agent-tools.mjs` | 否 | 子代理工具：`subagent_spawn` / `subagent_list` / `subagent_message`（`list` 收窄） |
| `web/src/moss-task-tools.mjs` | 否 | `task_spawn` → `session_spawn` |
| `web/src/moss-session-tools.mjs` | 否 | 引用检查（session 族本身不改） |
| `web/src/moss-role-tools.mjs` | 否 | 角色可见性数组与 deny 列表 |
| `web/src/moss-session-prompt.mjs` | 否 | 角色提示词里的工具面文案 |
| `web/src/moss-tool-guard.mjs` | 否 | 工具名相关的策略/审计引用 |
| `web/src/moss-attention-approvals.mjs` | 否 | 原 `task_spawn` 审批去重规则 |
| `web/src/moss-runtime-plugin.mjs` | 否 | 工具名/事件引用（如有） |
| `web/src/cordis.patch.yml` | 否 | 插件装配注释/配置（如有工具名） |
| `core/harness/src/main/resources/tool-catalog.json` | **是（共享面）** | 全局工具风险/范围基线 |
| `core/harness/src/test/java/.../ToolCatalogBaselineTest.java` | **是（基线测试）** | catalog 基线与 MOSS_TOOLS/MODEL_VISIBLE 断言 |
| `core/application/.../SessionService.java` | 否 | 注释里的旧工具名同步（不改逻辑） |
| `core/application/.../port/SessionStore.java` | **是（共享面；仅注释，不改签名）** | 注释同步 |
| `core/harness/.../MossWebControl.java` | **是（共享面；仅注释，不改端点/逻辑）** | 注释里的旧工具名同步 |
| `core/portal/src/main/resources/application.yml` | **是（部署白名单）** | `tool-guard-allow` 默认值 |
| `.github/workflows/online-deploy.yml`、`staging-deploy.yml` | **是（部署白名单）** | 发布流水线的工具校验 |
| `web/test/moss-{agent,task,role,session-prompt,tool-guard,attention-approvals}-*.test.mjs` | 否 | 对应插件测试 |
| `docs/versions/v30-session-subagent-tools/{prd,technical-design,test-plan}.md` | 否 | 本交付单元 |
| `docs/decisions/0032-session-subagent-tool-naming.md` | 否 | 命名约定决策 |
| `docs/versions/v24-prompt-layers/prompts.md` | **是（提示词源，活文档）** | 与 `moss-session-prompt.mjs` 逐字同步的提示词正文，改工具名必须一起改；不受版本目录冻结限制 |
| `docs/architecture/code-map.md` / `overview.md` | **是（架构文档）** | 工具面清单/说明需同步新名 |
| `README.md` | 否 | v14 历史叙述里的工具名同步 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 模型工具面出现 `session_spawn`、`subagent_spawn`、`subagent_list`、`subagent_message`；不再出现 `task_spawn`、`agent_spawn`、`list_my_agents`、`message_agent` | 插件测试断言注册名集合；`tool-catalog.json` 与 `ToolCatalogBaselineTest` 基线断言 |
| A2 | `subagent_list` 只返回本会话的子代理，不返回项目会话 | 插件测试：ledger 有项目子级时结果不含它 |
| A3 | `subagent_message` 只对子代理投递；目标为项目会话时返回 `E_USE_SESSION_CONTINUE`，目标不存在时返回 `E_NOT_DIRECT_CHILD` | 插件测试：项目会话 id / 子代理 id / 不存在 id 三条路径 |
| A4 | `session_continue`、`session_overview`、`session_stop` 行为不变，仍仅 MAIN 可用 | session-tools 既有测试不回退；role-tools 测试断言 MAIN-only |
| A5 | session 族对 WORKER 不可见；subagent 族对 WORKER 可见；`wait_agent` MAIN/WORKER 都可见 | `moss-role-tools` 测试断言各角色 deny 集合 |
| A6 | `task_get` 与 `session_overview` 仍能发现项目会话，`session_continue` 仍能按 `taskId + sessionId` 接续 | `moss-task-tools` / `moss-session-tools` 既有用例不回退 |
| A7 | 工具白名单同步新名：`core/portal/.../application.yml` 的 `tool-guard-allow` 与两个部署 workflow 的工具校验都含新名、不含旧名 | 文本断言/部署脚本校验 |
| A8 | 角色提示词与 `tool-catalog.json` 同步新名，`ToolCatalogBaselineTest` 绿 | `mvn verify` + 提示词测试 |
| A9 | 当前源码、配置与部署白名单中不再以旧名注册/调用工具；v30 文档与 ADR 中作为「原 xxx」映射说明的旧名不计 | `grep -rnE "\b(task_spawn|agent_spawn|list_my_agents|message_agent)\b"` 扫 `web/src`、`web/test`、`core`、`.github/workflows`、`application.yml`（退出 1 = 0 命中；排除历史版本文档与 v30/ADR 的映射说明） |

## 依赖与前置

- v29 已合并（`origin/main` `fa19cf0`），`tool-catalog.json` / `moss-session-prompt.mjs` 无并行占用。
- 新 ADR 编号 0032（已用 `python3 scripts/next_number.py --claim 0032` 确认可用后创建；0031 已被 v29 SkillMaster ADR 占用）。
- 不改 Control HTTP 端点，无跨仓依赖。
- 会话可观测（`dsh-tool-session-query`）不在本单元；需要时另立 v31。
