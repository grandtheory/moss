# v42 · Agent Network 独立服务与实例接入（P1b）· 测试方案

> 状态：已定稿（2026-12-25，随技术设计与 Gateway 契约定稿）。
>
> PRD：[prd.md](prd.md) · 技术设计：[technical-design.md](technical-design.md)
> 前置契约测试：[v41 测试方案](../v41-agent-network-foundation/test-plan.md)
> Gateway 接入协议：[gateway-protocol.md](gateway-protocol.md)

## 1. 验收映射

| 验收 | 用例 |
|---|---|
| A1 | T1 独立构建与架构边界、T3 独立启动（无 core） |
| A2 | T2 自有 schema/migration/重启/fail-fast |
| A3 | T4 实例 WSS 注册与心跳、T5 凭据拒绝/轮换/撤销、T6 命令/结果/事件转发、T14 服务端实例 Adapter、T23 Agent 间 WSS 发起命令与结果回传 |
| A4 | T7 幂等跨重启、T8 重连/epoch/fencing、T9 离线/超时/不自动重试、T10 SSE 游标/快照、T22 请求/回复不对等与聚合回复 |
| A5 | T14 服务端实例 Adapter、T15 本地/外部实例 Adapter、T16 实例数据边界 |
| A6 | T4 注册保活、T6 命令审计、T8 重连审计、T11 连接级认证与发送者绑定、T12 目标侧授权边界与 opaque headers、T21 Gateway 契约一致性 |
| A7 | T13 审批不归网络层 |
| A8 | T3 独立启动、T17 健康/就绪与独立部署配置 |
| A9 | T18 AgentInstance 拓扑、listed 与边类型 |
| A10 | T19 注册与在线分离、Runtime 生命周期 trigger |
| 回归/收口 | T20 core 回归与文档检查 |

## 2. 用例

### T1 · 独立构建与架构边界

- 前置：干净 v42 工作区，无 `core` 产物进入 `services/agent-network` 类路径。
- 步骤：运行 `mvn -B -f services/agent-network/pom.xml verify`；检查 ArchUnit 结果与依赖树。
- 期望：构建成功；`network.service.domain` / `network.service.application` 不依赖 `core`（`io.github.grandtheory.moss.{domain,application,adapter,portal,harness,arch}.*`）、`network.service.adapter.*`、`network.service.config.*`、DSH/Portal/harness；`network.service.adapter.postgres` 不引用 core PostgreSQL；ArchUnit 禁止依赖简单名含 `Grant`/`Delegation`/`Owner` 的业务授权类型；v42 网络 schema/契约没有 owner 字段；v41 harness 回归测试保持通过。

### T2 · 自有数据库管理

- 前置：Testcontainers PostgreSQL 16 空数据库；独立 database/role；不运行 core migration。
- 步骤：以 `AgentNetworkDatabase.open(settings)` 启动并迁移；检查 `agent_network` schema 表与 `flyway_schema_history`；关闭后再次启动；再执行损坏迁移（测试专用）验证 fail-fast。
- 期望：只创建四层表：`agent_instances`、`agent_relations`、`agent_instance_credentials`、`agent_gateways`、`agent_connections`、`agent_commands`、`agent_audit` 与 `agent_network.flyway_schema_history`；**不存在** `network_nodes` / `network_node_links` / `node_connections` / `network_node_credentials` / `agent_grants` / `agent_delegations` / `agent_events` / `agent_subscriptions` / `agent_outbox`；不存在 core 的业务表；重复启动不重复迁移；迁移失败抛错且连接池关闭；无 `CREATE DATABASE` 调用。

### T3 · 独立启动（不依赖 core）

- 前置：本地 JDK 25 + PostgreSQL/Testcontainers；不启动 `core/portal`；提供独立配置。
- 步骤：仅启动 `AgentNetworkApplication`；访问 `/actuator/health` 和就绪端点；检查启动日志与类路径。
- 期望：服务独立启动成功，健康/就绪为 UP；运行期间不需要 core 进程/类；关闭服务后数据库连接释放。

### T4 · AgentInstance WSS 注册与心跳

- 前置：服务已启动；管理面创建 AgentInstance 注册记录并颁发一次性实例凭据；测试当前 `health=OFFLINE`；Runtime 未启动；`listed=true`。
- 步骤：Runtime 用 `Authorization: Bearer <instanceToken>` 建立 `/ws/agent-gateway`；发送 `hello`；接收 `hello.ack`；发送心跳；查询目录/拓扑。
- 期望：`hello.ack` 返回 `connectionId`、`epoch=1`、心跳配置；`agent_connections` 有唯一 `CONNECTED` 行；API 派生 `health=ONLINE`；目录中可见（listed=true）；拓扑顶点是该 AgentInstance；`agentType` 可为空；`runtimeRef`/`metadata` 原样返回但不被网络层解释；连续心跳期间 `agent_instances`/`agent_connections` 无逐心跳变化（无 DB 写放大）。

