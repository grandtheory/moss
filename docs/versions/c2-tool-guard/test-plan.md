# C2a 工具治理内核 · 测试方案

- 状态：已执行（2026-12-02），结果见[结果](#结果)
- 需求：[prd.md](prd.md)
- 技术设计：[technical-design.md](technical-design.md)
- 契约：[ADR 0007](../../decisions/0007-tool-guard-contract.md)

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 平台授权 | T1 |
| A2 路径与 SELF 不 ask | T2 |
| A3 跨 Principal 审批 | T3 |
| A4 外部/租户审批 | T4 |
| A5 turn 绑定与 dispatched | T5 |
| A6 fail-closed 与传输 | T6 |
| A7 审计与 PG 迁移 | T7 |
| A8 不与 DSH 审批重叠 | T8 |
| A9 生命周期与回归 | T9 |

## 用例

### T1 · 平台授权矩阵

- 前置：内存 `ToolPermissionStore` + `ToolGuardStore`；静态目录含 `read`（SELF/READ/requiresPath）、`write`（SELF/WRITE）、`cross.session.read`（CROSS_PRINCIPAL/INTERNAL）、`external.mail`（EXTERNAL/EXTERNAL），另有一个 disabled 工具；`TurnLedger` 已为 `s_a` 开始 turn `t_a`；actor 为 `t_default/p_a/ws_a/main@p_a`。
- 步骤：
  1. 给 `p_a` active 角色 `member` 和 `read`/`write`/`cross.session.read`/`external.mail` 的 grant，逐工具 `authorize`；
  2. 移除 `read` 的 grant，再请求；
  3. 把 `p_a` 的角色设为 DISABLED，再请求；
  4. 请求目录中 disabled 的工具；
  5. 请求目录中不存在的工具；
  6. 把 `write` 的 `max_risk` 设为 READ，请求 `write`。
- 期望：1 中 `SELF` 工具返回 allow、跨 Principal/外部工具返回 ask；2/3/4/5/6 分别返回 deny，reason 为 `E_TOOL_NOT_GRANTED` / `E_ROLE_INACTIVE` / `E_TOOL_DISABLED` / `E_TOOL_UNKNOWN` / `E_RISK_EXCEEDED`；所有 deny 不创建审批行。
- 证据：`ToolGuardServiceTest.platformAuthorizationMatrix`、`disabledCatalogEntryDenies` 覆盖 SELF allow/deny 与 deny 不产生审批行；跨 Principal/外部 ask 由 `crossPrincipalApprovalLifecycle`、`externalApprovalRoutesAndRejectsMissingApprover` 覆盖。

### T2 · 路径策略与 SELF 永不 ask

- 前置：临时 workspace `.../principals/p_a/workspace`；另一个 Principal `p_b` 的 workspace；workspace 内 `a.txt`，workspace 外 `outside.txt`，一个指向 outside 的符号链接 `link`；actor 已授权 `read`/`write`。
- 步骤：
  1. 请求 `a.txt`、`sub/../a.txt`；
  2. 请求 `../outside.txt`、绝对路径、`link`、`p_b` workspace 下的路径；
  3. 检查每次决策与审批行数。
- 期望：1 为 allow；2 全部 deny `E_PATH_ESCAPE`；所有 `SELF` 请求都不会返回 ask，审批行数为 0。
- 证据：`WorkspacePathPolicyTest`（4 个方法）、`ToolGuardServiceTest.pathEscapeMatrixAndSelfNeverAsks`。

### T3 · 跨 Principal 审批生命周期

- 前置：actor `p_a` 授权 `cross.session.read`；资源 `ResourceRef(owner=p_b, kind=SESSION, id=s_b)`；`p_b` 是 owner；`p_a` 已有在途 turn。
- 步骤：
  1. `authorize`，得到 ask + approvalId；
  2. `p_a` 调 `decideApproval`；
  3. `p_b` 拒绝 → 再发起一次，`p_b` 批准；
  4. 批准后 `dispatched`，再次 `dispatched`；
  5. 另起一次 approval，让它过期后再批准/派发；
  6. 批准并消费后，用同一资源重新 `authorize`。
- 期望：1 为 ask，approver=`p_b`；2 返回 `E_SELF_APPROVAL`；3 拒绝后状态 DENIED，批准后 APPROVED；4 第一次 dispatched 成功并标记 consumed，第二次 409；5 过期后为 EXPIRED，批准和派发都被拒；6 产生新的 ask，不复用旧批准。
- 证据：`ToolGuardServiceTest.crossPrincipalApprovalLifecycle`、`denialAndIdentityChecksBlockDispatch`；PG 状态迁移由 `PostgresToolGuardStoreTest.decisionDispatchAndConsumptionAreSingleUse` 覆盖（本机无 Docker 时跳过）。

### T4 · 外部/租户审批

- 前置：actor `p_a` 授权 `external.mail`；`ToolGuardSettings.tenantApproverPrincipalId=p_admin`；另起一个未配置审批人的服务实例。
- 步骤：
  1. 有审批人时 `authorize`；
  2. `p_a` 尝试 `decideApproval`；
  3. `p_admin` 批准后 `dispatched`；
  4. 无审批人时 `authorize`；
  5. 有审批人但超时未决策。
- 期望：1 ask，approver=`p_admin`；2 `E_SELF_APPROVAL`；3 成功；4 deny `E_NO_APPROVER`；5 状态 EXPIRED，`dispatched` 被拒。
- 证据：`ToolGuardServiceTest.externalApprovalRoutesAndRejectsMissingApprover`、`approvalExpiresAndCannotBeReused`。

### T5 · turn 绑定、幂等与 dispatched

- 前置：`InMemoryTurnLedger`；actor 授权 `read`；两个 session `s_a`/`s_b`。
- 步骤：
  1. 没有在途 turn 时 `authorize`；
  2. `begin("s_a","t_a")` 后 `authorize`；
  3. 用同一 `(t_a, call_1)` 重试 `authorize`（参数相同/不同）；
  4. `end("s_a","t_a")` 后再 `authorize` / `dispatched`；
  5. `begin` 两次同 session；
  6. `dispatched` 用错误的 toolCallId。
- 期望：1 deny `E_NO_ACTIVE_TURN`；2 allow；3 相同参数返回同一 authorizationId，不同参数 409；4 authorize deny，dispatched 4xx（`E_NO_ACTIVE_TURN`）；5 第二次 `begin` 抛 `IllegalStateException`；6 409。
- 证据：`TurnLedgerTest.beginEndAndSingleActiveTurn`、`ToolGuardServiceTest.turnBindingAndIdempotency`、`noTurnDeniesDoNotCollideAcrossSessions`、`SessionKernelRegistryTest.turnLedgerBindsPromptAndClearsOnFinish`。

### T6 · fail-closed 与内部传输

- 前置：`ToolGuardHttpServer` 绑定回环；有效 token 绑定 `p_a/s_a/ws_a/main@p_a`；一个会抛异常的 `ToolGuardStore`；一个禁用 guard 的宿主。
- 步骤：
  1. 无 token、错误 token 调 authorize；
  2. 有效 token 但 body 的 `sessionId` 指向 `s_b`（token 绑 `s_a`）；
  3. 非法 JSON、超大 body；
  4. 存储/审计抛异常时 authorize；
  5. 检查监听地址与禁用时的端口；
  6. 关闭 server 后再请求。
- 期望：1 401；2 403 `E_TOKEN_MISMATCH`；3 400；4 deny `E_AUDIT_UNAVAILABLE`（HTTP 200，不执行）；5 只绑回环，禁用时无监听；6 连接失败，客户端按 deny 处理。
- 证据：`ToolGuardHttpServerTest.rejectsMissingOrUnknownToken`、`rejectsSessionOutsideTokenBinding`、`rejectsBadBodyAndWrongMethod`、`closedServerRejectsRequests`、`auditFailureReturnsDenyOverHttp`；`ToolGuardServiceTest.auditFailureDenies`、`approvalNotificationFailureDoesNotRollbackAsk`。禁用宿主不建监听由 `MossServerTest.toolGuardDisabledHasNoServer` 断言（结构性：无 `ToolGuardHttpServer` 实例）。

### T7 · 审计、幂等与 PG 迁移

- 前置：Testcontainers PostgreSQL（Docker 可用时）；内存 store 可跑同一组场景（无独立共享契约测试）；tenant/principal/session 基础行。
- 步骤：
  1. 跑 `V3__tool_guard.sql`，重复 `PostgresDatabase.open`；
  2. 插入角色/grant，执行 allow/deny/ask 各一次；
  3. 查询 `tool_authorizations`、`tool_approvals`、`tool_dispatches`；
  4. 用同一 `(turn_id, tool_call_id)` 重试；
  5. 检查字段中没有完整参数/密钥。
- 期望：迁移只应用一次且旧行仍在；三张表字段完整、决策与审批对应；重试不新增授权行；无敏感正文。内存与 PG 的字段形状保持一致，但 C2a 没有独立的共享 store 契约测试，两者一致性未逐字段验证。
- 证据：`PostgresToolGuardStoreTest`（5 个方法，Docker 不可用时记未执行）、`PostgresMigrationTest.migratesToolGuardTablesWithConstraints`、`migrationIsIdempotent`。

### T8 · 不与 DSH 审批重叠

- 前置：`ToolGuardService` + fake `ApprovalPort`（记录 notify 次数）；`SELF` 与 `CROSS_PRINCIPAL` 工具各一；fake DSH 不启用 approvalRequests。
- 步骤：
  1. `SELF` allow 请求；
  2. `CROSS_PRINCIPAL` ask 请求；
  3. 检查 `ApprovalPort.notifyPending` 调用次数与审批行；
  4. 检查 `DshRuntime.initialize` 仍发送 `approvalRequests=false`。
- 期望：1 不 notify、无审批行；2 notify 一次、有 pending；3 计数符合；4 代码/契约测试确认 C2a 不依赖 DSH approval。
- 证据：`ToolGuardServiceTest.selfDoesNotNotifyAndCrossNotifies`；`MossHarnessTest.cliProviderAndModelBecomeAgentDefaults` 断言 fake DSH 收到的 initialize 含 `approvalRequests=false`。

### T9 · 生命周期与全量回归

- 前置：`MossAssembly` + 内存 stores；guard on/off 两种配置；`mvn verify`。
- 步骤：
  1. `MossServer.start()` 后取 guard URL，向 authorize 发请求；`close()` 后再请求；
  2. 检查 DSH 子进程环境含 `MOSS_TOOL_GUARD_URL` / `MOSS_TOOL_GUARD_TOKEN`，关闭后 token 失效；
  3. `--tool-guard=on` 下跑 `MossHarness`；
  4. 跑全量 `mvn -B -ntp -f core/pom.xml verify`。
- 期望：1 启停一致，关闭后拒绝；2 环境注入且 token 撤销；3 `MossHarness` 启动前拒绝（一次性 CLI 不支持 guard）；4 全绿，v1–v6 现有测试不变。
- 证据：`MossServerTest.toolGuardStartsAndStopsWithServer`、`toolGuardDisabledHasNoServer`、`DshRuntimeFactoryTest.injectsToolGuardCredentialAndRevokesOnce`、`startFailureRevokesIssuedCredential`、`ToolGuardTokenRegistryTest`、`MossHarnessTest.toolGuardRequiresServe`、全量命令输出。

## 环境与数据

- **本机**：JDK 25 + Maven 3.9+；内存 stores 跑 T1–T6、T8、T9；无需真实 DSH。
- **PG**：Docker 29+ + Testcontainers PostgreSQL 16；T7 用 `PostgresTestSupport` 共享容器；本机 Docker 不可用时 T7 的 PG 部分记未执行，以 CI 为准。
- **数据**：租户 `t_default`；Principal `p_a`（actor）、`p_b`（资源 owner）、`p_admin`（租户审批人）；Session `s_a`/`s_b`；workspace 临时目录；工具目录按 T1 描述。
- **清理**：每个用例用 `@TempDir`；PG 容器由 Testcontainers 管理；内存 store 随测试实例丢弃。
- **依赖**：不引入 HTTP 客户端库，测试用 JDK `HttpClient`；不引入真实 DSH 插件。

## 结果

本机（macOS，JDK 25，Maven 3.9+，无 Docker）于 2026-12-02 执行：

- `mvn -B -ntp -f core/pom.xml verify` → 全部模块 BUILD SUCCESS；harness 汇总 211 run / 24 skipped / 0 failures（PG 用例因无 Docker 整类跳过）。
- 相关目标用例 85 个全部通过（ToolGuardService 14、ToolGuardHttpServer 7、ToolGuardTokenRegistry 2、WorkspacePathPolicy 4、TurnLedger 2、SessionKernelRegistry 14、MossConfig 8、MossHarness 10、MossServer 13、DshRuntimeFactory 11）；PG 5 个用例编译通过但本机跳过。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 平台授权 | 通过 | `ToolGuardServiceTest.platformAuthorizationMatrix`、`disabledCatalogEntryDenies`；deny 不产生审批 |
| T2 路径与 SELF 不 ask | 通过 | `WorkspacePathPolicyTest`（4 个）、`ToolGuardServiceTest.pathEscapeMatrixAndSelfNeverAsks` |
| T3 跨 Principal 审批 | 通过（内存） | `ToolGuardServiceTest.crossPrincipalApprovalLifecycle`、`denialAndIdentityChecksBlockDispatch`；PG 部分未执行 |
| T4 外部/租户审批 | 通过 | `ToolGuardServiceTest.externalApprovalRoutesAndRejectsMissingApprover`、`approvalExpiresAndCannotBeReused` |
| T5 turn 绑定与派发 | 通过 | `TurnLedgerTest`、`ToolGuardServiceTest.turnBindingAndIdempotency`（含 turn 结束后 dispatched 拒绝）、`noTurnDeniesDoNotCollideAcrossSessions`、`SessionKernelRegistryTest.turnLedgerBindsPromptAndClearsOnFinish`、`turnLedgerStaysEmptyWhenBeginFails`、`ledgerConflictResetsNewBeginWithoutClosingRuntime` |
| T6 fail-closed 与传输 | 通过 | `ToolGuardHttpServerTest`（6 个，含无 token/错 token、session 不匹配、坏 JSON、超大 body、关闭后拒绝）、`ToolGuardServiceTest.auditFailureDenies`、`MossServerTest.toolGuardDisabledHasNoServer` |
| T7 审计与 PG 迁移 | 未执行（本机无 Docker） | `PostgresToolGuardStoreTest`（5 个 skipped）、`PostgresMigrationTest.migratesToolGuardTablesWithConstraints`、`migrationIsIdempotent`（skipped）；以 CI 为准 |
| T8 不与 DSH 审批重叠 | 通过 | `ToolGuardServiceTest.selfDoesNotNotifyAndCrossNotifies`；`MossHarnessTest.cliProviderAndModelBecomeAgentDefaults` 断言 fake DSH initialize 含 `approvalRequests=false` |
| T9 生命周期与回归 | 通过（宿主/装配级） | `MossServerTest.toolGuardStartsAndStopsWithServer`、`toolGuardDisabledHasNoServer`、`DshRuntimeFactoryTest.injectsToolGuardCredentialAndRevokesOnce`、`startFailureRevokesIssuedCredential`、`ToolGuardTokenRegistryTest`、`MossHarnessTest.toolGuardRequiresServe`、`MossConfigTest.toolGuardDefaultsOffAndParsesApprover`、全量 verify |

### 执行中发现并修复

- `ToolGuardHttpServer` 原用 try-with-resources 关闭 `HttpExchange`，导致异常路径（400/404/409/503）在 catch 写入前连接已关闭，客户端只看到 EOF；改为 `finally` 收口。
- `DshRuntime.start` 对只读的 `resolved.variables()` 直接 `putAll` Tool Guard 凭据，guard 开启时启动必抛 `UnsupportedOperationException`；改为先复制到 `LinkedHashMap`。
- `ToolGuardService.ask` 生成审批草稿后又重新生成 authorizationId，导致审批行指向不存在的授权；改为授权与审批共用同一 id。
- 无在途 turn 的 deny 审计原用公共 `turnId="none"`，不同 session 的同一 `toolCallId` 会撞唯一键；改为 `none:<sessionId>`。
- guard 启用但端点尚未启动时，`issue` 原返回 empty，Runtime 会无 token 启动（fail-open）；改为抛异常，让 Runtime 启动失败。
- Runtime 启动失败原不撤销已签发 token；改为所有失败路径 `revoke`。
- 回环端点原绑 `getLoopbackAddress()` 但下发 `127.0.0.1`；改为显式绑 IPv4 回环。
- `authorize` 幂等检查与写入之间的并发重试原会被当作审计失败 deny；改为唯一键冲突时回读既有授权。
- 并发 `dispatched`/`decideApproval` 原把状态竞态映射成 503；改为 `E_ALREADY_DISPATCHED`/`E_NOT_PENDING`（409）。
- 并发 ASK 恢复时曾会用未落库的审批 id 通知审批人；改为只通知本次真正写入的审批。
- `decideApproval` 在过期竞态下原会返回 `EXPIRED` 审批对象；改为统一抛 `E_NOT_PENDING`。
- PG `decideApproval` 的 lazy expiry 原在事务内 update 后抛异常，EXPIRED 被回滚；改为提交后返回。
- 审批状态查询原只校验 actor，不校验 session；改为 actor + session 都必须与 token 绑定一致。
- 线缆状态值 lowercasing 原受 locale 影响；改为 `Locale.ROOT`。

## 已知问题

- C2a 没有审批 UI，跨 Principal/外部审批用测试替身驱动；真实飞书审批属于 C2b，未覆盖。
- C2a 不包含 DSH 插件：`--tool-guard=on` 只启动回环端点，实际拦截要等 C2b 的 `moss-tool-guard` 插件；开启前必须配置角色/工具授权（PG 表或测试夹具）。
- 跨 Principal 审批人固定为资源所有者；外部审批人固定为单个 `--tool-guard-tenant-approver`。预配置替代审批人、委托、多人审批不在 C2a。
- T7 的 PG 部分在本机无 Docker 时记未执行，不冒充通过；内存与 PG 没有独立的共享 store 契约测试，字段形状一致但未逐字段对拍。
- `dispatched` / 审批状态查询的存储故障映射（503 `E_INTERNAL`）没有 HTTP 级注入测试，由 `statusOf` 代码走查覆盖。
- T9 的 guard-on 端到端只到 `MossAssembly`/`MossServer` 启停；真实 DSH 进程带 token 的完整一轮仍待 C2b/预发。
- 回环 HTTP 依赖本机防火墙/代理配置；C2a 只验证绑定地址与 token，不验证主机级网络隔离。C2a 未设置 socket 读超时。
- `docs/versions/c2-tool-guard/` 沿用 C2 能力编号，不匹配 `.dev-sop/profile.md` 的 `vN-主题` 目录约定；需所有者决定是否改名或修订 SOP。
