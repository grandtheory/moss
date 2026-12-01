# C2a 工具治理内核 · 需求

- 状态：需求已确认（所有者，2026-12-02）
- 上级：[架构总览](../../architecture/overview.md)、[代码地图](../../architecture/code-map.md)
- 安全边界：[ADR 0001](../../decisions/0001-security-boundary.md)
- 契约决策：[ADR 0007](../../decisions/0007-tool-guard-contract.md)
- 前置单元：[v6 运行入口与生命周期](../v6-runtime/prd.md)

## 用户与场景

Moss 运行多个 Principal 的 Agent。今天 DSH 的审批只能回答“当前会话/当前用户自己的操作要不要继续”；当一个 Principal 的 Agent 需要读另一个 Principal 的 Session、使用另一个 Principal 的 Workspace/Agent，或者调用租户级外部能力时，DSH 既没有资源所有权模型，也无法替资源所有者做决定。

本单元给平台补一层**工具执行前的平台授权与跨 Principal 审批**：

- **平台/租户管理员**配置 Principal 的角色、可用工具和工具目录；这是能力上限，不随单次请求变化。
- **DSH 插件**在每次模型发起的工具调用前调用 Moss；Moss 返回 allow/deny/ask。
- **资源所有者**（另一个 Principal）对跨 Principal 访问做单次批准/拒绝；C2a 只交付端口与状态机，飞书卡在 C2b。
- **审计/运维**能查到每次授权、审批与派发，且不记录完整敏感参数。

现在没有这层能力：DSH 的 permission presets 只覆盖自己的会话；跨 Principal 访问只能整体拒绝。

## 范围

### 做

1. **工具目录（服务端）**：每个工具带 `scope`（`SELF` / `CROSS_PRINCIPAL` / `EXTERNAL`）、风险级别、是否启用。C2a 是最小只读目录；未知工具、未启用工具一律 deny。C2b 再让 DSH profile 实际暴露的工具与目录对齐。
2. **Principal 角色与工具授权（PG）**：平台配置“哪个 Principal 可以用哪些工具、风险上限是什么”。没有授权、角色停用或超出上限 → deny；授权不能由请求方在运行时绕过。
3. **平台授权决策**：`ToolAuthorizer` 返回 `ALLOW` / `DENY` / `ASK`：
   - 归属一致：tenant/principal/workspace/agent/session 必须是同一条归属链；
   - 路径：`SELF` 工具的参数路径必须 `normalize` + `toRealPath` 后落在该 Principal 的 workspace 内；绝对路径、`..`、符号链接逃逸、其他 Principal 路径 → deny；
   - 风险：超过平台配置上限 → deny；`SELF` 工具**不由 Moss 返回 ask**，自己范围内的同意交给 DSH；
   - 未知工具、目录中未启用、请求不完整 → deny。