### T5 · 实例凭据拒绝、轮换与撤销

- 前置：同 T4；额外创建错误、已撤销、以及过期的实例凭据（管理 API 拒绝过去时间的 `expiresAt`，过期凭据通过测试 fixture/DB 或短 TTL + 可控时钟构造）。
- 步骤：用错误/过期/已撤销 token 连接；轮换凭据后用旧凭据重连；撤销当前实例凭据后重连/发命令；同 JVM 第二个有效实例继续心跳/转发。
- 期望：无效/过期/撤销凭据握手失败（401/4401），不能注册/发送命令；有效新凭据可连接；撤销立即拒绝该实例后续握手/命令并关闭其连接；同一 JVM 的其他有效实例不受影响（连接与 agentId 独立）。

### T6 · 命令 / 结果 / 事件转发

- 前置：测试 AgentInstance 已通过 WSS 注册并 ONLINE；调用方发送通用 `operation` 与 `args`/`headers`（内容由目标 Adapter 定义）。
- 步骤：HTTP `POST /api/v1/agents/{agentId}/commands` 调用 `op.create`、`op.append`（名称由 Adapter 定义）；实例返回 `ack`/`result` 并发事件；订阅 SSE。
- 期望：HTTP 返回 ack + result（result 字段由 Adapter 定义）；`agent_commands` 只含路由元数据，不含 args/headers/正文；`source_ref` 来自认证连接；事件按 stream `sequence` 单调递增，SSE 收到相同事件；传输审计记录转发事实。

### T7 · 幂等与跨重启恢复

- 前置：T6 环境；调用方固定 `idempotencyKey`。
- 步骤：重复调用同一 key；跨不同 `source_ref`/operation 复用同 key；重启服务后使用已记录 key 再调用；检查实例 inbox 与 `agent_commands`。
- 期望：同 `source_ref`/`target_agent_id`/`idempotency_key` 返回既有命令元数据（`commandId/status/errorCode/resultRef/errorMessage`，`CommandOutcome` 含 `resultRef` 与 `errorMessage`；跨重启 `resultRef` 在元数据中，`result` 为空且 `errorMessage` 不重放）且 `duplicate=true`，不重复执行；进程内可回放内存中的首个 result（上限 10,000 条 LRU），跨重启只回放元数据（网络不存结果正文）；**不同 `source_ref` 属于独立幂等作用域，各自创建命令且结果不串**；同一 `source_ref` 下同 key 但不同请求指纹（operation/args/headers）返回 `E_CONFLICT`；重启后唯一约束仍生效；实例 inbox 去重作为第二道防线；网络不保存 args/headers。

### T8 · 实例重连、epoch 与 fencing

- 前置：AgentInstance 有活动连接 epoch=1；发起一个命令但暂不返回。
- 步骤：Runtime 断开后以同 `agentId` 重连；服务端替换连接；旧连接发送迟到 `ack`/`result`/`event`；查询命令状态、连接表与 API 派生 health。
- 期望：旧 `CONNECTED` 关闭（close code 4409）；新连接 epoch=2；旧 epoch 帧被拒绝且不写入结果；唯一 `CONNECTED` 约束保持；`agentId`/注册记录不变；重连后 Gateway 重发有效 `subscribe`（使用该订阅已推进的 `sinceSeq` 游标），实例 outbox 补传未送达事件；网络内存回放缓冲在窗口内按 `eventId` 去重（不持久化 ack 水位，网络重启后由实例 outbox 恢复；窗口外旧事件按契约返回 `E_CONFLICT`，不承诺幂等 ack）。

### T9 · 离线、超时、不自动启动与非幂等不重试

- 前置：AgentInstance 已注册但 Runtime 未启动（API 派生 `health=OFFLINE`）；准备幂等与非幂等操作；服务端未提供任何启动 Runtime 的 API。
- 步骤：HTTP 调用 OFFLINE 实例；确认服务端没有自动拉起日志/连接；模拟 Runtime 在线但结果超时；观察网络是否重发。
- 期望：OFFLINE 返回 `E_UNAVAILABLE`；超时/结果不明返回 `E_UNKNOWN`，命令 deadline 到期由周期清扫置 `UNKNOWN`，源 Agent 在线时以 `command.result`（`error:{code:"E_UNKNOWN",message}`、源当前 `connectionId/epoch`）通知、离线时丢弃通知；网络层不自动启动/唤醒 Runtime；非幂等命令不自动重试；调用方带同 `idempotencyKey` 重试时网络优先返回既有元数据（`duplicate=true`，`UNKNOWN` 不伪造成功），未落网络表的请求才进入实例 inbox 去重；命令元数据状态为 `UNKNOWN`/`FAILED`。

