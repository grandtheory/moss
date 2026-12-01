# C2a 工具治理内核 · 技术设计

- 状态：设计已确认（C3 检查点，2026-12-02）
- 需求：[prd.md](prd.md)
- 契约：[ADR 0007](../../decisions/0007-tool-guard-contract.md)
- 安全边界：[ADR 0001](../../decisions/0001-security-boundary.md)
- 前置单元：[v6 运行入口与生命周期](../v6-runtime/technical-design.md)

## 架构

```text
DSH 进程（uid_A）                         Moss JVM（MossServer）
┌─────────────────────────┐               ┌──────────────────────────────┐
│ moss-tool-guard（C2b）   │  loopback     │ ToolGuardHttpServer          │
│  authorize / dispatched │ ────────────▶ │  → TokenRegistry（绑定身份） │
└─────────────────────────┘  + token      │  → ToolGuardService          │
                                          │      ├─ ToolCatalog          │
DSH 自己的工具（read/write/…）             │      ├─ ToolPermissionStore  │
  → DSH approval/presets（self-consent）   │      ├─ TurnLedger           │
  → 不经过 Moss Tool Guard 的 ask          │      ├─ ToolGuardStore       │
                                          │      └─ ApprovalPort（C2b）  │
                                          └──────────────────────────────┘
```

边界：

- `SELF` 工具的“要不要做”由 DSH approval/presets 处理；Moss 只做 allow/deny。
- `CROSS_PRINCIPAL` / `EXTERNAL` 工具由 Moss 返回 ask，审批人是资源所有者或租户审批人，不是调用方。
- 同一动作只有一个 gate 返回 ask，避免 DSH 与 Moss 双审批。
- 文件硬边界仍是 v4 的 UID/POSIX；Tool Guard 不替代它，也不检查 `bash` 内部的每条命令。

### 组件

| 组件 | 层 | 职责 |
|---|---|---|
| `ToolGuardService`（新增） | application | 授权、审批编排、派发校验；实现 `ToolAuthorizer` |
| `ToolCatalog`（新增） | application port | 工具 scope/risk/requiresPath/enabled；C2a 由 harness 提供静态目录 |
| `ToolPermissionStore`（新增） | application port | Principal 角色状态与工具授权上限 |
| `TurnLedger`（新增） | application port | 进程内的 `sessionId → 当前在途 turnId` 登记（不是 PG 事件账本）；由 `SessionKernelRegistry` 在 `begin` 成功后登记、终态/结束时清除 |
| `ToolGuardStore`（新增） | application port | 授权/审批/派发的持久化与幂等查询；PG 与内存两个实现 |
| `ApprovalPort`（新增） | application port | 审批通知（C2a no-op，C2b 飞书） |
| `ToolGuardHttpServer`（新增） | harness | 回环 HTTP、token 校验、JSON 编解码、生命周期 |
| `ToolGuardTokenRegistry`（新增） | harness | 每 DSH Runtime 签发/撤销 token，保存 token → 身份绑定 |
| `ToolGuardSettings`（新增） | harness | `MossConfig` 的工具治理配置 |

`ToolGuardHttpServer` 放在 harness 而不是新 adapter 模块：它是宿主内部的传输外壳，和 `MossServer` 生命周期绑定；application 只看到端口，不依赖 HTTP。若以后需要 UDS 或独立进程，再抽 adapter。

## 数据模型

### PG（Flyway `V3__tool_guard.sql`）

