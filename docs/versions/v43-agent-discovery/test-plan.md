# v43 · L0–L2 Agent 发现协议 · 测试方案

> 状态：实现已完成（2026-12-25）。T1–T6、T8 通过；T7 网络侧通过、实例侧待 T9；T9 需要参考/真实 Adapter，本实现单元未执行。`services/agent-network` 全量 78 个测试 0 失败、`check_docs.py` 通过。
>
> 需求：[prd.md](prd.md) · 技术设计：[technical-design.md](technical-design.md) · 决议：[ADR 0046](../../decisions/0046-agent-discovery-protocol.md)

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 责任边界（网络层/实例/授权） | T4、T8 |
| A2 L0 目录契约 | T1、T2 |
| A3 L1 描述契约 | T2、T3 |
| A4 L2 调用方上下文与目标过滤 | T4 |
| A5 L2 operation 描述与校验 | T5 |
| A6 失败语义与 v42/v43 兼容 | T6、T7 |
| A7 文档交付与自洽 | T8 |
| A8 入网与 L0–L2 合规 | T9 |

## 用例

### T1 · L0 目录查询、过滤与分页

- 前置：共享临时 Testcontainers PostgreSQL 16（用例用唯一 ID/type 隔离）；主集成夹具（`allow-anonymous-callers=true`，供 T4 匿名用例）与独立匿名关闭夹具（`AgentNetworkAnonymousDisabledIntegrationTest`）各一套；调用方 token 映射 `caller-a`；注册实例：
  - `alpha`：`listed=true`，`agentType=example.project`，初始 `description="alpha one-line"`、`instructions="alpha detailed instructions"`，`capabilitySummary={"session.create":true,"kind":"alpha"}`，WSS `hello` 更新为 `description="alpha hello one-line"`、`instructions="alpha hello detailed"` 并在线；
  - `beta`：`listed=true`，同一 `agentType`，`description="beta one-line"`，`capabilitySummary={"kind":"beta"}`，离线；
  - `gamma`：`listed=false`，同一 `agentType`，离线；
  - `delta`：`listed=true`，同一 `agentType`，已撤销（`revokedAt` 非空）；
  - `epsilon`：`listed=true`，不同 `agentType`（验证 `agentType` 精确过滤），离线；
  - 另插入 201 条独立 `bulk-<uuid>` type 的 `listed=true` 批量实例，仅用于 `limit` 夹取验证，用例结束删除。
- 步骤：
  1. 匿名关闭夹具下无 token 请求目录/拓扑/单查/help；主夹具下非法 token 请求 `GET /api/v1/agents`；
  2. 合法 caller token 按 `agentType` 请求 `GET /api/v1/agents`；
  3. 依次带 `capability=kind`、`capability=session.create`、`capability=beta`（标量）、`health=ONLINE`、`health=online`、`health=UNKNOWN`；
  4. 带 `limit=1` 与 `cursor=<第一页最后 agentId>`；
  5. 普通实例带 `limit=0`、`limit=500`、`limit=abc`；201 条批量实例带 `limit=500`、`limit=9999999999`。
- 期望：
  1. 匿名关闭时无 token 均 401 `E_UNAUTHORIZED`；非法 token 401；合法 token 200；
  2. 只包含 `alpha`、`beta`（active 且 `listed=true`）；不包含 `gamma`、已撤销 `delta`、不同 type 的 `epsilon`；按 `agentId` 升序；`alpha` 项含 `description="alpha hello one-line"`，且 `instructions` 为 `null`（不得返回详细说明）；
  3. 过滤精确命中（`capability=kind`/`capability=session.create` 匹配顶层 key；`capability=beta` 匹配顶层标量值；`health=ONLINE`/`online` 只留 `alpha`；`health=UNKNOWN` 返回 HTTP 200 且空 `items`）；
  4. `limit=1` 返回 1 条且 `nextCursor` 非空；用该 cursor 取下一页只返回下一条，无更多时 `nextCursor=null`；
  5. `limit=0` 夹取为 1；`limit=500` 与 `limit=9999999999` 在 201 条上均夹取为 200 且 `nextCursor` 非空；`limit=abc` 返回 400 `E_VALIDATION`。

### T2 · L0 拓扑、listed 与直接 descriptor 查询