### T10 · SSE 游标、快照与事件重放

- 前置：已产生多条事件（sequence 1..N）；客户端带 `sinceSeq`/`Last-Event-ID`。
- 步骤：调用 snapshot、events；建立 SSE 并在中途断开重连；服务端向实例发送 `subscribe`/`unsubscribe`；检查 `event_ack`。
- 期望：v42 `snapshot`/`events` 读取 Gateway 进程内回放缓冲（每流最多 10,000 条，不落库，服务重启清空）：`latestEventSeq=N`；`sinceSeq=k` 只返回 `sequence>k`；SSE 断线重连从 `Last-Event-ID` 续传且不重复；每个 SSE 订阅独立保存游标，初始 `subscribe.sinceSeq` 使用已回放最大 sequence，重连后按该订阅游标重发；请求游标早于保留窗口时只回放窗口尾部，窗口外缺口不由事件流补齐；实例重连后服务端按新 epoch 重发有效 `subscribe`；断开时发送 `unsubscribe`；跨网络服务重启的事件恢复由实例 outbox + `subscribe(sinceSeq)` 负责；网络层不按业务权限过滤事件。

### T11 · 连接级认证与发送者绑定

- 前置：服务已启动；准备两个 AgentInstance 实例凭据（`agent-a`、`agent-b`）；准备无效/过期/撤销凭据；准备入口调用方认证配置。
- 步骤：分别用有效凭据建立 WSS；用伪造的 `sourceAgentId`/`sourceRef`/`fromAgentId` 字段发送命令；用无效/撤销凭据连接；验证 `agent-a` 连接冒充 `agent-b`；验证同 JVM 两个 Runtime 独立连接；验证入口 token 无效时不降级匿名。
- 期望：连接绑定各自 `agentId`；顶层 `sourceAgentId`/`sourceRef` 由网络连接或认证入口决定，body 顶层自报的 `fromAgentId`/`sourceRef`/`sourceAgentId` 被忽略；`headers` 原样透传但为不可信 opaque 输入，目标不得据其判断来源；无效/撤销凭据握手失败；两个实例连接/epoch 独立；入口无效 token 被拒绝且不降级匿名；网络层不检查 owner/Grant/委托。

### T12 · 目标侧授权边界与 opaque headers

- 前置：目标 AgentInstance 具备自己的策略（例如 owner-only 或 public）；准备包含调用方 token、context、delegation、owner 声明的 opaque `headers`。
- 步骤：调用方通过网络发送命令；检查网络表/日志中是否保存 headers/args；目标 Agent 对授权/未授权调用分别返回接受/拒绝；验证网络层不会因 owner/Grant 匹配允许或拒绝请求；公开 Agent 接受所有认证调用（或部署允许的匿名调用）；非公开 Agent 由目标自行拒绝。
- 期望：网络层只转发 headers/args，不持久化、不解释、不验证业务授权；网络层不保存 owner/Grant/Delegation 表；目标 Agent 能按自己的策略接受/拒绝（`listed` 仅目录公开性，不等同目标侧 public 策略）；目标拒绝以 result/error 原样回传（缺失 `code` 按 `E_REJECTED` 记失败，`message` 透传），网络审计只记录传输/转发；公开策略 Agent 不需要网络层 owner 匹配；owner 作为 `metadata` 仅原样展示。

### T13 · 审批不归网络层

- 前置：检查 v42 schema、WSS 帧、HTTP API 与领域模型。
- 步骤：搜索/检查 `requiresConfirmation`、审批表/审批状态；通过普通 operation/event 模拟审批请求。
- 期望：网络核心无 `requiresConfirmation`、无审批表/审批状态机；审批请求作为普通 command/event 传输并可传输审计；目标 Agent/调用方自行处理确认。

### T14 · 服务端实例 Adapter（Host JVM 多 Runtime）

