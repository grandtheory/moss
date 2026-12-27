# Moss 架构总览

> 状态：架构基线（bootstrap）。本文描述**目标架构与边界**；当前实现范围见 [README Status](../../README.md#status)。
> 图：[system-diagram.html](system-diagram.html)
> 代码地图：[code-map.md](code-map.md)
> 决策：[ADR 0001 安全边界](../decisions/0001-security-boundary.md)、[ADR 0002 身份映射](../decisions/0002-identity-mapping.md)

## 1. 目标

Moss 在 DSH 之上提供多租户 Agent 框架：

- 每个 Principal 有独立 Workspace、Agent、Session 和 Runtime；
- PostgreSQL 管身份、归属、权限与审计；
- NAS 存 Workspace 文件与内部 Session 字节；
- DSH 是可替换的执行内核，通过 `KernelRuntimeFactory` 启动；
- 飞书等渠道是后续 adapter，不进入 core。

## 2. 领域模型

```text
Tenant
  └─ Principal（human / agent）
       ├─ Workspace（1:1）
       ├─ Agent（main@<principal>）
       └─ Session（绑定）
            └─ Runtime（一个 active Session 一个 Runtime）
```

| 对象 | 含义 | 权威 |
|---|---|---|
| Tenant | 租户边界 | PostgreSQL |
| Principal | 业务身份；一个 Principal 可绑定多个渠道身份（`principal_identities`），agent 归属 human | PostgreSQL |
| Workspace | Principal 的文件根；1:1 | PostgreSQL + NAS |
| Agent | Principal 名下的执行配置 | PostgreSQL |
| Session（绑定） | `sessions` 行：归属、状态、创建/最近活动/结束时间 | PostgreSQL |
| Session（字节） | DSH JSONL | NAS |
| Runtime | 执行 Session 的进程 | 进程内注册表 |

**关键区分**：PG 管 Session 的归属与元数据，不存 Session 正文；DSH JSONL 是执行态，不是审计真相。Turn/工具审计事实已由 v3/v9 落到 PG（`tool_authorizations`、`web_turns`）；v14 的产品事件（Task / Attention / ResultPack 变更、`TURN_*`、`SPAWN_*` 等）落在 `session_events`。跨入口统一的持久化 Turn 账本仍待后续。C2a 的 `TurnLedger` 仍是进程内的“session → 在途 turn”登记，审计持久化由 store 负责。

> 上表是**目标权威**。v3 已接入 PostgreSQL：身份、归属与会话绑定以 PG 为准；会话正文仍在
> DSH JSONL。v4 已实现每 Principal UID 的文件隔离（Linux + `setpriv`，默认 required）；
> v5 已接入 Agent 默认配置与 Session 级模型选择，Provider 目录是构建期内置只读目录；
> C2a 已落地 `principal_roles`/`principal_tool_grants`、Tool Guard 授权/审批/工具审计与进程内 turn 绑定；v7 已把执行面接到 DSH，一期只做平台 allow/deny（审批关闭，ask 直接 deny）。
> 统一持久化 Turn 账本与管理面仍未实现；v14 已新增 Task / Attention / ResultPack 与 `session_events` 等产品事件。

## 3. 三层平面

### 管理面

- Tenant / Principal / Workspace / Agent / Session 绑定；
- Principal 角色与工具授权（`principal_roles` / `principal_tool_grants`，C2a）；
- Session lease/fencing（后续）；
- 跨入口统一的持久化 Turn 账本（后续）；工具审计事实已由 C2a 落 PG，v14 产品事件已落 `session_events`。

### 执行面

```text
MossServer / MossHarness（harness 宿主）
  → TurnGateway
    → TurnService
      → KernelPort
        → SessionKernelRegistry        sessionId → KernelRuntime
          → KernelRuntimeFactory       启动策略
            → DshRuntimeFactory        本机 DSH（adapters/dsh）
            → SandboxRuntimeFactory    后续，可选、可共用
```

- **Web 入口（v9/v10）不走这条链**：`moss web` 启动一个 Principal 的 stock DSH Host，Turn 由 DSH 执行，Moss 通过 `agent/pre-step` 授权、通过 DSH 事件与 `web_turns` 审计；`TurnGateway` 仍是飞书/CLI 的执行入口。见 [v9 技术设计](../versions/v9-moss-web-entry/technical-design.md) 与 [ADR 0008](../decisions/0008-dsh-web-host.md)。
- **v10 门户（M1 已实现；v46 起入口在 `services/portal`）**：`services/portal`（Spring Boot）是浏览器入口，做 Grand Theory OIDC client、Moss 会话、`sub → Principal`、Host 管理器与到 Host 的 HTTP/WebSocket/SSE 反代；Host 仍是 DSH Web Host 子进程。BFF 与 Control/Host 管理器在同一个 JVM，DSH token 只在服务端。v47 起同一入口新增只读本地 Agent BFF/SSE 代理：以每 Principal 的 Main Agent（`main@<principalId>`，`moss.main-agent`）Lattice 节点身份按 `PEER` 有效边只读调用本地 Project Agent，不写本地项目/会话/待办元数据到 Moss PG、不做项目/会话缓存（仅复用既有 `portal_events` 写本地 Agent 审计，不新增迁移）；见 [ADR 0051](../decisions/0051-portal-main-agent-nodes-and-local-project-agent-readonly.md) 与 [v47 技术设计](../versions/v47-portal-agent-onboarding/technical-design.md)。见 [v10 技术设计](../versions/v10-moss-portal/technical-design.md) 与 [ADR 0009](../decisions/0009-moss-portal-bff.md)。
- **v14 个人工作台（已实现，本地验证）**：每个 HumanPrincipal 一个 MainSession；Task（界面称「项目」）是归类单位；ResultPack / Attention 落 PG，Web 界面扩展现有 DSH Web。Worker 有两个创建入口：MainSession 的 `session_spawn`（DSH 原生审批）和用户从项目行直接创建（v15 起，无需审批，审计 `WORKER_CREATED` actor=HUMAN）。见 [v14 技术设计](../versions/v14-personal-workbench/technical-design.md)、[v15 技术设计](../versions/v15-human-worker-session/technical-design.md) 与 [ADR 0016](../decisions/0016-personal-workbench-runtime.md)、[ADR 0017](../decisions/0017-dsh-web-product-surface.md)、[ADR 0018](../decisions/0018-v14-audit-corrections.md)、[ADR 0020](../decisions/0020-human-created-project-worker.md)。
- **v20 会话树（已合并，2026-12-12）**：所有持久项目会话（`session_spawn` 与人创建）统一为 DSH 根会话，走同一个 stock `sessionController.create`；主会话是特殊根会话。只有子代理（Subagent）才是 DSH 子代理会话。见 [ADR 0026](../decisions/0026-persistent-sessions-as-roots.md) 与 [v20 技术设计](../versions/v20-session-subagents/technical-design.md)。
- **v27 主会话调度台（已实现，本地验证）**：Task 收敛为名称/描述/项目提示词；MAIN 通过 `session_overview` / `session_continue` / `session_stop` 管理项目会话，项目会话的唤醒仍走 stock `sessionController.prompt`，停止走 stock `sessionController.cancel`；`subagent_message` 只给子代理。会话摘要由 Task / Session / ResultPack / `TURN_ENDED` 派生，不建表。见 [ADR 0029](../decisions/0029-light-projects-and-session-continuation.md) 与 [v27 技术设计](../versions/v27-main-dispatch/technical-design.md)。
- **v31 网页出口与搜索（已实现，本地验证；待部署）**：生产出口是 CI/CD 管理的 mihomo 策略代理（`GEOSITE,cn` 与指定国内域名直连，其余走 IPRoyal 住宅；Host 经 `HTTPS_PROXY` 使用）；`moss-web-search` 向 DSH `ctx.web` 注册 `moss` search provider（火山引擎），模型仍只用 `web_search` / `web_fetch`。见 [ADR 0033](../decisions/0033-web-egress-and-search.md) 与 [v31 技术设计](../versions/v31-web-egress-search/technical-design.md)。
- **v33 子会话回传（已实现，本地验证）**：MAIN 通过 `session_continue` / `session_spawn` 派发或创建的项目会话（WORKER）在完成或失败时，runtime plugin 按轮来源把自包含简报经 stock `sessionController.prompt` 投回主会话并唤醒它；人触发与停止/取消不回传。`sessionView` 派生 `lastTurn`（`overview` / `task_get` 可查失败态），新增 `report-context` 读接口与 `SESSION_REPORTED` 审计事件。见 [ADR 0034](../decisions/0034-child-session-completion-report.md) 与 [v33 技术设计](../versions/v33-session-report/technical-design.md)。
- **v34 主会话调度升级与生命周期（已实现）**：不修改 DSH 核心，通过独立 Cordis 插件组合能力——`moss-main-dispatch` 提供方案级一次确认的 `session_dispatch`（plan/execute，最多 8 目标、并发 1–3，审计 `DISPATCH_PROPOSED/EXECUTED`）；`moss-pending-interactions` 提供待处理转达桥与 `attention_answer` / `attention_decide`（审批经 DSH 原生确认）；`SessionState` + `SessionStateProjector` 独立承担七态读模型与 counts；`session_detail`、`subagent_stop` 与 `session_stop clearQueue` 补齐主会话观察/控制；Host dispose 改为可续的 `DORMANT`（V11 迁移），`ENDED` 才是终态；侧栏增加「全部 / 活跃 N」视图切换。见 [ADR 0035](../decisions/0035-main-session-dispatch-and-session-lifecycle.md) 与 [v34 技术设计](../versions/v34-main-session/technical-design.md)。
- **v35 Android App 会话完成通知（已实现，自动验证通过；预发红色 APK 已构建并完成模拟器 + vivo 真机主会话部分走查，生产 APK 重建与其余真机/OEM 走查待执行；真机走查包 `7ce91c86…`，2026-12-23 审计修复后重建包 `c27da008…` 仅通过构建/签名校验）**：独立 `NotificationService`/`NotificationStore`/`NotificationDeliveryPort` 模块消费 `MossWebControl` 正常完成事件（自动回执 `CHILD_REPORT` 跳过），按 Principal + 设备持久化配对、设备、事件与投递（V12）；Portal 提供设置 API（cookie + 同源 Origin）、设备 Bearer API 与 SSE 长连接（24h 补发、ACK/去重、Web standalone presence 前台抑制）；通知点击经 `/portal/open?session=` 保留登录目标后由工作台深链打开对应会话；`moss-notifications-client` 提供设置「通知」分区；Android TWA 通过 `apply-overlay.py` 注入原生前台服务（`specialUse`）、Keystore 凭证与系统通知渠道，不依赖 GMS/FCM 或厂商推送 SDK。见 [ADR 0036](../decisions/0036-android-completion-notifications.md) 与 [v35 技术设计](../versions/v35-app-notifications/technical-design.md)。
- **v37 委托地基（已实现并合并 `main`，PR #73 / `9c0e3ef`）**：Control 持有的 A2A Task 风格 Assignment 账本（`assignments` / `assignment_deliveries` / `assignment_reports`，事实 + 读取派生阶段）、`Moss Agent Envelope v1` 与既有派发/回传/停止/清队/Attention 接入；工作台聊天流在 `moss-workbench-client` 中把信封消息渲染为右侧类型色 ASSIGNMENT/REPORT 卡片（折叠、纯图标复制干净正文、产物打开宿主右侧文件预览、多产物折叠；引用回复留后续统一版本），展示层不改 DSH 内核、模型输入、JSONL 与 Control/PG。见 [ADR 0038](../decisions/0038-assignment-ledger-and-agent-envelope.md)、[v37 界面说明](../versions/v37-delegation-core/interface.md)、[v37 技术设计](../versions/v37-delegation-core/technical-design.md)。
- **v40 模型 Provider 切换（已实现，待提 PR）**：新增 DeepSeek V4.1 Flash（Anthropic Messages 端点）作为第二个内置 provider；模型菜单提供「自动 / DeepSeek V4.1 Flash / MiMo V2.6 Flash」。自动模式由 `moss-model-router` 在 DSH `llm` seam 注册 `moss/auto`，在每轮 `turn/start` 冻结目标（北京时间周一至周五 09:00–12:00、14:00–18:00 非法定节假日走 MiMo，其余含周末/节假日走 DeepSeek；2026/2027 节假日写死、不动态维护），缺 key 显式失败不静默回退；Web 手动切换与默认值沿用 DSH stock `selectModel` 语义（会话选择同时更新默认；CLI/SDK 内置 `SessionModelService` 只影响本会话）。两投影同步（真实 provider 字段一致 + 自动模式投影契约），Host 环境放行 `DEEPSEEK_API_KEY`，部署 workflow 增配 `PROD_DEEPSEEK_API_KEY`/`STAGING_DEEPSEEK_API_KEY` 并直连 DeepSeek 域名。见 [ADR 0040](../decisions/0040-model-provider-switch-and-auto-routing.md) 与 [v40 技术设计](../versions/v40-model-provider-switch/technical-design.md)。
- `TurnGateway` 负责身份进入、一轮、stop/endSession；`MossServer` 负责在途计数、idle 回收与优雅停机；
- `SessionKernelRegistry` 做注册、复用、关闭、idle/stop 生命周期；不自己起调度线程；
- `KernelRuntimeFactory` 决定本机进程、沙箱或远程 Runtime；
- 启动前 `AgentRuntimeLookup` 解析 Agent 默认模型 + Session 选择，`ModelProviderCatalog` 提供构建期内置只读 Provider 目录；
- Runtime 的 cwd 与 `--patch` 只决定默认路径，不是访问控制。

### 存储面

- `tenants/<t>/principals/<p>/` 下的 `workspace/`、`sessions/`、`storages/`、`tmp/`、`home/`、私有 `.dsh-home/`；v4 创建并修正为 700、owner=`os_uid`（`storage/`、`principals/` 为 755，原因见 [`deploy/online/README.md`](../../deploy/online/README.md) 的附件持久化说明），同时修正 v2/v3 遗留目录；
- PG：身份、归属与会话绑定（v3 已实现）；Principal 角色/工具授权与工具审计事实（C2a 已实现）；v14 产品事件落 `session_events`；跨入口统一的持久化 Turn 账本后续补；
- 文件隔离由每 Principal 一个 UID + 目录权限负责；Runtime 通过 `setpriv` 以 `os_uid` 启动。

## 4. 鉴权与隔离

### 4.1 授权主体

所有工具与审批决策的身份是：

```text
(tenant_id, principal_id, workspace_id, session_id, agent_id)
```

`user_id`/`account_id` 只用于渠道认证。

v10 起，Web 入口的渠道身份是 Grand Theory 的 `sub`：`provider=grandtheory`，`externalId=sub`。Grand Theory 是公司唯一 IdP；Moss 只做 OIDC client，不接飞书、不建员工账号。v10 M1 只允许一个测试 `sub`；v12 起按 GT 的 `moss` 角色开放多 Principal，`allowed-sub` 只作应急收窄。

### 4.2 文件隔离（v4 已实现，Linux/required）

- `storage/` 与 `principals/` 为 0755：可穿越、可列目录名（DSH 附件祖先 fsync 需要读）；每个 `p_A/` 及其子树仍只允许 `uid_A`；
- DSH 以 `uid_A` 运行，不能继承网关 UID，不能是 root；
- `bash` 访问 `p_B` 由内核返回 `EACCES`，网关不参与；
- 具体 mode、owner、私有 `HOME`/`TMPDIR`/`DSH_HOME` 与 NAS 挂载前提见 [ADR 0001](../decisions/0001-security-boundary.md) §3。
- **v10 M1 staging 例外**：Host 与 portal 同 UID（`MOSS_PORTAL_FILE_ISOLATION=off`），只用于预发测试；不能当隔离验收。v12 生产门户已恢复 per-Principal UID/`DSH_HOME`（portal 以 `moss` + ambient caps 运行，`setpriv` 切 UID 时清 inheritable/ambient caps）。

目标口径：这层保证文件层隔离，不保证网络、进程或 CPU 隔离；生产门户另按 Principal UID 加 cgroup v2 内存上限（同一 UID 的 Host、会话 runtime 与工具子进程共享；阈值与整组兜底见 [ADR 0037](../decisions/0037-host-memory-cgroup.md) 与 unit 模板），由生产 unit 的环境变量启用，未设置时不启用。v4 默认 `--file-isolation=required`，无法 `chown`/`setpriv` 时拒绝启动；显式 `off` 只用于本地开发并打印警告。真实 DSH 在生产已按每 Principal 的私有 `DSH_HOME` 与 profile overlay 启动（DSH 每次启动重写 `cordis.yml`，整目录只读链接不可用）；隔离模式下 `HOME` 指向该 Principal 的 workspace，`~` 即其自己的空间。见 [ADR 0012](../decisions/0012-principal-profile-overlay-and-home.md)。

### 4.3 Tool Guard（C2a 内核 + v7 执行面已实现）

Tool Guard 是执行前的平台鉴权，不是文件代理，也不替代 DSH 自己的审批：

```text
DSH tools/pre-execute / guards / DSH self-consent
  → moss-tool-guard（v7，tools/execute around wrapper）
  → POST /moss/tools/authorize
  → allow / deny（一期审批关闭，ask 直接 deny）
  → allow 后仍由 DSH 直接访问文件系统
```

边界分工：

- **平台授权**（Moss）：工具目录 `scope`（`SELF` / `CROSS_PRINCIPAL` / `EXTERNAL`）、角色、`max_risk`、路径预检、审计；
- **SELF 的自我审批**（DSH）：`SELF` 工具在 Moss 只 allow/deny，永不 ask；用户自己的 bypass/审批规则留在 DSH；
- **跨边界同意**（Moss）：跨 Principal 或外部资源返回 `ASK`，由资源 owner 或租户审批人决定；调用方不能自批。**v7 一期审批关闭，would-be ask 直接 deny（`E_APPROVAL_NOT_ENABLED`），不产生 pending。**

传输与身份：

- 只绑回环的内部 HTTP，每个 DSH Runtime 一个随机 token；token 绑定 `tenant/principal/workspace/session/agent`，不能跨身份复用；
- v7 插件挂在 `tools/execute`（DSH self-consent 之后、工具体之前），只上报根 `sessionId` + `toolCallId`；子 session 的调用沿用根 session，call id 加子 session 前缀；
- 插件装在共享 `baseHome/plugins`（0444），Runtime 启动要等插件写就绪标记；DSH 对插件激活失败只 warning，等不到标记就启动失败，避免工具裸跑；
- turn id 由服务端 `TurnLedger` 解析，插件不自报 turnId；`SessionKernelRegistry` 在 DSH `turn/end` 终态才结束在途 turn；
- 未命中的工具、缺失授权、审计写入失败一律 deny；审计只落参数摘要，不落完整参数。

不负责：

- `bash` 沙箱；
- 文件系统权限；
- 资源/网络隔离；
- 飞书审批卡（C2b）。

### 4.4 运行沙箱

后续按需引入，可共用。沙箱内每个 Runtime 仍必须以自己的 `uid_A` 运行；否则文件隔离退化。沙箱只增加网络、资源、进程与挂载隔离，不替代文件权限。生产门户已按 Principal UID 落地一层 cgroup v2 内存上限（见 [ADR 0037](../decisions/0037-host-memory-cgroup.md)）；其余资源、网络与进程隔离仍待运行沙箱。

### 4.5 Agent 配置与模型选择（v5 已实现）

配置所有权分三层，Agent 不能越权设置端点或密钥：

| 层 | 可配置 | 权威 |
|---|---|---|
| 全局 | Provider 目录（id、api、baseURL、密钥环境变量名、模型清单） | 构建期内置只读目录（新增需发版） |
| 全局 | 密钥、Provider 凭据 | 部署环境/进程环境；不进目录和 AgentDefinition |
| 全局 | Harness 身份、安全段 | 不可配，保持 DSH 默认；工具策略在 K3 |
| Agent | 默认模型（provider/model/effort）、persona prefix/suffix | `agent_definitions` |
| Session | 当前模型 | `session_model_selections` |

- 没有 AgentDefinition 行时回退到部署默认模型 + 空 persona；
- portal / Web Host 的 Provider 路由来自安装后的 `web/src/cordis.patch.yml`，与构建期目录是两份投影，改一处必须改另一处（见 [ADR 0019](../decisions/0019-mimo-anthropic-messages-endpoint.md)；v40 自动模式投影契约见 [ADR 0040](../decisions/0040-model-provider-switch-and-auto-routing.md)）；
- Session 换模型只写“用户意图”并递增 Runtime generation；在途轮次继续用旧 Runtime，下一次能开始的 prompt 才关闭旧进程（在途期间提交的并发 prompt 按 busy 拒绝），新进程用新模型 `initialize` 后 `session/resume` 同一 Session；
- DSH SDK 没有 `selectModel`，K1 用重启 + resume，换模型有一次进程重启延迟；
- 验证状态：应用层与脚本化 DSH 已通过，PG 用例以 CI 为准，真实 DSH 跨模型验证（v5 T9）尚未执行。

### 4.6 技能（v29）

技能的创建、版本、分享与使用统计由 SkillMaster 承接，Moss 不维护第二份技能库：

- DSH 的 `dsh-skill` registry、stock `skill` 工具与插件自带 provider 全部保留；只把 `skill-filesystem` 的 `includeDefaultRoots` 关掉，个人/项目目录不再是技能来源；
- 模型用 bash 直接跑 `skmr skills search` / `skmr skill invoke`；Moss 不注册 SkillMaster provider、不新增搜索工具、不解析 CLI 输出；
- 客户端插件 `moss-skillmaster-cards` 只读 `tool/call` 的命令文本，按 `skmr` 子命令渲染“搜索词 / 技能地址”卡片（命令带版本时一并显示）；卡片与 bash 行并存；
- SkillMaster 官方守则五条写死进固定事实层提示词（第二句补加载方式），由 `moss-skillmaster` 注册 `moss:skillmaster-rules` section，MAIN/WORKER/SUBAGENT 共享；插件还在 pre-step 给 DSH 的 skill catalog 提醒补通道边界；
- `skmr` 以 Principal 身份运行：portal 按 Principal 把 key 注入 Host 进程；Host 的 `moss-skillmaster` 在 `agent/created` 把 key 写到 Principal home 的 `skillmaster/api.key`（0600），并通过 shellEnv 注册 `DSH_SKILLMASTER_HOME`；`/usr/local/sbin/skmr` wrapper 优先用它（隔离模式回退 `$DSH_HOME`）读取 key，设置 `SKILLMASTER_API_KEY`/`SKILLMASTER_HOME`。DSH 的 bash 工具只注入 `DSH_*`，Host 进程环境不会进模型 shell；全部 Principal 的 key map 不下发到 Host；
- 侧栏 `moss-skillmaster-panel` 用 iframe 内嵌 SkillMaster 控制台，登录在 SkillMaster 自己的页面完成。

细节与兼容性取舍见 [ADR 0031](../decisions/0031-skillmaster-personal-skills-with-plugin-compat.md)。

## 5. 模块边界

```text
core/domain/       pure model
core/application/  use cases + ports
core/adapters/
  dsh/             DSH runtime + DSH plugins/model router resources
  filesystem/      POSIX workspace files
  postgres/        JDBC persistence + Flyway migrations (V1..V14)
core/harness/      共享组装/宿主库 + contract tests + logback/tool-catalog resources
services/portal/   v10 Web 入口（Spring Boot 可执行 jar）：OIDC client、BFF、Host 管理器、v47 本地 Agent 只读 BFF/SSE 代理（localagent）；依赖同版本 core 制品与 lattice-sdk 1.2.0（LatticeNode/LatticeClient）
services/project-agent/  v46 本地 Project Agent 独立实例入口（Spring Boot 可执行 jar）：Project Agent 配置/业务/事件/回环健康端点 + Lattice 适配层；依赖同版本 core 制品与 lattice-sdk 1.2.0，经 `LatticeNode` 出站入网
services/agent-network/  v42 旧独立网络服务目录（保留历史/回滚资产；Agent Network 生产服务已迁 Lattice 仓库）
```

依赖方向：

```text
core/domain ← core/application ← core/adapters
                    ↑
                core/harness（组装/共享库；不提供可部署入口）
                    ↑ 依赖同版本 core 制品（moss-harness/moss-application/moss-adapter-*）
        ┌───────────┴────────────┐
services/portal（+ cn.grandtheory:lattice-sdk 1.2.0：LatticeNode/LatticeClient）   services/project-agent（+ cn.grandtheory:lattice-sdk 1.2.0 的 LatticeNode）
services/agent-network（独立 Maven 工程，不依赖 core；网络协议实现与 SDK 在独立 Lattice 仓库）
```

由 ArchUnit 与独立 Maven 工程/CI 布局-POM 检查共同守门：core 的 `ArchitectureTest` 守无循环与 domain/application/adapters 依赖方向；`services/portal` 的 `PortalArchitectureTest` 守内核内层不反向依赖 portal；`services/project-agent` 的 `ProjectAgentArchitectureTest` 守内层与 portal 不依赖 `projectagent`、内层不依赖 Lattice SDK、legacy Gateway 已删除；`core` 不依赖任何 `services/*`、两服务互不依赖、`core/portal`/`core/project-agent` 与 service 内 core 源码/资源副本不存在由独立 POM/classpath 与 CI 布局/POM 检查约束。v44 对外边界仍见 [ADR 0047](../decisions/0047-project-agent-instance-boundary.md)（其模块位置部分由 ADR 0049/0050 取代），v46 目录/依赖/入网 SDK 决定见 [ADR 0050](../decisions/0050-core-shared-kernel-and-two-services.md)（取代 ADR 0049 的复制/零 core 坐标部分，SDK/契约部分继续有效）；v47 Portal 接入 Lattice 与本地 Project Agent 只读边界见 [ADR 0051](../decisions/0051-portal-main-agent-nodes-and-local-project-agent-readonly.md)（`core` 仅追加 3 个 `PortalEventType` 枚举值，无迁移；`services/portal` 的 localagent 包是 SDK 适配/代理层，`core` 仍不依赖 SDK 或任何 `services/*`）。

## 6. 非目标

- 飞书 channel（后续 adapter）；
- 卡片协议与渲染；
- 多 Agent 组织 / 共享 Agent / AgentPrincipal / 跨组织开放 A2A；v14 的个人工作台只支持单 Principal 下的 MainSession + Worker，v37 只在其内部增加单节点 Assignment 账本与信封（见 [0038](../decisions/0038-assignment-ledger-and-agent-envelope.md)）；
- K8s 编排；
- 对外 EndUser 服务。

## 7. 路线

1. Headless harness：创建 Principal/Workspace/Agent，跑一轮 DSH；
2. 权限闭环：每 Principal UID 已在 v4 落地；`principal_roles`/Tool Guard 内核在 C2a 落地，DSH 执行面、工具目录与 DSH 实际工具面对齐、平台 allow/deny 在 v7 落地；审批 UI 与跨边界审批通道仍待后续；
3. 生命周期：idle、stop、resume 已在 v6 落地；lease 留给 K4 后续；
4. 渠道 adapter：飞书；
5. 运行沙箱：按需、可共用。

交付单元编号（v5 文档与 ADR 使用的 K1–K5）：

| 编号 | 交付单元 |
|---|---|
| K1 | Agent 配置、Provider 目录与 Session 模型选择（v5） |
| K2 | 工具面与 DSH profile/bundle |
| K3 | 工具治理：白名单、审批、审计（C2a 内核 + v7 DSH 执行面/工具面已交付；审批 UI 与跨边界审批待后续） |
| K4 | 生命周期：idle、stop、resume、lease（v6 已交付前三项；lease 后续） |
| K5 | 运行入口与管理面（CLI/HTTP/桌面；v6 已交付进程内宿主/CLI，远程入口顺延为 v8） |

## 8. 目标验收

> v2 已在脚本化 DSH 上覆盖归属链/路由层隔离（内存与路径校验）与崩溃/超时，并在本机真实 DSH 上跑通一轮。文件 `EACCES` 已由 v4 的 Linux/CI 探针覆盖；C2a 已交付 Tool Guard 内核与 turn 绑定，v7 已交付 DSH 执行插件，v34 后工具目录为 60 项（42 个 DSH 工具 + 18 个 Moss 工作台工具；v28 新增 `visualize`，v29 纯 CLI 不新增工具；v34 新增 `session_detail` / `session_dispatch` / `attention_answer` / `attention_decide` / `subagent_stop`），并用真实 DSH 契约测试 + 真实 DSH headless 假 guard 验证 allow/deny。完整 `moss serve` + PG 审计仍需有 PG 的环境才能验收。

- 两个 Principal 的 Workspace / Agent / Session 互不可见；
- A 的 `bash` 读写 B 的文件返回 `EACCES`；
- Tool Guard 可以 allow / deny / ask；
- 账本能回答「谁在哪个 Session 对哪个工具做了什么」；
- 不接飞书也能完成以上验证。
## v48 本地节点与单前端本地会话

Portal 复用 stock DSH Web 前端，由 `moss-local-session-client` 仅拦截本地 sessionId 并经 `/portal/api/local-sessions/**`、`/portal/api/local-files/**` 路由；Portal 经 `/node-gateway` 出站 WSS 连接 NodeAgent，NodeAgent 以单条持久 `/api/remote.mux` 调本地 stock DSH。详见 [v48 技术设计](../versions/v48-local-node-single-frontend/technical-design.md) 与 [ADR 0052](../decisions/0052-local-node-single-frontend.md)。
