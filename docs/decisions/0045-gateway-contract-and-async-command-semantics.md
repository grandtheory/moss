# 0045 · Gateway 接入契约与异步命令语义

- **状态**：已接受（2026-12-25，所有者确认）
- **日期**：2026-12-25
- **相关**：[ADR 0042](0042-agent-network-topology-model.md) · [ADR 0043](0043-registration-vs-online-lifecycle.md) · [ADR 0044](0044-network-routing-vs-endpoint-authorization.md) · [Gateway 接入协议](../versions/v42-agent-network-service/gateway-protocol.md) · [v42 技术设计](../versions/v42-agent-network-service/technical-design.md)

## 背景

薄网络边界确定后，需要把 Gateway 的接入方式、Agent 间命令发起路径、请求/回复关系以及相关事实表固定下来，避免 Gateway 各自实现不同语义，也避免把业务语义带入网络层。

## 决定

### 1. Gateway 是接入基础设施/适配器，不是网络核心

- Gateway 负责 WSS 接入、实例凭据认证、连接/心跳/epoch/fencing、会话转发；
- Gateway 通过独立契约接入网络核心，不把 WSS 会话逻辑写入 network core domain/application；
- Gateway 不是拓扑节点，不进入 `agent_instances` / `agent_relations`；
- 基础设施注册表 `agent_gateways` 记录 `gateway_id`、协议版本、endpoint、capabilities、状态和生命周期；它是运维/路由注册表，不是拓扑实体。

### 2. Agent ↔ Gateway 的 WSS v1 契约

- 连接认证：实例凭据绑定 `agentId`；
- `hello`/`hello.ack`、`heartbeat`/`heartbeat.ack`；
- 命令路径：
  - Agent 发起：`command.request`（Agent → Gateway）→ `command.accepted`；
  - 目标投递：`command`（Gateway → Agent）→ `ack` / `result`；
  - 源 Agent 回传：`command.result`（Gateway → 源 Agent）；外部调用方走 REST/SSE；
- 事件：`event` / `event_ack` / `subscribe` / `unsubscribe`；
- 连接帧绑定 `connectionId + epoch`；重连递增 epoch，旧 epoch 被 fencing 拒绝；
- 心跳只更新内存，不写数据库；在线状态由活跃连接/心跳派生；
- `operation`/`args`/`headers`/payload 对 Gateway 不透明；`operation` 是必填的 opaque 分发键，由目标 Agent/Adapter 解释。

### 3. 请求与回复不 1:1

- 一条 command 可以有 0/1/多条事件，最终 result 可选；
- 多条 command 可共享可选 `correlationId`，目标 Agent 自行决定合并/追加/修改/取消；
- `result` 支持 `commandId`（单条）和 `commandIds[]`（聚合），并可带 `resultId`；
- 网络核心在一个本地事务中更新被引用 command 的状态，校验引用命令已路由到该目标/连接；终态不可覆盖；
- `ACKED` 只表示收到/接受，不要求立即有结果；
- `correlationId`、`idempotencyKey` 可选；不提供时分别不分组、不做跨请求去重；
- 网络层不解释合并、追加、修改、取消等业务语义。

### 4. 命令路由元数据

`agent_commands` 一条逻辑 command 一行，字段收敛为：

```text
command_id PK
correlation_id?
idempotency_key?
source_ref
source_agent_id?
target_agent_id
operation
request_hash?
status (ACCEPTED|ROUTED|ACKED|SUCCEEDED|FAILED|UNKNOWN)
error_code? / result_ref?
attempts
connection_id? / epoch?
created_at / routed_at? / acked_at? / completed_at? / deadline_at?
```

- `source_agent_id` 仅用于把结果回传给源 Agent，不参与授权；
- 不存 args/headers/结果正文/事件正文；
- 幂等唯一约束只在 `idempotency_key` 非空时生效。

## 后果

- 新增 `gateway-protocol.md` 作为 Gateway 接入契约单一事实源；
- 技术设计与测试方案同步 `command.request` / `command.result`、聚合 `result.commandIds[]`、可选 correlation/idempotency 和 T21–T23 契约测试；
- `agent_gateways` 加入网络 schema 的接入基础设施注册表；v42 单 Gateway 可配置初始化；
- Gateway、网络核心、目标 Agent 的职责进一步固定：Gateway 不解析业务，网络核心只做路由/元数据/审计，目标 Agent 处理业务授权与执行。
