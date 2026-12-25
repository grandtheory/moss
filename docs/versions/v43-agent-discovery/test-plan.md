# v43 · L0–L2 Agent 发现协议 · 测试方案

> 状态：设计已定稿（2026-12-25，所有者确认）。本单元**只交付协议设计**，T1–T7、T9 为实现完成后执行；T8 为文档检查，已在设计单元执行。
>
> 需求：[prd.md](prd.md) · 技术设计：[technical-design.md](technical-design.md) · 决议：[ADR 0046](../../decisions/0046-agent-discovery-protocol.md)

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 责任边界（网络层/实例/授权） | T4、T8 |
| A2 L0 目录契约 | T1、T2 |
| A3 L1 描述契约 | T3 |
| A4 L2 调用方上下文与目标过滤 | T4 |
| A5 L2 operation 描述与校验 | T5 |
| A6 失败语义与 v42/v43 兼容 | T6、T7 |
| A7 文档交付与自洽 | T8 |
| A8 入网与 L0–L2 合规 | T9 |

## 用例

### T1 · L0 目录查询、过滤与分页

- 前置：独立测试数据库与服务；调用方 token 映射 `caller-a`；注册实例：
  - `alpha`：`listed=true`，`agentType=example.project`，`description="项目会话与任务协作助手"`，`instructions="详细使用说明（Markdown）"`，`capabilitySummary={"session.create":true,"kind":"project"}`，WSS `hello` 在线；
  - `beta`：`listed=true`，`agentType=example.other`，`capabilitySummary={"kind":"project"}`，离线；
  - `gamma`：`listed=false`，`agentType=example.project`，离线；
  - `delta`：已撤销（`revokedAt` 非空），`listed=true`。
- 步骤：
  1. 无 token / 非法 token 请求 `GET /api/v1/agents`；
  2. 合法 caller token 请求 `GET /api/v1/agents`；
  3. 依次带 `agentType=example.project`、`capability=kind`、`capability=session.create`、`capability=project`、`health=ONLINE`、`health=online`、`health=UNKNOWN`；
  4. 带 `limit=1` 与 `cursor=<第一页最后 agentId>`；
  5. 带 `limit=0`、`limit=500`、`limit=abc`。
- 期望：
  1. 分别为 401 `E_UNAUTHORIZED`；
  2. 只包含 `alpha`、`beta`（active 且 `listed=true`）；不包含 `gamma`、`delta`；按 `agentId` 升序；`alpha` 项含 `description="项目会话与任务协作助手"`，且不含 `instructions`（字段省略或为 `null`，不得返回详细说明）；
  3. 过滤精确命中（`capability=kind`/`capability=session.create` 匹配顶层 key；`capability=project` 匹配顶层标量值；`health=ONLINE` 只留 `alpha`；`health=online` 结果一致；`health=UNKNOWN` 返回空 `items` 且 HTTP 200）；
  4. `limit=1` 返回 1 条且 `nextCursor` 非空；用该 cursor 取下一页只返回下一条，无更多时 `nextCursor=null`；
  5. `limit=0` 夹取为 1；`limit=500` 夹取为 200；`limit=abc` 返回 400 `E_VALIDATION`。

### T2 · L0 拓扑、listed 与直接 descriptor 查询

- 前置：在 T1 数据基础上创建关系 `PARENT_OF alpha→beta`、`PEER alpha→gamma`；`gamma` 仍 `listed=false`；`delta` 已撤销。
- 步骤：
  1. `GET /api/v1/topology`；
  2. `GET /api/v1/topology?agentType=example.project`、`?health=ONLINE`、`?agentId=beta`；
  3. `GET /api/v1/agents/gamma`（listed=false）；
  4. `GET /api/v1/agents/delta`（已撤销）；
  5. `GET /api/v1/agents/not-registered`；
  6. 无 token 请求上述任意端点。