- 前置：在 T1 数据基础上创建关系 `PARENT_OF alpha→beta`、`PEER alpha→gamma`、`PEER alpha→epsilon`；`alpha` 在线，`gamma` 仍 `listed=false`；`delta` 已撤销。
- 步骤：
  1. `GET /api/v1/topology?agentType=example.project`；
  2. 同一路径加 `health=ONLINE`、`agentId=beta`；
  3. `GET /api/v1/agents/gamma`（listed=false）；
  4. `GET /api/v1/agents/delta`（已撤销）；
  5. `GET /api/v1/agents/not-registered`；
  6. 无 token 请求上述任意端点（匿名关闭夹具）。
- 期望：
  1. 节点只有 active 且 listed 的实例（`alpha`、`beta`；无 `gamma`/`delta`/`epsilon`）；边只有 `alpha→beta`，涉及 `gamma`（unlisted）或 `epsilon`（type 被过滤）的边被裁掉；
  2. 过滤只影响节点及其相关边；`?agentType=...` 只剩 `alpha`、`beta` 与 `alpha→beta`；`?health=ONLINE` 只留 `alpha` 且无 edge；`?agentId=beta` 只留 `beta` 且无 edge；
  3. 返回 200，`listed=false`，`description="gamma one-line"`，`instructions` 为详细说明；
  4. 返回 200，`revokedAt` 非空，`health=OFFLINE`，`listed=true`；
  5. 返回 404 `E_NOT_FOUND`；
  6. 均返回 401 `E_UNAUTHORIZED`。

### T3 · L1 `AgentDescriptor` 字段、来源与健康

- 前置：注册 `agent`（`listed=false`，初始无连接；管理面提供 `description`/`instructions`）；调用方 token；WSS 凭据；管理面 `POST /api/v1/admin/instances/{agentId}/listed` 用于变更 `listed`。
- 步骤：
  1. 未连接时调用 `GET /api/v1/agents/agent`；
  2. 建立 WSS 并发送 `hello`，包含 `agentType`、`runtimeRef`、`displayName`、`protocolVersion=v1`、`catalogVersion=v1`、`description`、`instructions`、`capabilities`（写入 `capabilitySummary`）、`metadata`，并故意携带 `listed=true`；
  3. 发送 `hello` 后查询单查描述与 L0 列表；
  4. 管理面把 `listed` 更新为 `true`，再次查询 L0；
  5. 重连并发送省略 `description`/`instructions` 且携带 `listed=false` 的 `hello`，确认已有值不被覆盖、`listed` 不被 `hello` 修改；
  6. 再次发送 `description`/`instructions` 为空串或仅空白的 `hello`，确认已有值不被清空；
  7. 管理面或 `hello` 提交超长 `description`（>1024 Unicode 字符）/`instructions`（>32 KiB UTF-8），并验证 1024 个 emoji 描述可接受；确认返回 `E_VALIDATION` 且不修改字段；
  8. 断开 WSS 或等待心跳超时后再次查询。
- 期望：
  1. 返回 200，`health=OFFLINE`，`listed=false`，`description`/`instructions` 为管理面初始值；
  2. 握手成功，`hello.ack` 正常；
  3. 单查返回 `health=ONLINE`，`agentType`/`runtimeRef`/`displayName`/版本/`description`/`instructions`/`capabilitySummary`/`metadata` 已按 `hello` 更新，`listed=false`；L0 列表为空（`listed=false` 且 `hello` 不能改成公开）；顶层不出现 owner/dataScope/visibility 等业务字段（`metadata` 内 opaque 值除外）；
  4. 管理面更新 `listed=true` 后 L0 可查到，项包含 `description`、`instructions` 为 `null` 或省略；
  5. 重连 hello 后 `description`/`instructions` 保持不变，`listed` 仍为 `true`；
  6. 空串或仅空白 `description`/`instructions` 视为未提供，已有值保持不变；
  7. 超长管理面返回 400 `E_VALIDATION`；超长 `hello` 返回 Gateway `E_VALIDATION` error 帧，`health` 仍为 `OFFLINE` 且已有字段不被修改；1024 个 emoji 描述按 Unicode 字符计数可接受；
  8. 返回 200 且 `health=OFFLINE`（健康不落库、从连接态派生）。

### T4 · L2 `sourceRef` 注入与目标按调用方过滤

