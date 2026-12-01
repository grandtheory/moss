# v7 工具治理执行面 · 需求

- 状态：需求已确认（所有者，2026-12-02；工具面基线按实际 DSH 工具集修正）
- 交付单元：`v7-tool-guard-execution`
- 前置：[C2a 工具治理内核](../c2-tool-guard/prd.md)、[ADR 0007](../../decisions/0007-tool-guard-contract.md)、[v6 运行入口与生命周期](../v6-runtime/prd.md)
- 关系：本单元是 C2b 的执行面部分；审批 UI、飞书卡、跨 Principal/外部审批不在本单元。

## 用户与场景

- **平台/租户管理员**：在 PG 里配置 Principal 的角色、工具 grant 和风险上限，希望 Agent 每次工具调用都受这组平台策略约束；今天即使 C2a 内核已合并，DSH 也不会调用它，配置等于没有生效。
- **Principal / Agent 使用者**：正常调用自己 workspace 内的工具应当无感通过；未授权工具、超出风险上限、路径逃逸应当被平台拒绝，而不是等 DSH 自己审批。
- **审计/运维**：能查到每次工具调用的 actor、工具、风险、路径摘要、决策和原因；不需要完整参数或文件内容。
- **现在的替代**：DSH 自己的 approval/presets 只管当前会话的自我同意，没有 Principal/Workspace 资源模型；C2a 只有回环端点和状态机，没有执行面。第一期先做“平台配置的 allow/deny”，不做任何人工审批。

## 范围

### 做

