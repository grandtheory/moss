# 0043 · 注册与在线分离：Runtime 生命周期归 Agent 实例/宿主侧

- **状态**：已接受（2026-12-25，所有者确认）
- **日期**：2026-12-25
- **相关**：[ADR 0042](0042-agent-network-topology-model.md) · [ADR 0044](0044-network-routing-vs-endpoint-authorization.md) · [v42 技术设计](../versions/v42-agent-network-service/technical-design.md) · [v42 PRD](../versions/v42-agent-network-service/prd.md)

## 背景

Agent 实例的 Runtime 通常不是永久常驻的：

- Runtime 可以由实例宿主/调用方侧按访问或任务需求懒启动、复用；
- Runtime 会被空闲回收、显式停止；宿主进程退出或服务关闭也会销毁 Runtime；
- 一个宿主进程可以承载多个 Runtime/AgentInstance，但每个 Runtime 独立身份、独立生命周期。

如果“注册”等于“在线”，那么 Runtime 被销毁后 Directory 会显示错误的在线状态，或者在重新启动前一直保留陈旧在线；如果让网络层根据发现 offline 自动拉起 Runtime，则会把实例生命周期/资源调度带进网络核心。

## 决定

### 1. 注册是持久身份，在线是运行时观测

- **注册（Registered）**：AgentInstance 已进入 Directory，有稳定 `agentId`、可空 `agentType`、capability 摘要、`listed` 和实例凭据；
  - 注册记录和凭据持久存在；
  - Runtime 未启动时 API 派生 `health = OFFLINE`，但 AgentInstance 仍可被管理员查询；`listed=true` 出现在公开目录，`listed=false` 只可按 agentId 直接查询。
- **在线（Online）**：某个 AgentInstance 对应的 Runtime 当前已启动、完成认证/hello、并保持心跳；
  - Runtime 启动并连接成功后，`ConnectionHub` 记录在线连接，API 派生 `health=ONLINE`；
  - Runtime 停止/空闲回收/进程退出/连接断开/心跳超时后，`ConnectionHub` 移除连接，API 派生 `health=OFFLINE`；
  - `health` 不是 `agent_instances` 的持久列；心跳只更新内存，不逐次写表；
  - `agentId` 不变，重新启动复用同一注册身份；连接 `epoch` 递增；
  - `revokedAt` 是永久撤销，与临时 `OFFLINE` 不同。

### 2. Runtime 激活 trigger 归 Agent 实例/宿主/调用方侧

- 谁拉起/销毁 Runtime 不由网络层决定：
  - 实例宿主/调用方侧：按访问、任务或部署策略启动 Runtime；
  - 空闲回收、显式停止、宿主进程退出：停止 Runtime；
  - 本地/外部环境：由该环境自身的 Runtime 管理逻辑启动/停止；
- 网络层只提供：
  - 注册/凭据管理（管理面或 bootstrap）；
  - 接受实例认证连接/hello/心跳；
  - 维护 `ConnectionHub` 内存中的在线连接与 `lastHeartbeatAt`、connection epoch；
  - 仅在连接/重连/断开/超时时写 `agent_connections`，不按心跳写表；
  - 传输审计与目录公开性（`listed`）；不做业务授权。
- 网络层**不**自动启动、唤醒、重启 Runtime；对 OFFLINE 实例的调用 fail closed 返回 `E_UNAVAILABLE`，不自动重试非幂等命令。
- 未来如果需要控制面“启动 Runtime”，应作为调用方侧/业务侧显式操作（例如业务 command/运维动作），不是网络核心状态机或隐式行为。

### 3. 一个 JVM / Host 可承载多个 AgentInstance，但身份不合并

- 多个 Runtime / AgentInstance 可以跑在同一个 JVM、Host 或机器上；
- 每个 Runtime 有独立 `agentId`、实例凭据、数据目录、连接和传输审计；
- 同一 JVM 内多个 Runtime 分别连接网络、分别维护心跳/epoch；一个 Runtime 停止只影响自己的在线状态；
- 不把整个 JVM/总进程作为一个多身份的 AgentInstance；否则会破坏实例级凭据/数据隔离/故障域（见 [ADR 0042](0042-agent-network-topology-model.md)）。
- 安全边界不因同 JVM 改变：实例文件/工具执行仍遵守部署环境的 OS 身份与私有目录隔离；网络身份共享进程不等于共享 OS 身份。

### 4. 状态与数据字段

`agent_instances` 持久字段：

```text
registered_at        // 注册时间；有记录 = Registered
revoked_at           // 永久撤销；与 OFFLINE 不同
```

在线状态由内存 `ConnectionHub` 派生：

```text
agent_id / connection_id / epoch / connected_at / lastHeartbeatAt(内存)
```

`agent_connections` 记录连接生命周期（不记录心跳）：

```text
agent_id / connection_id / epoch / state(CONNECTED|DRAINING|CLOSED) /
connected_at / disconnected_at / close_reason
```

状态转移：

```text
register/provision：Registered（API 派生 OFFLINE）
runtime trigger + WSS 认证 + hello：ConnectionHub 标记 ONLINE
heartbeat：只更新内存 lastHeartbeatAt，不写数据库
runtime stop / idle reap / process exit / heartbeat timeout：ConnectionHub 移除 + agent_connections CLOSED（注册保留，API 派生 OFFLINE）
gateway restart：ConnectionHub 清空，残留 CONNECTED 行置 CLOSED；重连前全部 OFFLINE
revoke：revoked_at 非空（永久拒绝连接/调用；不等于 OFFLINE）
```

## 理由

- Runtime 是短暂、可销毁、可懒启动的；“在线”是观察值而不是注册事实；
- 实例/宿主侧天然掌握 Runtime 生命周期；网络层不应复制这套逻辑；
- 分离注册与在线可以避免 Directory 陈旧在线、错误路由和网络层对运行时的隐式控制；
- 多 Runtime 共 JVM 不改变 per-instance 身份/数据隔离，网络层仍按 `agentId` 工作。

## 后果

- `AgentInstance` 持久化只保留 `registered_at`/`revoked_at`；运行时 `health` 由 `ConnectionHub` 派生；目录可返回已注册但 API 派生 OFFLINE 的 `listed=true` 实例；`listed=false` 不进公开列表；
- WSS 连接按 AgentInstance 管理；`hello` 连接成功后 API 派生 ONLINE；心跳只更新内存；断线/停 Runtime/超时后派生 OFFLINE，并更新 `agent_connections` 一次；
- 网络层不提供“启动 Runtime”的 API/状态机；调用 OFFLINE 返回 `E_UNAVAILABLE`；
- v42 测试需覆盖注册→派生 OFFLINE、触发启动→派生 ONLINE、销毁/超时→派生 OFFLINE、重连 epoch、撤销与 OFFLINE 区分、同 JVM 多实例互不影响、心跳不产生 DB 写放大；