- 前置：配置 Host JVM；创建 2 个注册实例（`subject:a` / `subject:b`）及实例凭据、独立数据目录；各有独立目标侧策略。
- 步骤：启动实例 Host；分别启动/激活两个 Runtime；各自用实例凭据建立 WSS 并 hello；验证目录/拓扑；通过 HTTP 调用 Adapter 定义的 operation（如 `op.list`/`op.create`/`op.append`/`op.rename`/`op.cancel`）；检查各自数据目录和网络表；停止其中一个 Runtime。
- 期望：同一 Host/JVM 下两个独立 AgentInstance（不同 agentId/凭据/数据目录/连接）；均 ONLINE 后可见（listed=true）；操作返回/事件符合 WSS/OperationCatalog 契约；正文只存各自实例数据目录；网络 `agent_commands`/`agent_audit` 不存正文/headers；停止其中一个后仅该实例 `OFFLINE`，另一个仍 ONLINE；重启 Runtime 后同一 agentId 恢复；两个实例的业务授权互不影响。

### T15 · 本地/外部实例 Adapter 接入

- 前置：本地/外部环境具备出站 WSS 能力（可复用现有节点资产作为 Adapter）；服务端可达；本地 AgentInstance 注册记录与实例凭据已颁发。
- 步骤：启动本地 Runtime；用本地实例凭据连接 `/ws/agent-gateway`、hello/心跳；从调用方 API 调用并订阅事件；断网/重启后重连；检查本地数据目录。
- 期望：本地 AgentInstance 在 `listed=true` 时出现在目录/拓扑，`listed=false` 不出现在列表/边中、仅可按已知 `agentId` 查询；调用/事件与服务器实例同一契约；Runtime 断线后重连、epoch/fencing、事件续传正确；本地数据不离开本机，网络不持久化正文/headers。
- 说明：若本地外部环境不可用，本项按环境实情记「未执行」，不冒充通过。

### T16 · 实例数据边界与重连对账

- 前置：实例侧有本地数据文件和 durable outbox；网络连接可中断。
- 步骤：断网期间在本地产生事件；恢复连接后重放；检查网络表与本地文件。
- 期望：实例正文只在实例侧；网络按 eventId/sequence 转发，窗口内重复 `eventId` 幂等 `event_ack`，窗口外旧事件/不递增 sequence 返回 `E_CONFLICT`（不 ack 为新事件）；无离线队列/调度器副作用；网络不存业务授权结论。

### T17 · 独立部署配置与健康检查

- 前置：构建服务运行包；部署与私有配置提供 database/role/连接；不启动 core。
- 步骤：按部署说明启动独立服务；检查健康/就绪、日志、数据库迁移；独立重启/回滚。
- 期望：服务无需 core 进程即可启动；健康/就绪端点正确；数据库迁移成功；配置缺失/迁移失败 fail fast；部署说明不包含密钥；实际预发/生产部署按所有者指令后执行。

### T18 · AgentInstance 拓扑、listed 与边类型

- 前置：服务已迁移 `agent_instances`、`agent_relations`；注册 `listed=true` 实例与 `listed=false` 实例；部分 `agent_type` 为空、部分有值；创建 `PARENT_OF` / `PEER` 关系；不存在 `agent_grants`/`agent_delegations` 表。
- 步骤：检查 schema；查询目录/拓扑与直接按 agentId 查询；按 `agentType`、派生 `health` 过滤；查询 `/agents/{agentId}/relations`；撤销 relation；中断/恢复实例连接；检查无 owner/visibility/Grant/Delegation/health/last_heartbeat_at 字段。
- 期望：schema 仅四层表；`agent_instances` 无 `owner_subject_id`/`visibility`/`health`/`last_heartbeat_at`/Grant 字段；`listed` 为 boolean；`agent_type` 可为空；`GET /topology` 只返回 `listed=true` 节点及两端 `listed=true` 的 PARENT_OF/PEER 边，`listed=false` 不出现；无 DELEGATES/GRANTS 边、无 Node/Gateway 顶点；无 per-subject 可见性过滤；`runtimeRef`/`metadata` 原样返回但不参与网络判断；重连后派生 health/epoch 更新；撤销 relation 后边消失；直接按已知 agentId 查询 `listed=false` 可返回描述（网络层不做授权）。

### T19 · 注册与在线分离、Runtime 生命周期 trigger

- 前置：管理面注册 AgentInstance（无 Runtime 启动）；模拟实例宿主生命周期：访问/任务触发启动、空闲回收/进程退出触发停止；同一 Host/JVM 准备两个 subject Runtime。
- 步骤：检查注册后目录/拓扑派生 `health=OFFLINE` 与调用结果；触发 Runtime 启动并连接 hello；观察派生 ONLINE；发送心跳验证 DB 无逐次写；触发 stop/空闲回收/进程退出/心跳超时；观察派生 OFFLINE；重新启动；对比撤销（`revokedAt`）与离线。
- 期望：注册后即可被查询（按 listed），调用 OFFLINE 返回 `E_UNAVAILABLE`；只有 Runtime 侧触发启动且 WSS hello 后派生 ONLINE；心跳仅内存，不写 `agent_instances`/`agent_connections`；stop/回收/退出/超时后派生 OFFLINE 并更新 `agent_connections` 一次，注册记录/agentId/凭据保留；网络层无启动/唤醒 Runtime API 或隐式动作；重启后同 agentId 恢复，连接 epoch 递增；`revokedAt` 永久拒绝并区别于 OFFLINE；同 Host/JVM 两个实例启停互不影响。

