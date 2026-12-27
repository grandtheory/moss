# 0042 · AgentInstance 是唯一网络节点；Gateway 是服务组件

- **状态**：已接受（2026-12-25，所有者确认；本版取代此前“抽象 Node + node_type + Node 级 WSS”的设计）
- **日期**：2026-12-25
- **相关**：[ADR 0041](0041-agent-network-service-boundary.md) · [ADR 0043](0043-registration-vs-online-lifecycle.md) · [ADR 0044](0044-network-routing-vs-endpoint-authorization.md) · [v42 技术设计](../versions/v42-agent-network-service/technical-design.md) · [v42 PRD](../versions/v42-agent-network-service/prd.md)

## 背景

v42 讨论中先后尝试过：

1. `Node + AgentInstance` 双顶点拓扑；
2. 把网络拓扑收敛为 `Node` 单层，`AgentInstance` 作为 Node 子资源；
3. 引入 `GATEWAY / RUNTIME_HOST / LOCAL_NODE` 三类 `node_type`，并把 Gateway 也建成 Node。

第 3 种设计引入了不必要的问题：

- `node_type` 是部署/环境属性，不是通用网络层语义；网络层不应该判断“这是 Node 还是 Runtime Host / Local Node”；
- Node 成为一个没有业务语义的抽象实体，还要维护 `node_credentials`、`node_connections`、`node_links` 等额外层；
- Gateway 是 Agent Network Service 的接入/路由组件，不是业务运行环境，把它当成拓扑 Node 会混淆控制面/数据面；
- 网络层的所有核心操作（发现、寻址、路由、命令、事件、审计）都是按 `agentId` 定向的，Node 不是协议主体。

运行环境可以是服务端进程、本地进程，也可以是同一 JVM/Host 内的多个独立 Runtime；这些差异属于部署/Adapter 细节，不应成为网络层的节点类型。因此网络层真正需要的第一类实体是 **AgentInstance**，而不是抽象的 Node。

## 决定

### 1. `AgentInstance` 是唯一网络拓扑节点

网络拓扑图的顶点只有 AgentInstance：

```text
AgentInstance（agentId 唯一）
  agentType?（可空 free text）
  runtimeRef? / metadata（不透明属性，由实例/Adapter 暴露）
  displayName
  protocolVersion / catalogVersion
  capabilitySummary
  listed (boolean，仅目录公开性)
  registeredAt / revokedAt
  metadata（不透明扩展 JSON）

注：health 是 API 读取时由 ConnectionHub 内存连接态派生的运行时值（ONLINE/OFFLINE），不是表列；心跳只更新内存。
```

- `agentId` 是路由、连接、命令、审计的主键；
- 本地/外部 Runtime、服务端 Runtime、同一 JVM 内的多个 Runtime，都是独立的 AgentInstance；
- 一个 JVM / 宿主机可以承载多个 AgentInstance；进程/宿主不是网络节点，也不合并 subject 身份；
- 一个 AgentInstance 有独立实例凭据、连接、数据目录和故障域；不把多个 subject 合并成一个 AgentInstance。

### 2. 去掉抽象 Node 与 `node_type`

不建立以下网络实体/表：

```text
network_nodes / network_node_links / node_connections / network_node_credentials
node_type = GATEWAY | RUNTIME_HOST | LOCAL_NODE
```

运行环境属性由 AgentInstance 自己/Adapter 作为不透明信息暴露：

```json
{
  "agentId": "agent-a",
  "runtimeRef": "host-1:runtime-7",
  "metadata": { "key": "value" }
}
```

网络层只存储/返回这些属性，不在核心分叉“Node vs Runtime Host vs Local Node”的逻辑。`agentType` 也是可空 free text，网络层不建类型枚举、不用它做授权。

### 3. Gateway 是接入基础设施/适配器，不是网络核心，也不是拓扑节点

- Gateway（`/ws/agent-gateway`）负责：实例 WSS 接入、实例凭据认证、连接注册/心跳、epoch/fencing、命令路由、事件转发；
- Gateway 是**接入基础设施/适配器**，不属于网络层核心（可独立部署/由部署基础设施提供）；网络核心通过 `AgentTransport`/连接注册端口对接；它不是 AgentInstance，不是网络拓扑顶点；
- 每个 AgentInstance 用自己的实例凭据建立一条出站 WSS，Gateway 在内存中维护 live session，在 PG 的 `agent_connections` 保存连接/epoch 状态；
- 未来 B 形态（同一 Host 连接复用多实例）可以作为传输优化实现，不改变 AgentInstance 作为网络节点的拓扑模型。

### 4. 拓扑边只表达 Agent 之间的逻辑关系