```text
principal_roles
  tenant_id, principal_id, role, status(ACTIVE|DISABLED), created_at, updated_at
  PK (tenant_id, principal_id, role)
  FK (tenant_id, principal_id) → principals

principal_tool_grants
  tenant_id, principal_id, tool, max_risk(READ|INTERNAL|WRITE|EXTERNAL|IRREVERSIBLE),
  created_at, updated_at
  PK (tenant_id, principal_id, tool)
  FK (tenant_id, principal_id) → principals

tool_authorizations           -- 只追加；一次 (turn_id, tool_call_id) 一行
  id, tenant_id, principal_id, workspace_id, agent_id, session_id,
  turn_id, tool_call_id, tool, scope, risk, path, args_digest,
  resource_owner_principal_id, resource_kind, resource_id,
  decision(ALLOW|DENY|ASK), reason, approval_id, created_at
  UNIQUE (turn_id, tool_call_id)

tool_approvals
  id, authorization_id, state(PENDING|APPROVED|DENIED|EXPIRED|CANCELLED),
  requester_principal_id, resource_owner_principal_id, approver_principal_id,
  expires_at, decided_by, decided_at, consumed_at, created_at
  FK authorization_id → tool_authorizations(id)

tool_dispatches
  id, authorization_id, tool_call_id, dispatched_at
  UNIQUE (authorization_id)
  FK authorization_id → tool_authorizations(id)
```

索引：`tool_authorizations (tenant_id, principal_id, created_at)`、`(session_id, turn_id)`、`(approval_id)`；`tool_approvals (state, expires_at)`、`(authorization_id)`。

意图：

- `tool_authorizations` 是审计事实，不更新、不删除；deny/allow/ask 都有一行。
- `tool_approvals` 是可变状态；只有 `ask` 才建行。
- `tool_dispatches` 单独追加，用来区分“批准了但没执行”和“真的执行了”。
- 不存完整参数、密钥、文件内容；只存 `args_digest` 和相对 path。
- 唯一键 `(turn_id, tool_call_id)` 保证插件重试幂等。

### 角色与授权

C2a 用**直接 Principal 授权**，不做角色继承：

- `principal_roles` 只判断角色是否 `ACTIVE`；一个 Principal 至少要有一个 active 角色。
- `principal_tool_grants` 按 tool 精确匹配，`max_risk` 是允许的最高风险。
- 没有 grant、工具未启用、风险超过 `max_risk` → deny。
- 新 Principal 默认没有 grant；guard 开启前必须由平台配置，否则全部 deny。C2a 不提供管理 UI/CLI，测试和运维直接写表；C2b/管理面再补配置入口。

### 内存模式

`InMemoryToolPermissionStore`、`InMemoryToolGuardStore` 实现同一端口，放在 `core/harness/.../memory`，只用于开发/测试；进程退出丢审计。`--tool-guard=on` 且没有 DB 时允许内存模式但打 WARN；生产配置要求 PG。

## 接口

### application ports

```java
public interface ToolAuthorizer {
    ToolDecision authorize(ToolRequest request);
}

public record ToolRequest(
        ToolActor actor,          // 来自 token 绑定，不信任请求 body
        Path workspaceRoot,       // 来自 token 绑定的 RuntimeLocation，必须是绝对路径
        String sessionId,
        String toolCallId,
        String tool,
        String path,              // nullable
        String argsDigest,        // nullable
        ResourceRef resource) {}  // nullable; 仅 CROSS_PRINCIPAL/EXTERNAL

public record ToolActor(
        String tenantId,
        String principalId,
        String workspaceId,
        String agentId) {}

public record ResourceRef(
        String ownerPrincipalId,  // 仅 TENANT 可为 null；其余 kind 必填
        ResourceKind kind,        // SESSION | WORKSPACE | AGENT | TENANT
        String resourceId) {}

public record ToolDecision(Outcome outcome, String reason, String authorizationId,
                           String approvalId) {
    public enum Outcome { ALLOW, DENY, ASK }
}
```

`ToolCatalog`：

```java
public interface ToolCatalog {
    Optional<ToolDefinition> find(String tool);
}

public record ToolDefinition(
        String tool,
        ToolScope scope,          // SELF | CROSS_PRINCIPAL | EXTERNAL
        ToolRisk risk,            // READ | INTERNAL | WRITE | EXTERNAL | IRREVERSIBLE
        boolean requiresPath,
        boolean enabled) {}
```

`ToolPermissionStore`：