### T20 · core 回归与文档检查

- 前置：v42 分支代码完成。
- 步骤：运行 `mvn -B -f core/pom.xml verify`；`python3 scripts/check_docs.py`；检查 `git status` 无生成物入库。
- 期望：core 测试全绿；文档链接检查通过；`core` 代码与 migration 未被 v42 修改；无 `target/` 入库。

### T21 · Gateway 接入协议契约一致性

- 前置：按 `gateway-protocol.md` 实现 Gateway 适配器（或 Fake Gateway/Core）；准备有效/无效实例凭据、两个 AgentInstance、以及可控心跳时钟。
- 步骤：执行 Gateway 契约测试：握手认证、hello 绑定/epoch 分配、重连替换与旧 epoch fencing、心跳不写表与超时关闭、command/ack/result/event 顺序、opaque headers/delegation 透传、错误映射、Gateway 重启清理残留连接、draining、超限/背压；用 Fake Core 验证 Gateway 契约，用 Fake Gateway 验证网络核心端口。
- 期望：所有契约用例通过；Gateway 不解析业务语义、不写 owner/Grant/Delegation；连接生命周期由 `ConnectionRegistry` 原子 open/close；心跳不产生 DB 写；旧 epoch 帧被拒；传输审计覆盖连接/断开、旧 epoch 协议错误、Gateway 状态/注册；端口语义与 `gateway-protocol.md` 一致。

### T22 · 请求/回复不对等与聚合回复

- 前置：T6 环境；准备同一来源/目标的多条 command 共享 `correlationId`，以及不提供 `correlationId`/`idempotencyKey` 的命令；目标 Adapter 支持聚合结果。
- 步骤：发送 cmd-1、cmd-2（追加/修改）共享 `correlationId`；目标先逐条 `ack`，等待后统一返回 `result`（`commandIds=[cmd-1,cmd-2]`、`resultId`、`correlationId`）；发送一条 command 产生多条 event；发送空 `correlationId`/`idempotencyKey` 的命令；发送引用未路由/非本连接 command 的聚合 result；重复/迟到 result。
- 期望：`agent_commands` 每条 command 一行；`correlation_id`/`idempotency_key` 可为空；共享 correlation 的命令保持独立行，目标聚合后一条 result 原子更新所有被引用 command 状态并共享 `result_ref`；一条 command 的多条事件可转发且不强制终态；未路由/其他连接的 command 引用被拒；重复/迟到结果不覆盖终态；缺省 correlation 仍可按 commandId 对应；未提供 idempotencyKey 不做跨请求去重；网络层不解释合并/修改/取消语义。

### T23 · Agent 间 WSS 发起命令与结果回传

- 前置：Agent A 与 Agent B 均已用实例凭据建立 WSS；两者在线；B 的 Adapter 支持返回 ack/result。
- 步骤：A 通过自身 WSS 发送 `command.request`（targetAgentId=B、operation/args/headers）；Gateway/网络核心绑定 `sourceAgentId` 并返回 `command.accepted`；B 收到 `command` 并返回 `ack`/`result`；检查 A 收到 `command.result`；检查 `agent_commands.source_agent_id`；模拟 A 离线后 B 返回结果；再通过外部 HTTP API 发起同一命令。
- 期望：`command.request` 只能由已认证 Agent 连接发起；A 的 `sourceAgentId`/`sourceRef` 由连接绑定，不能伪造；网络创建 command 并路由到 B；B 的 result 更新命令状态，并在 A 在线时以 `command.result` 回传；A 离线时结果不丢失命令元数据（但不持久化正文），可由调用方查询元数据/重试；HTTP 路径仍返回 CommandOutcome/SSE；Gateway/网络不解释业务 payload。

## 3. 环境与数据

- JDK 25、Maven 3.9+；本机 Docker 可用于 Testcontainers PostgreSQL 16（已确认 `docker info` 可用）。
- 测试数据库：Testcontainers `postgres:16` 临时容器；每个测试类独立数据库/清理 schema；不使用生产或共享 RDS 数据。
- 测试数据：`subject:a` / `subject:b`、本地/服务端 Runtime；测试结束关闭容器/清理实例数据目录。
- 服务启动配置示例（值由环境提供，不入库）：