网络拓扑边：

| 边类型 | 来源 | 说明 |
|---|---|---|
| `PARENT_OF` | `agent_relations` | Agent 父子关系（有向） |
| `PEER` | `agent_relations` | Agent 对等关系（对称） |

- `agent_relations` 只是拓扑声明，不是权限；网络层不根据 `PARENT_OF`/`PEER` 授予调用权；
- `DELEGATES`、`GRANTS` 不是网络拓扑边；委托/授权属于目标 Agent 侧策略（见 [ADR 0044](0044-network-routing-vs-endpoint-authorization.md)）；
- `agent_connections` 是传输/在线状态，不是拓扑边；
- `GET /api/v1/topology` 返回 `listed=true` 的 AgentInstance 节点与两端均为 `listed=true` 的 `PARENT_OF`/`PEER` 边；`listed=false` 节点及边不出现在列表；无 per-subject 权限过滤。

### 5. owner/Grant/Delegation 不属于网络拓扑

- `agent_instances` 不保存 `owner_subject_id`、`visibility`；
- 网络层不建 `agent_grants` / `agent_delegations`；
- owner 是目标 Agent 自己的归属/策略信息；如果 Agent 需要公开，可以作为 `metadata` 暴露，但网络层不解释、不用于路由或匹配；
- 业务授权、委托、审批由目标 Agent/Adapter 处理；网络层只做连接认证与转发。

### 6. 保留每实例凭据与 v41 契约基线；v42 使用精简模型

- v41 的 `AgentInstance`、Directory、Transport、Command/Event 契约与测试保留为 v41 基线和回归资产，不装配进 v42 服务；
- v42 服务在 `network.service.*` 使用薄网络精简模型（无 owner/Grant/Delegation/visibility 字段），不复用 v41 的 `AgentInstance` 字段模型；v41 中涉及 v42 的 Grant/委托接入要求由 [ADR 0044](0044-network-routing-vs-endpoint-authorization.md) 显式取代；
- 实例凭据 `agent_instance_credentials`；不使用 node credentials；
- 注册与在线的分离见 [ADR 0043](0043-registration-vs-online-lifecycle.md)：注册是持久身份，Runtime 启动并连接/心跳后才是 ONLINE；激活 trigger 归 Agent 实例/宿主/调用方侧，不归网络层。

## 理由

- 网络层的协议、寻址、路由、审计全部以 `agentId` 为主键；用 AgentInstance 作节点最直接；
- 去掉 Node 抽象和 `node_type` 后，本地/服务器差异成为 Adapter/属性，不再是网络核心分支；
- Gateway 是服务组件而不是业务 Node，避免把控制面/数据面/运行环境混在一起建模；
- 一个 JVM 承载多个 Runtime 仍然可行，但每个 Runtime/AgentInstance 保持独立身份与安全边界；
- 保留 v41 每实例 WSS/凭据，v42 不需要额外的 Node 级凭据/连接表；
- 不带 owner/Grant/Delegation 让拓扑层保持通用、可被任何 Agent/Adapter 使用。

被否掉的方案：

- **抽象 Node + node_type**：把部署/环境属性写进网络层，增加 Node 级表/凭据/连接，概念复杂；
- **把 Gateway 当 Node**：Gateway 是服务入口，不是运行环境；
- **把 owner/Grant/Delegation 放网络拓扑**：把业务授权带进网络核心，网络层变成策略引擎；
- **一个 AgentInstance 下合并多个 subject 身份**：破坏实例级凭据/数据隔离/故障域，仍需内部再造 subject 绑定层。

## 后果

- v42 数据表去掉 `network_nodes` / `network_node_links` / `node_connections` / `network_node_credentials` / `agent_grants` / `agent_delegations`；
- 拓扑顶点 = `agent_instances`；边 = `agent_relations` 的 `PARENT_OF`/`PEER`；
- `agent_instances` 去掉 `owner_subject_id`/`visibility`/`health`/`last_heartbeat_at`，增加 `listed`（boolean）；`health` 由 `ConnectionHub` 派生，心跳不逐次写表；
- `agent_type` 允许为空 free text；
- `agent_connections` 回到 per-AgentInstance 连接；实例凭据用于 WSS 握手；
- Gateway 作为接入基础设施/适配器接入（v42 同进程部署在服务内 adapter 层），网络核心通过端口对接；无 Gateway Node；
- 拓扑图/技术设计/测试方案同步更新；v42 保持每 AgentInstance 一条出站 WSS + 实例凭据的 A 部署（定义见 v41 技术设计 §2 / `service-architecture.html`）；
- 后续如果需要基础设施/多节点调度，另建运维/调度模型，不回写网络核心。