```java
public interface ToolPermissionStore {
    boolean hasActiveRole(String tenantId, String principalId);
    Optional<ToolGrant> findGrant(String tenantId, String principalId, String tool);
}

public record ToolGrant(ToolRisk maxRisk) {}
```

`TurnLedger`：

```java
public interface TurnLedger {
    ActiveTurn begin(String sessionId, String turnId); // 已有在途 turn 时抛 IllegalStateException
    void end(String sessionId, String turnId);         // 只结束匹配的 turn
    Optional<ActiveTurn> current(String sessionId);
}

public record ActiveTurn(String turnId, Instant startedAt) {}
```

`ToolGuardStore`：

```java
public interface ToolGuardStore {
    ToolAuthorization record(ToolAuthorizationDraft draft,
                             ToolApprovalDraft approvalOrNull); // 同一事务
    Optional<ToolAuthorization> find(String authorizationId);
    Optional<ToolAuthorization> findByToolCall(String turnId, String toolCallId);
    Optional<ToolApproval> findApproval(String approvalId);
    ToolApproval decideApproval(String approvalId, String approverPrincipalId,
                                boolean approved, Instant at);
    ToolApproval expireApproval(String approvalId, Instant at);
    boolean isDispatched(String authorizationId);
    void markDispatched(String authorizationId, Instant at);
}
```

`ApprovalPort`：

```java
public interface ApprovalPort {
    void notifyPending(ToolApproval approval); // C2a no-op；C2b 飞书
}
```

`ToolGuardService`（实现 `ToolAuthorizer`，并暴露 HTTP 层/审批适配器需要的用例方法）：

```java
public final class ToolGuardService implements ToolAuthorizer {
    public ToolDecision authorize(ToolRequest request);
    public ApprovalView approvalStatus(String approvalId, ToolActor caller, String sessionId);
    public DispatchResult dispatched(ToolActor caller, String sessionId,
                                     String authorizationId, String toolCallId);
    public ToolApproval decideApproval(String approvalId, String approverPrincipalId,
                                       boolean approved); // C2b 飞书回调/C2a 测试
}
```

### turn 接线

`SessionKernelRegistry` 新增可选 `TurnLedger`（`SessionKernelRegistry(KernelRuntimeFactory, Clock, TurnLedger)`；旧构造器传 `TurnLedger.NOOP`）：

- 在 `runtime.begin(...)` 成功、`turn submitted` 日志前后调用 `ledger.begin(sessionId, prompt.runId())`；
- 终态 observer 先 `ledger.end(sessionId, prompt.runId())`，`runtime.prompt(...)` 的 `finally` 再调一次（幂等），覆盖正常完成、失败、超时、stop；
- `begin` 因已有在途 turn 抛 `IllegalStateException`；终态 observer 与 `runtime.prompt` 返回之间仍有一个窗口，因此 ledger 冲突按 busy 处理：`runtime.reset()` 撤销本次 begin、不关闭共享 Runtime、原样抛 `IllegalStateException`；
- `TurnService`/`TurnGateway` 不改构造器；`MossAssembly` 把同一个 `TurnLedger` 传给 registry。

这样插件请求到达时，只有 `runtime.begin` 成功且 `prompt` 尚未结束的 turn 才会被解析为 active。

归属链一致性（tenant/principal/workspace/agent/session）由 `SessionRuntimeLocator` 解析出的 `RuntimeLocation` 与 token 签发保证；`authorize` 信任 token 绑定，不在每次工具调用时重新查 PG 归属链。

### 决策顺序（`ToolGuardService.authorize`）