```bash
MOSS_AGENT_NETWORK_DB_URL=jdbc:postgresql://localhost:5432/moss_agent_network
MOSS_AGENT_NETWORK_DB_USER=...
MOSS_AGENT_NETWORK_DB_PASSWORD=...
MOSS_AGENT_NETWORK_PORT=8090
MOSS_AGENT_NETWORK_ADMIN_TOKEN=...          # 管理面必需；为空时 admin API 401
MOSS_AGENT_NETWORK_GATEWAY_ID=gateway-local # 默认 gateway-local
# 入口调用方认证：默认拒绝匿名；需要公开调用时显式设 allow-anonymous-callers=true
# 或通过 application.yml 配置 moss.agent-network.caller-tokens.<token>=<sourceRef>
# 完整配置说明见 deployment.md
```

## 4. 执行命令

```bash
# 仓库根
mvn -B -f services/agent-network/pom.xml verify
mvn -B -f core/pom.xml verify
python3 scripts/check_docs.py
```

## 5. 结果

实现与本地验证（2026-12-25，JDK 25 / Maven 3.9.16 / Testcontainers `postgres:16`）：

```text
mvn -B -f services/agent-network/pom.xml verify  → BUILD SUCCESS
```

已落地并执行的测试类（本地）：

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 独立构建与架构边界 | 通过 | `AgentNetworkArchitectureTest`（v41 harness + v42 `service` 包），无 core 依赖 |
| T2 自有数据库管理 | 部分通过 | `AgentNetworkDatabaseTest`：迁移/表集合/重复启动幂等/无禁止表；损坏迁移 fail-fast 未单独写入测试 |
| T3 独立启动 | 通过（本地） | `AgentNetworkIntegrationTest.healthAdminAuthAndInvalidCallerToken`；本地独立进程验收：打包 jar 直接启动、独立 PostgreSQL 16 数据库/角色、健康/就绪 UP、无 core 进程（见 §5.1） |
| T4 WSS 注册与心跳 | 通过 | `AgentNetworkIntegrationTest.wssRegistrationHeartbeatDerivedHealthAndDisconnect` |
| T5 凭据拒绝/轮换/撤销 | 部分通过 | 集成测试覆盖无效/撤销凭据、未知 token 401、`rotate` 签发新凭据/撤销旧凭据/关闭旧会话（`rotatingCredentialIssuesNewAndRevokesOldAndClosesSession`）与过去 `expiresAt` 拒绝；API 支持可选 `expiresAt` 与 DB `markUsed` 条件校验，未单独集成测试未来时间到期握手 |
| T6 命令/结果/事件转发 | 通过 | `AgentNetworkIntegrationTest.httpCommandAckResultEventAndIdempotency`（含 `COMMAND_ROUTE/ACK/RESULT` 审计断言）、`sseReplaysBufferedEventsAndForwardsLiveEvents` |
| T7 幂等与跨重启 | 部分通过 | `CommandServiceTest.idempotency*`、`duplicateLateResult*`、`AgentNetworkDatabaseTest` 唯一约束；未做真实进程重启测试，跨重启仅承诺元数据回放 |
| T8 重连/epoch/fencing | 部分通过（网络侧） | `AgentNetworkIntegrationTest.reconnectIncrementsEpochAndRejectsStaleFrames`（含 `DISCONNECT/SUPERSEDED` 审计）、SSE 重连重发 subscribe；`InMemoryEventStoreTest` 覆盖窗口内重复 eventId 幂等与窗口外 `E_CONFLICT`；实例 outbox 补传留待 T14–T17 |
| T9 离线/超时/不自动重试 | 通过 | `AgentNetworkIntegrationTest.offlineUnavailable...`、`CommandServiceTest.waitTimeoutMarksCommandUnknown`、`sweepExpiredMarksAsyncCommandUnknownAndNotifiesSource`、`commandTerminalBeforeRoutingIsNotDispatched`；心跳超时后 `ConnectionHubTest` 立即从路由/fencing 过滤 |
| T10 SSE 游标/快照 | 部分通过（进程内） | `AgentNetworkIntegrationTest.httpCommandAckResultEventAndIdempotency`、`sseReplaysBufferedEventsAndForwardsLiveEvents`（回放/实时推进游标，重连重发 subscribe 的 `sinceSeq=1/2`）、`sseLastEventIdHeaderOverridesStaleSinceSeqQuery`（`cursor=max(sinceSeq,Last-Event-ID)`）；客户端断开 `unsubscribe` 断言未单独覆盖；网络重启后清空由实例 outbox 负责 |
| T11 连接级认证/发送者绑定 | 部分通过 | 集成测试 `agentOriginatedCommandBindsSenderAndReturnsResultToSource`（顶层伪造字段忽略、`headers` opaque 透传、`COMMAND_*` 审计）、`helloWithMismatchedAgentIdAndUnknownCredentialAreRejected`、`wssRegistrationHeartbeatDerivedHealthAndDisconnect`（`CONNECT`/`DISCONNECT` 审计）、`reconnectIncrementsEpochAndRejectsStaleFrames`（`SUPERSEDED`/`PROTOCOL_ERROR` 审计）、`gatewayOfflineClosesSessionsWithRetryableCodeAndAllowsReconnect`（`GATEWAY_STATUS` 审计）、`httpCommandAckResultEventAndIdempotency`、`HttpCallerAuthenticatorTest` |
| T12 目标侧授权边界 | 部分通过 | `CommandService`/集成测试验证 headers 透传、错误透传；目标侧策略实现不在本仓本版 |
| T13 审批不归网络层 | 通过 | schema/领域/帧无审批表或 `requiresConfirmation`；无审批状态机 |
| T14–T16 实例 Adapter/数据边界 | 未执行 | 参考实例 Adapter 与真实数据目录/outbox 未实现；本地验收用脚本客户端覆盖了多 Agent WSS/命令/事件协议链路（§5.1），不等同 Adapter 验收 |
| T17 独立部署配置与健康检查 | 部分通过（本地） | 本地独立进程验收 17/17：独立 PostgreSQL 16 数据库/角色、打包 jar 启动、健康/就绪、配置与鉴权、重启清理（§5.1）；预发/生产部署与迁移失败 fail-fast 未执行 |
| T18 拓扑/listed/边类型 | 通过 | `AgentNetworkIntegrationTest.topologyFiltersListedNodesAndRelations`、`AgentNetworkDatabaseTest` |
| T19 注册与在线分离 | 通过 | `wssRegistrationHeartbeat...`、`heartbeatTimeoutClosesConnectionAndDerivesOffline`、`AgentNetworkDatabaseTest.connectionOpen...` |
| T20 core 回归与文档检查 | 通过 | `mvn -B -f core/pom.xml verify` BUILD SUCCESS（Reactor 全绿）；`python3 scripts/check_docs.py` 退出 0（文档链接检查通过）；v42 `mvn verify` 68 tests 通过；本地独立进程验收 17/17 通过（§5.1） |
| T21 Gateway 契约一致性 | 部分通过 | 集成测试覆盖握手/hello/重连/fencing（含旧连接 `DISCONNECT/SUPERSEDED` 与 `PROTOCOL_ERROR` 审计）、心跳超时、帧、事件、订阅、DRAINING 下 hello 返回可重试 `E_UNAVAILABLE` 并可重试、`OFFLINE` 以 `1013` 关闭并可重连（含 `GATEWAY_STATUS` 审计）、`/help` 缺失 `operations` 返回 `E_VALIDATION`；本地独立进程验收 17/17 覆盖契约主链路（§5.1）；Fake Core/Fake Gateway 独立契约套件、限流与过载尚未实现 |
| T22 聚合回复/不对等 | 通过 | `AgentNetworkIntegrationTest.aggregateResultOverWssUpdatesAllCommands`、`CommandServiceTest.aggregateResult*`、`invalidReference`、终态不可覆盖 |
| T23 Agent 间 WSS 发起/结果回传 | 通过 | `AgentNetworkIntegrationTest.agentOriginatedCommandBindsSenderAndReturnsResultToSource`、`agentOriginatedResultIsStoredWhenSourceGoesOffline`；附带 `helpQueriesInstanceCatalogAndErrorWithoutCodeFails` 覆盖 catalog/help 与错误兜底 |