- 期望：
  1. 节点只有 active 且 listed 的实例（`alpha`、`beta`；无 `gamma`/`delta`）；边只有 `alpha→beta`，无涉及 `gamma` 的边；
  2. 过滤只影响节点及其相关边；`?agentType=example.project` 只剩 `alpha` 且无 edge；`?health=ONLINE` 只留在线节点；`?agentId=beta` 只留 `beta` 且无 edge；
  3. 返回 200，`listed=false`，其余 summary 字段完整；
  4. 返回 200，`revokedAt` 非空，`health=OFFLINE`；
  5. 返回 404 `E_NOT_FOUND`；
  6. 均返回 401 `E_UNAUTHORIZED`。

### T3 · L1 `AgentDescriptor` 字段、来源与健康

- 前置：注册 `alpha`（`listed=false`，初始无连接；管理面可选 `description`/`instructions`）；调用方 token；WSS 凭据。
- 步骤：
  1. 未连接时调用 `GET /api/v1/agents/alpha`；
  2. 建立 WSS 并发送 `hello`，包含 `agentType`、`runtimeRef`、`displayName`、`protocolVersion=v1`、`catalogVersion=v1`、`description`、`instructions`、`capabilities`（写入 `capabilitySummary`）、`metadata`；
  3. 发送 `hello` 后查询单查描述与 L0 列表；
  4. 再发送一次省略 `description`/`instructions` 的更新类 `hello`（或重连 hello），确认已有值不被覆盖；
  5. 断开 WSS 或等待心跳超时后再次查询；
  6. 管理面或 `hello` 提交超长 `description`（>1024 字符）/`instructions`（>32 KiB UTF-8），确认返回 `E_VALIDATION`；
  7. 检查无 `hello` 方式可以修改 `listed`。
- 期望：
  1. 返回 200，`health=OFFLINE`，所有 §2.2 字段存在且类型正确（`capabilitySummary`/`metadata` 为 JSON object，`listed=false`，`revokedAt=null`；未提供时 `description`/`instructions` 为 `null`）；
  2. 握手成功，`hello.ack` 正常；
  3. 单查返回 `health=ONLINE`，`agentType`/`runtimeRef`/`displayName`/版本/`description`/`instructions`/`capabilitySummary`/`metadata` 已按 `hello` 更新，`listed=false`；L0 列表项包含 `description` 但不包含 `instructions`；返回中不出现 owner/dataScope/visibility 等业务字段；
  4. 已有 `description`/`instructions` 保持不变（缺失/`null` 不覆盖）；
  5. 返回 200 且 `health=OFFLINE`（健康不落库、从连接态派生）；
  6. 管理面返回 400 `E_VALIDATION`；`hello` 返回 Gateway `E_VALIDATION` error 帧，且不更新对应超长字段；
  7. `listed` 仍为 `false`；没有通过 `hello` 修改公开状态的路径。

### T4 · L2 `sourceRef` 注入与目标按调用方过滤

- 前置：两个调用方 token 分别映射 `caller-a`、`caller-b`；脚本化 Agent 实例在线，记录收到的 `catalog.request`，并根据 `sourceRef` 返回不同 operation：
  - `caller-a` → `[{name:"op.a"},{name:"op.common"}]`；
  - `caller-b` → `[{name:"op.b"},{name:"op.common"}]`；
  - 缺失 `sourceRef`（模拟 v42 网络）→ `[{name:"op.default"}]`；
  另外配置 `allow-anonymous-callers=true` 的一次测试，匿名请求得到 `sourceRef="anonymous"`。
- 步骤：
  1. 以 `caller-a` 请求 `GET /api/v1/agents/{id}/help`；
  2. 以 `caller-b` 请求同一 endpoint；
  3. 读取脚本化 Agent 收到的 `catalog.request` 帧；
  4. 以 `caller-a` 请求 `GET /api/v1/agents/{id}/help?operation=op.b`；
  5. 配置 `allow-anonymous-callers=true`，不带 Authorization 请求 help；
  6. 检查帧中不出现原始 caller token、HTTP `Authorization` header 或调用方自报的 `sourceRef` 字段。