4. **跨 Principal 审批**：显式资源引用（owner、kind、id）且 owner != actor 时返回 `ASK`；创建单次审批（pending/approved/denied/expired；cancelled 为 C2b 预留），C2a 只允许资源所有者决策；调用方不能批准自己；批准只对当前这一次动作有效，过期或已用即失效。C2a 不提供人类 UI；测试直接调用 `ToolGuardService.decideApproval`，`ApprovalPort` 只负责通知。
5. **外部/租户级资源审批**：`EXTERNAL` 工具按租户策略返回 `ASK`，审批人是配置的单个租户审批人 Principal；规则与跨 Principal 审批共用状态机，但审批人不取调用方。
6. **turn 身份绑定**：插件只上报 `sessionId` 与 `toolCallId`；Moss 从 turn 账本解析当前在途 turn。没有在途 turn、session 不匹配或 turn 已结束时 deny；授权请求不能拿旧 turn 复用。
7. **审计**：每次 allow/deny/ask、审批结论、派发都落审计；记录 actor、资源 owner、工具、风险、路径、args digest、决策、原因、审批人、时间；不记录完整参数、密钥或文件内容。生产启用时写 PG；内存模式只用于开发/测试，重启即丢。
8. **内部传输**：仅回环（`127.0.0.1:0`），每 DSH Runtime 一个随机 token；只接受带 token 的 `authorize` / `dispatched` / 审批状态请求；与 `MossServer` 生命周期一起启停；未启用时不监听。
9. **fail-closed**：token 缺失/错误、请求格式错误、turn 不匹配、授权存储或审计写入失败、审批通知不可达（到期仍无结论）/超时 → deny；不允许“先执行再补审计”。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 用户自定义 Bypass Permission / 自动批准规则 | 这是用户对自己权限范围内动作的取舍，DSH 已有 approval/presets；Moss 再实现会变成第二套策略引擎 | 不计划；渠道只透传 DSH 的预设 |
| Moss 对自己范围内（`SELF`）工具发 ask | 与 DSH 审批重叠，容易出现一次操作两张卡 | 不计划；self-consent 归 DSH |
| DSH 插件 `moss-tool-guard` | 本单元先把服务端契约、策略与审计做稳；插件是薄适配器 | C2b |
| 飞书审批卡、回调与渠道 | 需要界面与回调闭环，和 C2b 一起做 | C2b |
| 预授权 ACL / 长期共享 / 审批人委托 | 先做单次审批闭环，避免过早引入共享模型 | 有跨 Principal 共享需求时 |
| 工具面启用/禁用与 DSH profile 对齐（v2.1） | 目录先服务授权；实际暴露由 C2b 插件/profile 对齐 | C2b |
| 工具执行、agent loop、Session 存储/压缩 | DSH 内核职责 | 永不重复实现 |
| 沙箱、rlimits、网络隔离 | Tool Guard 不是沙箱；`bash` 的文件边界由 UID/POSIX 负责 | 运行沙箱单元 |
| 公网 HTTP / 管理面 / 远程入口 | 这是内部端点，不是对外 API | v7 |
| 异步 turn / 事件流 / lease / 多实例 | 属于 v7 与 K4 | v7 / K4 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/application/**/toolguard/`：`ToolAuthorizer`、`ApprovalPort`、`ToolGuardStore`（审计/审批/派发）、`TurnLedger`、请求/决策类型 | **是**（application 端口） | 宿主、未来渠道、C2b 插件后端 |
| `core/application/**/toolguard/`：`ToolGuardService`、路径策略、工具 scope/risk、资源引用、审批状态 | **是**（共享用例） | `MossServer`、测试 |
| `core/adapters/postgres/`：`V3__tool_guard.sql`、角色/授权、审批、审计 store | **是**（PG 迁移与适配器） | 生产装配、PG 契约测试 |
| `core/harness/`：内部回环端点、token 生命周期、`MossConfig`/`MossAssembly`/`MossServer` 接线 | **是**（组合根与宿主） | `moss serve`、CLI、渠道 |
| `core/harness/src/test/`：授权/HTTP/路径/审批/审计用例 | 否 | 测试 |
| `docs/versions/c2-tool-guard/`、ADR 0007、`docs/architecture/` 指针 | 否 | 文档 |

共享面只有以上几处；当前没有其他分支同时改动 application ports、harness 组合根或 PG 迁移。

## 多面对应

| 操作 | 界面 | 内部 API / 其他面 |
|---|---|---|
| 每次工具调用前授权 | 无（C2b 插件调用） | `POST /moss/tools/authorize` |
| allow 后、执行前标记派发 | 无（C2b 插件调用） | `POST /moss/tools/dispatched` |
| 跨 Principal / 外部审批 | 无（C2b 飞书卡） | `ToolGuardService.decideApproval`（决策）/ `ApprovalPort.notifyPending`（通知） |
| 查询审批状态 | 无（C2b 插件轮询） | `GET /moss/tools/approvals/{approvalId}` |
| 审计查询 | 无（后续管理面） | `ToolGuardStore` 的 PG 审计表（`AuditPort` 规划中） |
| 工具目录与角色配置 | 无（后续管理面） | PG / 构建期只读目录 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | 有角色与工具授权的 Principal，在自己 workspace 内调用 `SELF` 工具得到 allow；无授权、角色停用、工具未启用或未知工具得到 deny，且不会产生审批 | 契约测试构造不同授权组合，断言决策与是否创建审批 | T1 |
| A2 | `SELF` 路径逃逸被拒绝：绝对路径、`..`、符号链接、其他 Principal 路径都 deny；`SELF` 决策永远不会是 ask | 构造路径矩阵，断言 deny 且无 pending 审批 | T2 |
| A3 | 跨 Principal 资源请求返回 ask；调用方不能自批；资源所有者批准后 allow-once，拒绝/过期/重复使用则 deny；批准不扩大长期权限 | 假审批人驱动 pending→approved/denied/expired，断言每次请求都要新审批 | T3 |
| A4 | `EXTERNAL` 工具按租户策略 ask，审批人不是调用方；无审批人/超时 deny | 假审批人 + 超时，断言审批人与结果 | T4 |
| A5 | 授权请求必须绑定当前在途 turn：无在途 turn、session 不匹配、turn 已结束都 deny；只有 allow，或 approved 且未消费的 ask，才能记录 dispatched | 构造 turn 生命周期，断言各阶段结果与审计 | T5 |
| A6 | fail-closed：token 缺失/错误、请求格式错误、存储/审计故障、审批不可达都 deny；内部端点只绑回环，未启用不监听 | 进程级/适配器测试检查绑定地址、401 与 deny | T6 |
| A7 | 审计字段完整且不含完整参数：授权行带 actor/owner/scope/risk/path/digest/decision/time，审批与派发通过 `authorization_id` 关联并带 approver/dispatched 时间；PG 迁移重复执行不丢数据，内存模式可跑 | PG 迁移测试 + 审计契约测试 | T7 |
| A8 | 不与 DSH 审批重叠：`SELF` 工具不会由 Moss 发起审批；跨 Principal/外部工具不依赖 DSH 的 `approval/request`；两类工具的决策词汇可区分 | 契约测试断言 `SELF` 无 pending、跨 Principal 有 pending，且 fake DSH 不收到审批请求 | T8 |
| A9 | 内部端点与宿主生命周期一致：启用时随 `MossServer.start` 启动、`close` 停止；禁用时无监听；v1–v6 现有测试与 CLI 行为不变 | 宿主测试 + 全量 `mvn verify` | T9 |

## 依赖与前置

- [ADR 0001](../../decisions/0001-security-boundary.md) 的 UID 文件边界；Tool Guard 现行契约见 ADR 0007（ADR 0001 §2 的早期草案已被取代）。
- ADR 0007 定稿：工具 scope/risk、两类审批边界、turn 身份、内部传输、审计 schema、fail-closed。
- DSH `0.2.3-alpha.2` 的审批语义：`ApprovalOutcome` 只有 `allowed-once` 放行，`ask/never` 是会话策略；`ApprovalRequest` 不携带工具参数。C2a 不依赖 DSH 审批，C2b 再决定是否桥接。
- v6 已合并：`MossServer`、`TurnGateway`、`TurnService`、`MossAssembly`、PG 与内存 stores 可用。
- `principal_roles`/`principal_tool_grants` 由本单元 V3 新增；此前不存在。
- 生产启用要求 PG；内存模式只用于开发/测试，审计重启即丢。