1. **DSH 执行前插件**：在 `moss-poc` profile 的每次模型工具调用真正执行前同步调用 Moss 的 `authorize`；`allow` 后调用 `dispatched` 再让工具执行，`deny`（以及任何无法确认的情况）阻止工具执行。技术设计选用 `tools/execute` around wrapper，位于 DSH 自己的 pre-execute/guards 之后、工具体之前。
2. **第一期决策集合只有 allow / deny**：服务端返回 `ask` 时，插件不等待、不轮询、不创建审批，直接按 deny 处理，并记录明确的拒绝原因。审批端口和状态机保留在 C2a，不在本单元启用。
3. **工具面基线**：以 DSH 当前实际注册的工具集合为准（当前 38 个；真实模型请求可见 29–30 个，随 provider 配置变化），不再沿用 v2 文档里的 27 个旧快照；目录逐项声明 `scope` / `risk` / 是否启用 / 是否需要 path。第一期只启用 `SELF` 工具；未来若加入非 `SELF` 工具，授权面会 deny 或（审批开启后）ask，但隐藏它需要另做 DSH 工具面过滤，不在本单元。未知或 disabled 工具一律 deny。
4. **平台授权**：角色、工具 grant、`max_risk`、自己 workspace 内的路径预检都由 Moss 服务端判定；插件上报的风险不作为授权依据。
5. **turn 绑定与审计**：插件只上报 `sessionId` + `toolCallId`；Moss 从 `TurnLedger` 解析当前在途 turn。没有在途 turn、session 不匹配、turn 已结束都 deny。每次 allow/deny 和派发写审计，不记录完整参数、密钥或文件内容。
6. **fail-closed 接线**：token 缺失/错误、端点不可达、响应不合法、超时、审计写入失败，一律 deny；`--tool-guard=off` 时没有端点、不加载插件，现有行为不变。
7. **宿主生命周期**：`--tool-guard=on` 时随 `MossServer.start` 启动端点、为每个 Runtime 签发 token、加载插件；关闭时撤销 token、停止端点。
8. **配置仍由平台通过 PG 完成**：本单元不做管理界面；角色和工具 grant 由现有 `principal_roles` / `principal_tool_grants` 提供，开启 guard 前必须配置，否则全部 deny。
9. **验证**：脚本化 DSH 契约测试（真实 DSH 进程 + 测试插件）覆盖插件加载与 allow/deny 派发；Node 单测覆盖 ASK 按 deny、turn 失败、传输失败；真实 DSH headless + 假 guard 手工跑 allow/deny；完整 `moss serve` + PG 审计在没有 Docker/PG 的环境记为未执行。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 飞书审批卡、回调、审批 UI | 第一期不做任何人工审批；审批需要渠道和回调闭环 | 后续审批单元（C2b-2） |
| 跨 Principal、外部资源的 ASK 与审批人决策 | 本期只有平台 allow/deny；`ask` 一律按 deny，避免出现“等人审批”的半成品 | 有审批通道后 |
| 用户自定义 bypass / 自动批准规则 | 这是用户对自己权限范围内动作的取舍，DSH 已有 approval/presets；Moss 再实现会变成第二套策略引擎 | 不计划；渠道只透传 DSH 预设 |
| DSH 原生审批的桥接/展示 | 与本期平台授权是两条边界；本期不触发 DSH 审批 | 审批 UI 单元 |
| 管理面、远程入口、公网 HTTP | 本期配置仍走 PG；远程入口是 v7 之后的独立单元 | 管理面/远程入口单元 |
| 沙箱、rlimits、网络隔离 | Tool Guard 不是沙箱；文件边界由每 Principal UID/POSIX 负责 | 运行沙箱单元 |
| lease / fencing / 多实例 | 单机 `MossServer` 已足够；多实例是后续 K4 | 多实例需求出现时 |
| 通用事件账本 / `AuditPort` | 本期只需要工具授权与派发事实，已有三张表 | 审计查询/管理面需要时 |
| 工具执行、agent loop、Session 存储/压缩 | DSH 内核职责 | 永不重复实现 |
| 改 C2a 的授权/审批契约 | C2a 已合并，插件是薄适配器；发现缺口走技术设计，不静默改契约 | 契约确实不够时另开单元 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/adapters/dsh/`：执行前插件接入（`tools/execute`）、Principal 私有 patch 的插入行、Runtime 启动参数 | **是**（DSH 适配器） | `MossAssembly`、所有 Runtime |
| `core/harness/`：`MossAssembly`、`MossServer`、`StaticToolCatalog`、token/端点配置 | **是**（组合根与宿主） | `moss serve`、CLI、后续渠道 |
| 共享 `baseHome/plugins/` 与 Principal 私有 `DSH_HOME/plugins` 的安装路径 | 是（运行时文件） | 真实 DSH 进程 |
| `core/application/toolguard/ToolGuardService`：新增 `approvalsEnabled` 与 would-be ASK→DENY（共享面，已提前在技术设计说明） | **是**（application 端口） | 宿主、插件后端 |
| `core/adapters/postgres/`：预计不改 schema；只读现有角色/grant 表 | 否 | 生产装配 |
| `core/harness/src/test/`、脚本化 DSH 夹具 | 否 | 测试 |
| `docs/versions/v7-tool-guard-execution/`、`docs/decisions/0007-tool-guard-contract.md`（只改后果/状态）、`docs/architecture/` 指针 | 否 | 文档 |
| `docs/decisions/0005/0006` 的版本编号注、`docs/versions/c2-tool-guard` 与 `docs/versions/v6-runtime` 的远程入口编号指针 | 否 | 文档 |

插件代码落在本仓 `core/adapters/dsh/src/main/resources`，通过 patch 插入；不单独拆插件包。

## 多面对应

| 操作 | 界面 | 内部 API / 其他面 |
|---|---|---|
| 工具调用前授权 | 无（DSH 内部） | `POST /moss/tools/authorize` |
| allow 后标记派发 | 无（DSH 内部） | `POST /moss/tools/dispatched` |
| 平台配置角色/工具 grant | 无（本期 PG） | `principal_roles` / `principal_tool_grants` |
| 审计查询 | 无（本期直接查 PG） | `tool_authorizations` / `tool_dispatches` |
| 审批 | 本期不做 | `ask` 按 deny；不调用审批状态接口 |

## 验收与指标

| # | 验收标准 | 怎么判定（用例） |
|---|---|---|
| A1 | `--tool-guard=on` 时每次真正进入执行的 DSH 工具调用先经过 `authorize`；`off` 时无端点、无插件加载，原有行为不变 | 宿主生命周期测试 + 脚本化 DSH 契约测试；真实 DSH headless 手工一轮 |
| A2 | 有 active 角色、工具 grant 且风险不超上限的 `SELF` 工具 allow；无 grant、角色停用、风险超限、未知工具、disabled 工具 deny；deny 时工具不执行 | 服务端授权矩阵测试 + 插件端到端测试 |
| A3 | 对 `file_path`/`path`/Office `input`：workspace 内相对路径 allow，绝对路径、`..`、符号链接逃逸、其他 Principal 路径 deny；`bash` 命令/`present` 数组不做服务端预检，由 UID/POSIX 兜底；`SELF` 决策永远不是 ask | 路径策略测试 + 插件传递原始 path 的端到端测试 |
| A4 | 目录覆盖 DSH 当前实际注册的工具集合；每个工具都有 scope/risk/enabled；实际模型可见集合是目录 enabled `SELF` 工具的子集；未知/disabled deny | `ToolCatalogBaselineTest`（目录内部一致性）+ 手工 DSH 快照；未知/disabled 由 `ToolGuardServiceTest` |
| A5 | 服务端返回 `ask`（跨 Principal/外部工具）时，插件不等待、不创建 pending 审批，立即 deny；审计写明原因 | 假服务端返回 ask 的插件测试 + `approvalsDisabledTurnsAskIntoDeny` 审计行断言 |
| A6 | 没有在途 turn、session 不匹配、turn 已结束都 deny；同一 `(turnId, toolCallId)` 重试幂等（服务端）、插件不缓存；allow 只能派发一次 | `TurnLedger`/`ToolGuardService`、`ToolGuardHttpServerTest` token 绑定测试；turn 生命周期由 `SessionKernelRegistryTest` 覆盖 |
| A7 | token 缺失/错误、端点不可达、超时、非 2xx、非法 JSON、审计写入失败都 deny；工具不执行；插件未激活时 Runtime 启动失败，不能裸跑 | 插件故障注入测试 + HTTP 端点测试 + `DshRuntimeFactory` 就绪标记测试 |
| A8 | 每次 allow/deny/ask-as-deny 与派发都有 actor、tool、scope、risk、path、args digest、decision、reason、turn 审计；不含完整参数/密钥/文件内容 | PG 审计查询 + 契约测试；本机无 Docker 的 PG 用例记为未执行 |
| A9 | 端点随宿主启停；token 签发/撤销；guard off 无监听；v1–v6 与 C2a 全量测试保持全绿；真实 DSH 至少证明一次 allow 和一次 deny（插件契约 + headless 手工） | `MossServerTest`、`DshRuntimeFactoryTest`、`DshToolGuardContractTest`、全量 `mvn verify`、真实 DSH 证据 |

## 依赖与前置

- C2a 已合并（`f7279ec`）：`ToolGuardService`、回环端点、`TurnLedger`、PG V3 角色/grant/审计表可直接复用。
- ADR 0007 是插件与服务端的权威契约；本单元不改请求体、turn 解析和审计字段。
- v6 的 `MossAssembly` / `MossServer` / `DshRuntimeFactory` 是接线点；`--tool-guard` 默认仍为 off。
- DSH `0.2.3-alpha.2`、`moss-poc` profile；工具基线按当前实际注册集合（38 个）固化，模型可见集合（29–30 个）作为测试快照，不再沿用 v2 的 27 个旧口径。
- 生产启用需要 PG；内存模式只用于开发和测试，重启丢审计。
- 真实 DSH 端到端需要 `DSH_HOME`（含 `profiles/moss-poc`）与模型 key；本机已用真实 DSH headless + 假 guard 验证插件加载与 allow/deny，完整的 `moss serve` + PG 审计仍作为有 PG 环境的手工验证。
- 技术设计已确认 DSH 0.2.3-alpha.2 的 `tools/execute` around wrapper 能覆盖实际工具调用；如果上游未来移除该 seam，本单元范围要重新评估，不能假装已拦截。