1. **token 绑定**由 HTTP 层完成，不在 application 内：请求身份来自 token，不信任 body。
2. 从 `TurnLedger.current(sessionId)` 取 turn；空 → `DENY E_NO_ACTIVE_TURN`（审计占位 `turnId = "none:<sessionId>"`，避免跨会话的同一 `toolCallId` 撞唯一键）。
3. `ToolCatalog.find(tool)`；空或 `!enabled` → `DENY E_TOOL_UNKNOWN / E_TOOL_DISABLED`。
4. `ToolPermissionStore.hasActiveRole`；false → `DENY E_ROLE_INACTIVE`。
5. `findGrant`；空 → `DENY E_TOOL_NOT_GRANTED`；`tool.risk > grant.maxRisk` → `DENY E_RISK_EXCEEDED`。
6. 按 `scope`：
   - `SELF`：
     - `resource != null` → `DENY E_SELF_WITH_RESOURCE`；
     - `requiresPath` 且 path 为空 → `DENY E_PATH_REQUIRED`；
     - path 非空 → `WorkspacePathPolicy.resolveWithin(actorWorkspace, path)`，逃逸 → `DENY E_PATH_ESCAPE`；
     - 通过 → `ALLOW`，**不创建审批**。
   - `CROSS_PRINCIPAL`：
     - `resource == null` 或 `owner == null` 或 `owner == actor` 或 `kind == TENANT` → `DENY E_RESOURCE_INVALID`；
     - 校验资源存在且 owner 匹配（`SessionStore` / `WorkspaceStore` / `AgentCatalog`）；失败 → `DENY E_RESOURCE_INVALID`；
     - 携带非空 `path` → `DENY E_UNEXPECTED_PATH`（跨 Principal 只能走显式 `ResourceRef`，不解析任意路径）；
     - `ResourceRef` 构造器对非 `TENANT` 的 null owner 直接拒绝，HTTP 侧表现为 `400 E_BAD_REQUEST`；服务内的 `E_RESOURCE_INVALID` 是绕过构造器时的兜底；
     - 通过 → `ASK`，创建 `PENDING` 审批，C2a 的 approver 固定为 `resource.ownerPrincipalId`（不提供预配置替代审批人）。
   - `EXTERNAL`：
     - `ToolGuardSettings.tenantApproverPrincipalId` 为空或等于 actor → `DENY E_NO_APPROVER`；
     - 通过 → `ASK`，approver = 配置的租户审批人。
7. `ToolGuardStore.record(...)` 写授权行（ask 时同事务写审批行）；写失败 → `DENY E_AUDIT_UNAVAILABLE`。
8. `ASK` 时调用 `ApprovalPort.notifyPending`；通知失败不回滚授权（审批仍可在 C2b 重试通知/查询），但插件最终会因 pending 未决而超时 deny。

`SELF` 分支永远不返回 `ASK`，这是与 DSH 审批不重叠的硬约束。

### 路径策略

`WorkspacePathPolicy`（application 内新增）：

- `path` 是**相对 workspace root** 的路径，不带 `workspace/` 前缀；
- 拒绝绝对路径、空路径、`..` 规范化后越界；
- 相对路径 resolve 到 actor workspace；
- 对存在的路径用 `toRealPath()`，对不存在的写目标用最近存在祖先的 `toRealPath()`，再拼回剩余段，断言最终路径 `startsWith` workspace real path；
- 符号链接逃逸、其他 Principal 路径 → `E_PATH_ESCAPE`；
- 不做跨 Principal 路径的“申请审批”：跨 Principal 必须走显式 `ResourceRef`。
- 检查发生在授权时点；执行前若符号链接被替换，真实边界仍由 Principal UID/POSIX 负责，本层不做二次校验。

### 内部 HTTP 契约

服务只在 `--tool-guard=on` 时启动，绑 `127.0.0.1:0`（显式 IPv4 回环，与下发的 baseUrl 一致）；token 为 32 字节 `SecureRandom`，Base64URL。

```http
POST /moss/tools/authorize
Authorization: Bearer <token>
Content-Type: application/json

{
  "sessionId": "s_...",
  "toolCallId": "call_...",
  "tool": "read",
  "path": "a.txt",
  "argsDigest": "sha256:...",
  "resource": null
}
```

响应：

```json
{"decision":"allow","authorizationId":"ta_..."}
{"decision":"deny","reason":"E_PATH_ESCAPE"}
{"decision":"ask","authorizationId":"ta_...","approvalId":"ap_..."}
```