- 前置：两个调用方 token 分别映射 `caller-a`、`caller-b`；主集成夹具 `allow-anonymous-callers=true` 供匿名用例；脚本化 Agent 实例在线，记录收到的 `catalog.request`，并根据 `sourceRef` 返回不同 operation：
  - `caller-a` → `[{name:"op.a"},{name:"op.common"}]`；
  - `caller-b` → `[{name:"op.b"},{name:"op.common"}]`；
  - 缺失 `sourceRef`（模拟 v42 网络）→ `[{name:"op.default"}]`（实例侧路径归 T9/参考 Adapter）；
  匿名请求得到 `sourceRef="anonymous"`。
- 步骤：
  1. 以 `caller-a` 请求 `GET /api/v1/agents/{id}/help`；
  2. 以 `caller-b` 请求同一 endpoint；
  3. 读取脚本化 Agent 收到的 `catalog.request` 帧，核对 `connectionId`/`epoch` 与当前连接一致；
  4. 以 `caller-a` + 自报 `X-Source-Ref: caller-b` 请求 help；
  5. 以 `caller-a` 请求 `GET /api/v1/agents/{id}/help?operation=op.b`；
  6. 不带 Authorization 请求 help；
  7. 检查帧中不出现原始 caller token、HTTP `Authorization` header 或调用方自报的 `sourceRef` 字段。
- 期望：
  1. 200，返回 `op.a`、`op.common`；
  2. 200，返回 `op.b`、`op.common`（证明网络层不按主体过滤、目标过滤生效）；
  3. 请求帧包含正确 `requestId`、当前 `connectionId`/`epoch`、`sourceRef="caller-a"`/`"caller-b"`；任何自报的 `sourceRef` 都不能覆盖网络注入值；
  4. 请求帧 `sourceRef` 仍为 `caller-a`（自报 `X-Source-Ref` 被忽略）；
  5. 404 `E_NOT_FOUND`（`op.b` 在 `caller-a` 的可见集合中不存在，与不存在不可区分）；
  6. 请求帧 `sourceRef="anonymous"`；目标按自身策略决定匿名可见集合；
  7. 帧中无原始 token/Authorization/任意 HTTP headers；顶层 `sourceRef` 由网络注入且只有它能作为来源。

### T5 · L2 `OperationDescriptor` 规范化、校验与 `operation` 查询

- 前置：脚本化 Agent 在线；先返回一个包含全部可选字段的 operation 与一个最小 operation；随后按用例依次返回非法响应。
- 步骤：
  1. 请求 `GET /api/v1/agents/{id}/help`；
  2. 请求 `GET /api/v1/agents/{id}/help?operation=session.create`、`?operation=ping`（最小 operation）与 `?operation=missing`；
  3. 依次让 Agent 返回：
     a. 缺少 `operations` 字段；
     b. `operations` 不是数组；
     c. 条目不是对象；
     d. `name` 缺失/空白/非字符串；
     e. 同一 catalog 内 `name` 重复；
     f. `description` 非字符串 / `inputSchema`/`outputSchema`/`metadata` 非对象 / `requiredActions` 非字符串数组或含空白/非字符串 / `idempotent` 非布尔 / `timeoutMs` 为 0、负数或非整数 / `version` 为空串 / `errors`/`examples` 非字符串数组或含非字符串 / `sideEffect` 不在 `READ|WRITE|EXECUTE`；
     g. `error` 为非对象、`error.message`/`error.code` 非字符串（信封非法）；
     h. `error` 为对象（含 `{message:"catalog unavailable"}` 与 `{}`）。
- 期望：
  1. 200；`help` 列表返回 `OperationSummary[]`：每项只含 `name`、`version`、`description`、`sideEffect`、`requiredActions`、`idempotent`、`metadata`，**不含** `inputSchema`、`outputSchema`、`timeoutMs`、`errors`、`examples`；摘要字段按默认值规范化（`version` 默认 `v1`、`description` 默认 `""`、`requiredActions` 默认 `[]`、`idempotent` 默认 `false`、`metadata` 默认 `{}`）；`requiredActions` 原样透传、不被网络层过滤/解释；最小 operation 也按默认值投影；
  2. `?operation=session.create`/`ping` 命中时返回单个完整 `OperationDescriptor`（含 `inputSchema`/`outputSchema`/`sideEffect`/`requiredActions`/`idempotent`/`timeoutMs`/`errors`/`examples`/`metadata`，缺失的可选字段按默认值规范化；`sideEffect`/`timeoutMs` 缺省为显式 `null`）；`?operation=missing` 返回 404 `E_NOT_FOUND`；
  3. a–g 均返回 400 `E_VALIDATION` 且不返回部分 catalog；h 返回 422 `E_UNSUPPORTED`，`message` 为目标 `message`（空对象或缺失时使用网络默认消息 `"operation catalog unavailable"`）。