- 期望：
  1. 200，返回 `op.a`、`op.common`；
  2. 200，返回 `op.b`、`op.common`（证明网络层不按主体过滤、目标过滤生效）；
  3. 请求帧包含正确 `requestId`、当前 `connectionId`/`epoch`、`sourceRef="caller-a"`/`"caller-b"`；无 `sourceRef` 的自报值可以覆盖它；
  4. 404 `E_NOT_FOUND`（`op.b` 在 `caller-a` 的可见集合中不存在，与不存在不可区分）；
  5. 请求帧 `sourceRef="anonymous"`；目标按自身策略决定匿名可见集合；
  6. 帧中无原始 token/Authorization/任意 HTTP headers；顶层 `sourceRef` 由网络注入且只有它能作为来源。

### T5 · L2 `OperationDescriptor` 规范化、校验与 `operation` 查询

- 前置：脚本化 Agent 在线；先返回一个包含全部可选字段的 operation 与一个最小 operation；随后按用例依次返回非法响应。
- 步骤：
  1. 请求 `GET /api/v1/agents/{id}/help`；
  2. 请求 `GET /api/v1/agents/{id}/help?operation=session.create` 与 `?operation=missing`；
  3. 依次让 Agent 返回：
     a. 缺少 `operations` 字段；
     b. `operations` 不是数组；
     c. 条目不是对象；
     d. `name` 缺失或空串；
     e. 同一 catalog 内 `name` 重复；
     f. `description` 不是字符串 / `inputSchema` 不是对象 / `requiredActions` 不是字符串数组 / `idempotent` 不是布尔 / `timeoutMs` 为 0 或负数 / `sideEffect` 不在 `READ|WRITE|EXECUTE`；
     g. `error` 为非空对象（含 `message`）。
- 期望：
  1. 200；`help` 列表返回 `OperationSummary[]`：每项只含 `name`、`version`、`description`、`sideEffect`、`requiredActions`、`idempotent`、`metadata`，**不含** `inputSchema`、`outputSchema`、`timeoutMs`、`errors`、`examples`；摘要字段按默认值规范化（`version` 默认 `v1`、`description` 默认 `""`、`requiredActions` 默认 `[]`、`idempotent` 默认 `false`、`metadata` 默认 `{}`）；`requiredActions` 原样透传、不被网络层过滤/解释；最小 operation 也按默认值投影；
  2. `?operation=session.create` 命中时返回单个完整 `OperationDescriptor`（含 `inputSchema`/`outputSchema`/`sideEffect`/`requiredActions`/`idempotent`/`timeoutMs`/`errors`/`examples`/`metadata`，缺失的可选字段按默认值规范化）；`?operation=missing` 返回 404 `E_NOT_FOUND`；
  3. a–f 均返回 400 `E_VALIDATION` 且不返回部分 catalog；g 返回 422 `E_UNSUPPORTED` 且 `message` 为目标的 `message`（缺省时使用网络默认消息）。

### T6 · L2 失败、超时、错误映射与陈旧响应绑定

- 前置：脚本化 Agent 在线；可控制其关闭连接、忽略请求、返回错误或发送陈旧 `catalog.response`。
- 步骤：
  1. 关闭 Agent 连接（离线）后请求 help；重新连接后请求 help；
  2. Agent 忽略 `catalog.request`，等待 5 秒超时；
  3. Agent 返回 `error: {message:"catalog unavailable"}`；
  4. Agent 返回 `catalog.response`，但 `requestId` 错误；随后返回正确响应；
  5. 在请求 pending 期间让 Agent 重连（新 epoch）后用旧 connectionId/epoch 回复，再验证当前请求。

- 期望：
  1. 离线 503 `E_UNAVAILABLE`，`retryable=true`；目标撤销时 404 `E_NOT_FOUND`；重连后可正常获取 200；
  2. 504 `E_UNKNOWN`，`retryable=true`，不返回部分结果；
  3. 422 `E_UNSUPPORTED`，`message="catalog unavailable"`；
  4. 错误 `requestId` 的响应被忽略（或向 Agent 返回 `E_CONFLICT`），当前请求不误完成；正确响应返回 200；
  5. 旧连接/旧 epoch 响应不完成当前 pending；结果只能是 200（新连接响应）或超时 504，不会把旧响应当成功。