## 5.1 本地独立部署验收（2026-12-25）

环境：Colima Docker 独立 PostgreSQL 16 容器（新建数据库 `moss_agent_network_clean`，独立角色 `moss_network`），直接运行打包产物 `services/agent-network/target/moss-agent-network-0.1.0-SNAPSHOT.jar`（独立 Java 进程，端口 18090，无 `core`/Portal/DSH 进程）；Node 自动化客户端使用 HTTP fetch、SSE 与带 `Authorization` 的自定义 WSS 客户端模拟多个 AgentInstance，并直接用 psql 校验数据库事实。验收脚本为一次性本地工具（未加入仓库）。

结果：**17 passed, 0 failed**（清空新建独立数据库后重跑同样 17/17）。

覆盖功能点：

| # | 验收点 | 结果 |
|---|---|---|
| 1 | 独立进程启动、`/actuator/health` 与 readiness、数据库可用 | 通过 |
| 2 | 管理面鉴权（无 token 401）、Gateway 自注册、7 张 schema 表与禁止表检查、`GATEWAY_REGISTER` 审计 | 通过 |
| 3 | 调用方 token：无效/匿名 401、配置 token 映射 `caller-local` | 通过 |
| 4 | 管理面注册实例、颁发凭据、过去 `expiresAt` 拒绝、注册即 OFFLINE | 通过 |
| 5 | 未知凭据 401、`hello.agentId` 错配 `E_UNAUTHORIZED` + 4401 | 通过 |
| 6 | 多实例 WSS hello/epoch/心跳配置、`health=ONLINE`、心跳仅内存（DB `updated_at` 不变） | 通过 |
| 7 | `listed` 过滤、直接按 agentId 查询、PARENT_OF/PEER 拓扑边与未列出节点过滤、撤销关系 | 通过 |
| 8 | HTTP 命令 → WSS `command`/`ack`/`result` → HTTP SUCCEEDED；opaque headers 不落库；幂等重放、冲突 `E_CONFLICT`、迟到结果不覆盖终态 | 通过 |
| 9 | 聚合 `result.commandIds[]` 原子更新；`error.message` 缺 code 兜底 `E_REJECTED`；非法聚合引用 `E_CONFLICT` 不部分更新 | 通过 |
| 10 | 离线目标 `E_UNAVAILABLE`（503）；deadline 超时 `E_UNKNOWN`（504）并清扫为 `UNKNOWN` | 通过 |
| 11 | A2A `command.request` 来源绑定、伪造顶层字段忽略、headers opaque 透传、`command.result` 回传源 Agent | 通过 |
| 12 | 事件 `event_ack`、重复 eventId 幂等、非递增 sequence `E_CONFLICT`、events/snapshot 游标、SSE 回放/实时/`Last-Event-ID` 优先级、断开 unsubscribe | 通过 |
| 13 | `/help` catalog 请求应答与缺失 `operations` 返回 `E_VALIDATION` | 通过 |
| 14 | 重连 epoch 递增、旧连接 4409、旧 epoch 帧 `E_CONFLICT`、`DISCONNECT/SUPERSEDED` 审计 | 通过 |
| 15 | 撤销未使用凭据不影响在线会话；rotate 签发新凭据/撤销旧凭据/关闭旧会话 4401；实例撤销关闭会话并拒绝重连/调用 | 通过 |
| 16 | Gateway `DRAINING` 下 hello 返回可重试 `E_UNAVAILABLE` 并可在恢复 `ACTIVE` 后重试；`OFFLINE` 以 1013 关闭现有会话；`GATEWAY_STATUS` 审计 | 通过 |
| 17 | 服务进程被强杀后重启：残留连接清理为 `CLOSED/GATEWAY_RESTART`、health OFFLINE、重连 epoch 递增、`GATEWAY_REGISTER` 审计累计 | 通过 |

