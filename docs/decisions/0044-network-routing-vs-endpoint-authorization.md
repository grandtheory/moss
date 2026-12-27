# 0044 · 网络层只做拓扑、连接认证与转发，业务授权归目标 Agent

- **状态**：已接受（2026-12-25，所有者确认薄网络模型）
- **日期**：2026-12-25
- **相关**：[ADR 0042](0042-agent-network-topology-model.md) · [ADR 0043](0043-registration-vs-online-lifecycle.md) · [ADR 0045](0045-gateway-contract-and-async-command-semantics.md) · [v42 技术设计](../versions/v42-agent-network-service/technical-design.md) · [v42 PRD](../versions/v42-agent-network-service/prd.md)

## 背景

v41/v42 早期设计把 owner、Grant、Delegation、Visibility 和 effectiveActions 放进网络服务，由网络层判断“哪个主体可以调用哪个 Agent”。讨论中对通用基础设施目标做了重新校准：

- 通用 Agent 网络应像 IM/P2P 传输层：负责身份接入、拓扑、寻址、连接和消息转发；
- “哪个 subject 能访问哪个 Agent、能执行哪个 operation”是目标 Agent/Adapter 的业务策略，不应写进网络核心；
- 平台最多做连接级认证、目录可发现性和通用风控，避免把 owner/Grant/审批等业务概念带进网络层；
- 参考模型：微信/公众号（平台认证账号与路由，公众号处理业务访问）、XMPP（服务器按 JID 路由，客户端/组件决定业务接受）、Matrix（房间成员/power level 是空间策略，不理解业务操作）、libp2p（连接对端认证，应用协议授权）。

## 决定

### 1. 网络层做的基础能力

- AgentInstance 接入认证：实例凭据 + WSS 握手，连接绑定 `agentId`；
- 发送者身份绑定：消息 `fromAgentId` 由连接确定，不能由消息体伪造；
- 调用方入口身份验证（如需要）：只验证 token 并派生 opaque `sourceRef`，不做 owner/Grant/委托/业务权限判断；
- 目录与拓扑：`AgentInstance`、`PARENT_OF`/`PEER` 关系、在线状态、`listed`（boolean，仅控制是否公开列出）；
- 路由、转发、幂等、超时、离线 `E_UNAVAILABLE`、epoch/fencing；
- 传输/路由审计（注册、连接、转发、协议错误），不记录业务授权结论。

### 2. 网络层不做

- 不存 `owner_subject_id`，不做 owner 匹配；
- 不建 `agent_grants` / `agent_delegations`，不做 Grant/委托/衰减/撤销；
- 不做 per-subject 的拓扑/目录可见性过滤；
- 不判断业务 operation 是否允许，不做审批/确认/资源 ACL/角色；
- 不维护 `DELEGATES` 拓扑边；`PARENT_OF`/`PEER` 只是拓扑声明，不是权限。

### 3. 目标 Agent 做

- 验证调用方身份、token、context、delegation；
- 维护自己的 owner、Grant、委托、审批和业务规则；
- 接受或拒绝 operation，并返回业务结果/错误；
- 自己记录业务授权审计。

Owner、Grant、Delegation 等数据只属于目标 Agent/部署策略；若 Agent 想公开 owner 信息，可以作为不透明 `metadata` 暴露，网络层不解释。

### 4. 消息信封与不透明内容

- 网络层命令帧携带 `commandId/correlationId/idempotencyKey/targetAgentId/operation/args?/headers?/deadlineAt/connectionId/epoch`；
- `args` 与 `headers`（如调用方 token、context、delegation、owner 声明）对网络层 opaque，只转发、不持久化、不解释；
- `sourceRef`/`sourceAgentId` 由网络层根据已认证连接绑定，目标 Agent 不得信任 body 自报的 `from`（`fromAgentId` 仅作概念说明）；
- 超时/结果不明返回 `E_UNKNOWN`；离线/无连接返回 `E_UNAVAILABLE`；非幂等命令不自动重试。

## 理由

- **通用性**：网络层不含业务身份/权限模型，可被任何 Agent/Adapter 复用；
- **边界清晰**：谁被允许做什么，由最了解自身业务的目标 Agent 决定；
- **与成熟通信模型一致**：IM/P2P 网络层负责连接与路由，接收端负责业务接受/拒绝；
- **避免重复与耦合**：网络层不需要理解 owner/Grant/委托，不会因业务授权模型变化而改网络 schema；
- **可发现性不等于授权**：`listed` 只控制目录暴露，不代替目标访问控制；
- **安全性仍保留**：实例凭据与连接绑定防止伪造发送者，入口认证防止未认证调用方冒充。

## 后果

- `agent_network` schema 只有四层：`agent_instances`/`agent_relations`；`agent_instance_credentials`/`agent_gateways`（由 [ADR 0045](0045-gateway-contract-and-async-command-semantics.md) 追加的接入基础设施注册表）；`agent_connections`/`agent_commands`；`agent_audit`；
- `agent_instances` 去掉 `owner_subject_id`、`visibility`、`Grant`/`Delegation` 相关字段；`agent_type` 可为空 free text；增加 `listed`（boolean）；
- `agent_relations` 只保留 `PARENT_OF`/`PEER`；无 `DELEGATES`；
- `agent_commands` 用 opaque `source_ref` 做幂等作用域，不存 caller subject/context/delegation/resourceScope；
- `agent_audit` 只记录传输/路由事实，不记录业务 `ALLOW/DENY`；
- v42 网络服务不接入 `GrantCapabilityAuthorizer`、`AgentGrantStore`、`DelegationTokenPort`；
- 本 ADR 对 v42 网络服务显式取代 v41 技术设计 §13 #4/#12/#14 中涉及 v42 的 Grant/委托令牌接入要求；v41 文档保持锁定不复写，v42 只实现本 ADR 的薄网络边界；
- 目标 Agent/Adapter 必须自行实现或复用共享授权库；这是本方案明确接受的职责转移；
- 网络层不再拦截未授权调用，目标 Agent 必须能承受并拒绝未授权请求；网络层继续提供限流/连接/协议层保护。