### T6 · L2 失败、超时、错误映射与陈旧响应绑定

- 前置：脚本化 Agent 在线；可控制其关闭连接、重连、忽略请求、返回错误或发送陈旧 `catalog.response`。
- 步骤：
  1. 目标离线时请求 help；建立连接（或重连）后请求 help；
  2. Agent 忽略 `catalog.request`，等待 5 秒超时；
  3. Agent 返回 `error: {message:"catalog unavailable"}` / `{}` / 非法信封（T5 覆盖）；
  4. Agent 返回 `catalog.response`，但 `requestId` 错误；随后返回正确响应；
  5. 在请求 pending 期间让 Agent 重连（新 epoch），先用旧 connectionId/epoch 回复，再用新 connectionId/epoch 回复旧 requestId；随后在新连接上发起新 help 并响应，断言旧请求最终 504；
  6. 请求 pending 期间连接直接断开且不重连时，按超时 504 处理（见技术设计 §1.5 澄清）。

- 期望：
  1. 离线 503 `E_UNAVAILABLE`，`retryable=true`；目标撤销时 404 `E_NOT_FOUND`；建立/重连后 help 返回 200；
  2. 504 `E_UNKNOWN`，`retryable=true`，不返回部分结果；
  3. 422 `E_UNSUPPORTED`，`message="catalog unavailable"`（空对象/缺省用默认消息）；
  4. 错误 `requestId` 的响应被忽略（向 Agent 返回 `E_CONFLICT`），当前请求不误完成；正确响应返回 200；
  5. 旧 connectionId/epoch 或旧 requestId+新 epoch 的响应均返回 `E_CONFLICT`，不完成旧 pending；新连接上的新 help 返回 200；旧 pending 最终 504 `E_UNKNOWN`，不会把旧响应当成功。

### T7 · v42 ↔ v43 向后兼容与回归

- 前置：v42 版本网络/实例行为（可用 v42 打包服务或 v42 风格解析器/响应器模拟）；v43 实现；v42 原有 68 个服务测试（含 7 个 ArchUnit 架构测试）。
- 步骤：
  1. v43 网络向只返回 `{name, description?, metadata?}` 且忽略 `sourceRef` 的 v42 风格实例请求 help（列表与 `?operation=`）；
  2. v43 实例向缺失 `sourceRef` 的 v42 风格网络请求返回默认 catalog，确认帧不含必需新字段（归 T9/参考 Adapter）；
  3. 用 v42 风格网络解析器读取 v43 实例返回的带新增字段的 `catalog.response`（归 T9/参考 Adapter）；
  4. 用 v42 风格的注册/`hello`（不带 `description`/`instructions`）接入 v43 网络，查询 L0 列表与 L1 单查；
  5. 在空库与已有 V1 数据的库上运行 v43 Flyway（V1 + V2），并核对 V2 仅新增可空列、无新表/索引；
  6. 运行 v42 原有服务测试 68 个（含架构测试）。

- 期望：
  1. 200；`help` 列表返回 `OperationSummary[]`（含 `name/description/metadata` 与默认值），`?operation=` 返回完整 `OperationDescriptor`；v42 实例不被 `sourceRef` 影响；
  2. 待参考 Adapter 覆盖；
  3. 待参考 Adapter 覆盖；
  4. v42 注册/`hello` 不报错，`description`/`instructions` 为 `null`，L0/L1 仍返回 200；
  5. V2 迁移可重复启动幂等；存量 V1 旧行可读且两列为 `null`；升级前后表集合与索引集合不变；无新表/索引；协议仍为 v1；
  6. v42 原有 68 个测试全部通过。

### T8 · 文档交付、边界与链接检查