## 6. 已知问题

- 并发 `hello` 替换旧连接后，若激活后复核失败（凭据/实例撤销或 Gateway 状态变化），新会话按契约关闭，但旧的活跃连接已被 `ConnectionRegistry.open` 的原子替换关闭；后续如需保留旧连接需引入两阶段激活。
- 重连替换记录旧连接 `DISCONNECT/SUPERSEDED` 与新连接 `CONNECT`；Gateway `OFFLINE`/重启批量清理不逐条写 `DISCONNECT`，以 `GATEWAY_STATUS`/`GATEWAY_REGISTER` 汇总审计记录。
- Gateway 状态更新与连接行状态/内存会话更新分两步（非同一数据库事务）；重启清理与重连可自愈。
- 事件回放缓冲按 stream 驻留进程内存（每流 payload 与 eventId 去重窗口共用 10,000 条上限，v42 无窗口大小配置键），长期运行不活跃流的缓冲不会自动清理；SSE 请求游标早于保留窗口时窗口外缺口不由事件流补齐，需实例/客户端通过自身业务通道或重建流程处理。
- v42 事件分发在 stream 锁内同步调用 SSE listener（`InMemoryEventStore.append/subscribe`）；慢 SSE 客户端可能阻塞同 stream 的事件 `event_ack` 与心跳处理，后续需异步 dispatcher/有界背压队列。
- v42 `GatewaySession.send` 同步写 WebSocket 且无写超时；极端慢目标可能长时间占用命令锁与 HTTP worker，后续需发送超时/异步发送队列。