```http
GET /moss/tools/approvals/{approvalId}
Authorization: Bearer <token>

{"state":"pending|approved|denied|expired|cancelled","authorizationId":"ta_..."}
```

```http
POST /moss/tools/dispatched
Authorization: Bearer <token>

{"authorizationId":"ta_...","toolCallId":"call_..."}
→ 200 {"dispatched":true}
```

规则：

- 请求身份（tenant/principal/workspace/agent/session）由 token 绑定提供；body 与绑定不一致 → 403。审批状态查询也要求授权行的 actor/session 与 token 绑定一致。
- `authorize` 对同一 `(turnId, toolCallId)` 幂等：已存在授权行直接返回同一 decision/approval；参数不同 → 409。
- `dispatched` 的调用方身份与 session 来自 token 绑定；与授权行不一致 → 404，不能只凭猜到的 `authorizationId` 派发。
- `dispatched` 先要求授权行的 turn 仍是当前在途 turn（否则 `E_NO_ACTIVE_TURN`，400），只接受 `ALLOW` 的授权，或 `APPROVED` 且未消费的 ask；其他 → 409。成功后写 `tool_dispatches` 并把审批标记 `consumed_at`。
- `authorize` 的审计写入失败不会变成 503：服务返回 `{"decision":"deny","reason":"E_AUDIT_UNAVAILABLE"}`（HTTP 200），插件按 deny 处理；`dispatched`/状态查询的存储故障才走 503 `E_INTERNAL`。
- 任何非 2xx、超时、JSON 不合法，插件一律视为 deny。
- 错误码：`400 E_BAD_REQUEST`/`E_NO_ACTIVE_TURN`/其余 `E_*`、`401 E_UNAUTHORIZED`、`403 E_TOKEN_MISMATCH`、`404 E_NOT_FOUND`、`405 E_METHOD`、`409 E_CONFLICT`/`E_ALREADY_DISPATCHED`/`E_NOT_APPROVED`/`E_DENIED`、`503 E_INTERNAL`。
- 请求体上限 64 KiB；不记录 body 到日志。C2a 未设置 socket 读超时（只在回环 + token 后使用）；需要慢客户端防护时在 C2b 加。

### 审批状态机

```text
PENDING --approve--> APPROVED --dispatch--> consumed_at 非空（仍是 APPROVED，不新增状态）
PENDING --deny-----> DENIED
PENDING --timeout--> EXPIRED
PENDING --cancel---> CANCELLED（C2b 预留；C2a 没有 cancel 路径）
```

- 只有 `resource.ownerPrincipalId`（跨 Principal）或 `tenantApproverPrincipalId`（外部）能调用 `decideApproval`；调用方自批 → `E_SELF_APPROVAL`。
- `decideApproval` 先做 lazy expiry：`now >= expires_at` → `EXPIRED`，拒绝迟到的批准。
- `ToolGuardService.decideApproval` 供 C2b 飞书回调/测试直接调用；C2a 不暴露 HTTP 决策端点。
- 批准只对 `(authorizationId, toolCallId)` 有效；再次调用 `authorize` 产生新授权/新审批。

### 宿主接线

- `MossConfig` 新增 `ToolGuardSettings(boolean enabled, Duration approvalTimeout, String tenantApproverPrincipalId)`：
  - `--tool-guard=off|on`（默认 `off`）；
  - `--tool-guard-approval-timeout=5m`（正时长，复用现有 duration 解析）；
  - `--tool-guard-tenant-approver=p_...`（外部审批人；未配置时 EXTERNAL 一律 deny）。
- `MossAssembly.open` 顺序：
  1. 身份/归属 stores 与权限/审计 store（PG 或内存，同一分支选择）；
  2. 业务服务（tenancy / definitions / runtime lookup 等）；
  3. `TurnLedger`；
  4. `ToolGuardService` + 静态 `ToolCatalog`；
  5. 若启用：`ToolGuardTokenRegistry` + `ToolGuardHttpServer`；
  6. `DshRuntimeFactory` 注入 `ToolGuardCredentials`（禁用时为 `NOOP`）；
  7. `SessionKernelRegistry` 注入 `TurnLedger`；
  8. `MossServer` 注入 `ToolGuardHttpServer`（可空）。