- 前置：本版本四份新增文档（PRD/技术设计/测试方案/ADR 0046）存在。
- 步骤：
  1. 运行 `python3 scripts/check_docs.py`；
  2. 运行 `python3 scripts/next_number.py` 确认下一个 ADR 编号为 0047（0046 已被本文档占用）；
  3. 对照 [ADR 0044](../../decisions/0044-network-routing-vs-endpoint-authorization.md) 与 [ADR 0046](../../decisions/0046-agent-discovery-protocol.md) 检查：网络层无 owner/Grant/Delegation/visibility 表或授权结论；`sourceRef` 仅作为 opaque 上下文；L2 过滤在目标侧；
  4. 检查技术设计引用的现有文件/符号（`AgentDirectoryController`、`DirectoryService`、`OperationCatalogGateway`、`GatewayOperationCatalog`、`OperationDescriptor`、`ApiExceptionHandler` 等）均存在。
- 期望：
  1. 退出 0，文档相对链接全部通过；
  2. 输出 `下一个 ADR 编号: 0047`；
  3. 文档边界与 ADR 0044/0046 一致，无业务授权字段/逻辑混入网络层；
  4. 引用符号可在 `services/agent-network` 中找到（或明确标注为 v43 实现阶段新增字段）。

### T9 · 入网与 L0–L2 合规验收（参考/真实 Adapter）

- 前置：一个声称完成 v43 L0–L2 适配的参考/真实 Agent Adapter；独立测试数据库；管理面将其注册为 `listed=true` 并签发实例凭据；调用方 token。
- 步骤：
  1. Adapter 建立 WSS 并发送 `hello`（携带非空 `description` 与非空 Markdown `instructions`）；
  2. 调用方 `GET /api/v1/agents` 与 `GET /api/v1/agents/{id}`；
  3. 调用方 `GET /help` 与 `GET /help?operation=<name>`，并检查 Adapter 收到的 `catalog.request.sourceRef`；
  4. 以不同 `sourceRef` 调用 `/help`（若 Adapter 实现过滤）；
  5. 将 Adapter 改为不处理 `catalog.request`（模拟仅连接入网的未适配实例），再请求 `/help`。
- 期望：
  1. 握手成功，`hello.ack` 返回，连接进入 `ONLINE`；
  2. 目录项包含非空 `description` 且不含 `instructions`；单查包含非空 `description` 与 `instructions`；
  3. `catalog.request` 收到网络注入的 `sourceRef`；`/help` 列表返回 `OperationSummary[]`，单 operation 返回完整 `OperationDescriptor`；响应在 5 秒内；
  4. Adapter 按自身策略返回对应可见集合（无策略时返回默认集合；网络层不追加 per-subject 过滤）；
  5. 未响应 `catalog.request` 的仅连接实例不满足 L0–L2 合规：`/help` 超时/不可用；它仍可作为 v42 兼容连接存在，但 T9 判定为不合规，不视为通过。

## 环境与数据

- 实现测试环境：JDK 25、Maven 3.9+、Docker 29+（Testcontainers PostgreSQL 16）、`services/agent-network` 服务与随机端口、Java 集成测试里的脚本化 WSS Agent；数据库迁移包含 `V1__init.sql` 与 `V2__agent_discovery_profile.sql`。
- 主集成夹具与匿名关闭夹具共享同一个临时 Testcontainers PostgreSQL 16；用例通过唯一 `agentId`/`agentType` 隔离，批量 201 条数据在用完后删除；不接触生产数据库/生产实例。测试类不得并行执行（第二个 Spring 上下文启动时会清理陈旧连接）。
- 调用方 token 通过测试配置 `moss.agent-network.caller-tokens` 注入。主集成夹具为 T4 匿名用例全局开启 `allow-anonymous-callers=true`；T1/T2 的无 token 401 由独立上下文 `AgentNetworkAnonymousDisabledIntegrationTest` 在 `allow-anonymous-callers=false` 下验证。
- 本地运行需设置 Colima Docker 环境：`DOCKER_HOST=unix:///Users/lijinzhao/.colima/default/docker.sock`、`TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`、`TESTCONTAINERS_RYUK_DISABLED=true`（本机无法拉取 ryuk 镜像，直接复用已缓存的 `postgres:16`）。
- 设计阶段“只执行 T8、不启动服务”的记录已由本实现单元结果取代。

## 结果