### T7 · v42 ↔ v43 向后兼容与回归

- 前置：v42 版本网络/实例行为（可用 v42 打包服务或 v42 风格解析器/响应器模拟）；v43 实现；v42 原有 68 个服务测试。
- 步骤：
  1. v43 网络向只返回 `{name, description?, metadata?}` 且忽略 `sourceRef` 的 v42 风格实例请求 help（列表与 `?operation=`）；
  2. v43 实例向缺失 `sourceRef` 的 v42 风格网络请求返回默认 catalog，确认帧不含必需新字段；
  3. 用 v42 风格网络解析器读取 v43 实例返回的带新增字段的 `catalog.response`；
  4. 用 v42 风格的注册/`hello`（不带 `description`/`instructions`）接入 v43 网络；
  5. 在空库与已有 V1 数据的库上运行 v43 Flyway（V1 + V2），并核对 V2 仅新增可空列、无新表/索引；
  6. 运行 v42 原有服务测试 68 个。

- 期望：
  1. 200；`help` 列表返回 `OperationSummary[]`（含 `name/description/metadata` 与默认值），`?operation=` 返回完整 `OperationDescriptor`；v42 实例不被 `sourceRef` 影响；
  2. v43 实例在缺少 `sourceRef` 时返回默认可见集合而不报错；
  3. v42 解析器忽略新增字段并得到 name/description/metadata，仍返回 200；
  4. v42 注册/`hello` 不报错，`description`/`instructions` 为 `null`，L0/L1 仍返回 200；
  5. V2 迁移可重复启动幂等；旧行可读且两列为 `null`；无新表/索引；协议仍为 v1；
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

- 实现后执行 T1–T7、T9 的环境：JDK 25、Maven 3.9+、Docker 29+（Testcontainers PostgreSQL 16）、`services/agent-network` 服务与随机端口、脚本化 WSS Agent（Node 24 内置 WebSocket，支持自定义 `Authorization` header；或 Java 测试 harness）；数据库迁移包含 `V1__init.sql` 与实现阶段新增的 `V2__agent_discovery_profile.sql`。
- 数据全部为测试实例：`agentId` 带测试前缀；凭据由管理面临时签发；测试结束关闭连接、撤销凭据与实例；不接触生产数据库/生产实例。
- 调用方 token 通过测试配置 `moss.agent-network.caller-tokens` 注入；匿名测试仅临时设置 `allow-anonymous-callers=true`。
- 本单元仅执行 T8：命令 `python3 scripts/check_docs.py`、`python3 scripts/next_number.py`，不启动服务、不改数据库。

## 结果

| 用例 | 结果 | 证据 / 说明 |
|---|---|---|
| T1–T7、T9 | 未执行 | 本单元只交付协议设计；实现评审通过后另开工作区执行 |
| T8 | 通过（文档检查与符号引用检查） | 见下方证据；设计已由所有者确认定稿；`check_docs` 通过，`next_number` 输出 0047，引用的现有文件均存在 |

```text
$ python3 scripts/check_docs.py
文档链接检查通过

$ python3 scripts/next_number.py
下一个 ADR 编号: 0047

符号引用检查：AgentDirectoryController、DirectoryService、ConnectionService、
TopologyService、CallerAuthenticator、HttpCallerAuthenticator、
OperationCatalogGateway、GatewayOperationCatalog、GatewayWebSocketHandler、
GatewayFrameCodec、ApiModels、ApiMapper、ApiExceptionHandler、OperationDescriptor、
V1__init.sql 均存在于 services/agent-network 或 docs/decisions。
```

## 已知问题

- 本单元为设计文档，未发现实现缺陷；Q1–Q5 已在 [technical-design.md](technical-design.md) §5 由所有者确认定稿。
- `listed=false` 直接按 `agentId` 查询仍返回 200 是 Q1 的明确决定，不是未修 bug；未来若产品要求不同语义，需要另行设计目标侧授权语义。