- `MossServer.start()`：先 `toolGuard.start()`，再 `reaper.start()`；启动失败回滚。
- `MossServer.close(grace)`：`closing=true` 后先 `toolGuard.close()`（不再接受新请求），再关 reaper、等在途、关 registry。
- `MossHarness`：一次性 CLI 不支持 `--tool-guard=on`，启动前报错；避免没有常驻端点却让 DSH 等 token。
- `DshRuntimeFactory.start(sessionId)`：有 credentials 时 `issue(sessionId, location, config)`，把 `MOSS_TOOL_GUARD_URL` / `MOSS_TOOL_GUARD_TOKEN` 通过 `DshRuntime.start(..., extraEnvironment)` 注入；`DshKernelRuntime` 在 `shutdown` / `stop` / `forceClose` 时 `revoke(token)`；启动失败也会撤销已签发的 token。
- token 绑定：`IssuedCredential` 只带 `token` + `baseUrl`；`ToolGuardTokenRegistry.Binding` 保存 `tenant/principal/workspace/agent/session/workspaceRoot`。HTTP 层用 `TokenRegistry.resolve` 得到绑定，拒绝 body 冒充。

### DSH 审批

- `DshRuntime.initialize` 保持 `approvalRequests=false`；C2a 不接 DSH approval。
- `SELF` 工具若在 DSH 内触发审批，是 DSH 自己的策略；Moss 不产生审批行，也不等待它。
- `CROSS_PRINCIPAL`/`EXTERNAL` 工具是 Moss 工具，不走 DSH `ctx.approval`；C2b 插件负责把 Moss 的 ask 状态映射给 DSH 工具调用（等待/失败），不触发 DSH 审批。
- C2b 若要展示 DSH 自己的 self-ask，另加 DSH approval 适配器，复用 `ApprovalPort` 的通知能力，但不改 Tool Guard 决策。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | `application/toolguard/` 类型与端口、`TurnLedger` + `SessionKernelRegistry` 接线、内存 store | A5 的 turn 部分、A8 的结构约束 |
| 2 | `ToolGuardService`：目录/角色/路径/风险/跨 Principal/外部审批状态机 | A1–A4 |
| 3 | harness：配置、token registry、回环 HTTP、`MossServer`/`MossAssembly` 生命周期、DSH env 注入 | A6、A9 |
| 4 | PG V3 迁移、JDBC store、审计/审批/派发事务、幂等 | A7 |
| 5 | 服务/HTTP 契约测试、文档回写、全量回归 | 全部 |

每期结束都能构建；guard 默认关闭，现有 v1–v6 行为不变。

## 已定

- 工具目录：C2a 用 harness 内的静态 `StaticToolCatalog`（构建期只读）；C2b 与 DSH profile 对齐时再评估 PG/配置。
- 审批超时：统一 `5m`，`--tool-guard-approval-timeout` 可改。
- 外部审批人：C2a 只支持单个 `--tool-guard-tenant-approver`；角色/多人留给管理面。

## 开放问题

1. **Q1 预授权 ACL**：跨 Principal 是否允许资源所有者预先授权某个 Principal 长期访问，从而跳过每次 ask？（当前倾向：C2a 不做；有明确共享需求时另开单元。）
2. **Q2 DSH 自审批统一审计**：是否把 DSH 的 `approval/asked/decided` 摄入 Moss 审计，形成统一视图？（当前倾向：C2b 可选，不阻塞 C2a。）
3. **Q3 UDS 替换**：多用户主机上回环 HTTP 是否足够，何时换 Unix domain socket？（当前倾向：C2a HTTP；有宿主多用户风险时换 UDS。）