| 用例 | 结果 | 证据 / 说明 |
|---|---|---|
| T1 | 通过 | `AgentNetworkIntegrationTest.l0DirectoryFiltersPaginationAndHidesInstructions`（过滤、分页、撤销/不同 type 排除、201 条 limit 夹取、instructions 不泄露；批量行用后删除） + `AgentNetworkAnonymousDisabledIntegrationTest`（匿名关闭下无 token 401） |
| T2 | 通过 | 同一 `l0DirectoryFiltersPaginationAndHidesInstructions`（拓扑节点/边裁剪、`health`/`agentId` 过滤、撤销实例直接查询 200 + `revokedAt` + `OFFLINE`） + `AgentNetworkAnonymousDisabledIntegrationTest`（拓扑无 token 401） |
| T3 | 通过 | `AgentNetworkIntegrationTest.agentProfileDescriptionInstructionsAndValidation`（`listed=false`、hello 不能改 listed、管理面 listed 更新、capabilities/metadata、空串/空白保留、顶层无业务字段、超长/空白/1024 emoji 边界） |
| T4 | 通过 | `AgentNetworkIntegrationTest.helpForwardsSourceRefAndRespectsTargetFiltering`（caller-a/b 注入、目标过滤、`X-Source-Ref` 自报忽略、connectionId/epoch、anonymous、无 token/header 泄露） |
| T5 | 通过 | `AgentNetworkIntegrationTest.helpProjectsSummaryAndValidatesOperationDescriptors`（Summary 投影、最小/full descriptor、默认值显式 null、完整非法字段矩阵含 1.5/"100"/errors[1]、error 对象/非对象/空对象、missing 404） |
| T6 | 通过 | `AgentNetworkIntegrationTest.helpFailureTimeoutAndStaleBinding`、`helpReconnectAndEpochFencing`、`helpDisconnectWhilePendingTimesOut`（离线 503、撤销 404、错误 requestId/旧 epoch `E_CONFLICT`、新连接 200、旧 pending 504、断线 pending 504） |
| T7 | 部分通过（网络侧） | 网络侧：`AgentNetworkIntegrationTest.v42MinimalHelloAndCatalogRemainCompatible`、`AgentNetworkDatabaseTest.migrationCreatesOnlyAgentNetworkTables` / `v1DatabaseWithExistingRowsUpgradesAdditivelyToV2` / `reopeningDatabaseDoesNotRepeatMigration`；全量 78 测试包含 v42 基线 68 个（含 7 个 ArchUnit 架构测试）无回归。实例侧（步骤 2/3：缺失 `sourceRef` 默认 catalog、旧解析器读取新增字段、真实旧二进制互操作）待 T9/参考 Adapter |
| T8 | 通过 | `python3 scripts/check_docs.py` 输出“文档链接检查通过”；`python3 scripts/next_number.py` 输出 `下一个 ADR 编号: 0047`；四份 v43 文档链接与符号核对通过 |
| T9 | 未执行 | 本实现单元没有参考/真实 Adapter；v43 实例侧默认 catalog、v42 解析器读新增字段、完整 L0–L2 合规验收待后续 Adapter 单元执行 |

```text
$ DOCKER_HOST=unix:///Users/lijinzhao/.colima/default/docker.sock \
  TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock \
  TESTCONTAINERS_RYUK_DISABLED=true \
  mvn -B -ntp -f services/agent-network/pom.xml verify
Tests run: 78, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

$ python3 scripts/check_docs.py
文档链接检查通过

$ python3 scripts/next_number.py
下一个 ADR 编号: 0047
```

## 已知问题

- T9 尚未执行：参考/真实 Agent Adapter 的 L0–L2 合规（含 v43 实例在缺失 `sourceRef` 时的默认 catalog、v42 旧解析器读取新增字段、真实旧二进制互操作）需在后续 Adapter 单元验收；因此 T7 实例侧未完成。
- `catalog.request` 发出后、响应返回前目标连接断开或被新 epoch 替代时，pending 请求等待 5 秒固定超时并返回 504 `E_UNKNOWN`，不返回部分结果；该语义已由 T6 的两个用例固定（见技术设计 §1.5）。
- `instructions` 未提供时在 JSON 中显式输出 `null`（L0 列表同样不包含详细说明内容）。
- `listed=false` 直接按 `agentId` 查询仍返回 200 是 Q1 的明确决定，不是未修 bug；未来若产品要求不同语义，需要另行设计目标侧授权语义。
