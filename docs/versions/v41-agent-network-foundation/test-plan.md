# v41 · Agent 网络地基（P1a）· 测试方案

> 状态：已锁定（2026-12-25，随技术设计锁定）。
>
> 唯一事实源：[Agent 网络调研与技术架构](../../architecture/agent-collaboration/agent-network-architecture.html)
> PRD：[prd.md](prd.md) · 技术设计：[technical-design.md](technical-design.md)

## 1. 测试目标

v41 只验证网络地基契约与 Fake Adapter，不依赖真实 DSH、不依赖真实 WSS、不改 UI：

- 实例模型、目录可见性、Grant/委托令牌、operation catalog、渐进暴露、帧语义、幂等、事件顺序/快照、错误语义；
- 证明网络层与 DSH 解耦（无 DSH import/依赖）；
- 证明 Agent Network 的服务边界与数据归属可在 v41 契约层验证（独立于 Portal/DSH；不拥有业务真相/内容/UI）；
- 现有测试与安全边界不回归。

## 2. 测试层级

| 层级 | 内容 | 位置 |
|---|---|---|
| 单元测试 | 领域校验、grant 匹配、token 衰减/aud/exp、schema、错误映射、幂等 key、事件 sequence | `services/agent-network` 测试 |
| 契约测试 | Fake Adapter 与目录/授权/控制端口；operation 返回/错误一致；渐进暴露 L0–L3 | harness/test support |
| 安全测试 | principal 派生、from 伪造、跨 Principal、私有实例、scope 放大、token 重放/过期/audience、存在性泄漏 | harness/security tests |
| 架构测试 | domain 不依赖 DSH；application 不依赖 adapter；Agent Network 服务边界不依赖 Moss 业务域/DSH/Portal/Harness | `services/agent-network` ArchUnit + core `ArchitectureTest` |
| 回归 | 现有 headless/核心测试；现有 Task/Session/Attention 不受影响 | `mvn -B -f core/pom.xml verify` |
| 文档 | 相对链接检查 | `python3 scripts/check_docs.py` |

## 3. 用例矩阵

### 3.1 实例与目录

| 用例 | 期望 |
|---|---|
| Alice 查询自己的本地 private 实例 | 返回 |
| Bob 查询 Alice 的本地 private 实例 | 不返回；count/ID 不泄漏 |
| 共享服务器上 Alice/Bob 实例 | 各自 owner-scoped；互不可见（v41 默认拒绝；v44 共享另测） |
| 按 agentType/capability/health 过滤 | 只返回授权实例；分页 cursor 稳定 |
| displayName 与 agentId 不同 | 路由/审计只按 agentId；displayName 不参与路由 |

### 3.2 权限与委托

| 用例 | 期望 |
|---|---|
| 无 Grant 调用 operation | 拒绝；默认错误不泄漏存在性；审计记录 |
| 有 Grant 但缺少 requiredActions | 拒绝 |
| 资源范围不匹配（projectId/sessionId） | 拒绝 |
| token `aud` 不匹配 | 拒绝 |
| token 过期 | 拒绝 |
| token scope 包含但请求更大 | 拒绝；不能放大 |
| 二级委托（A→B→C） | depth 递减；scope 只能收紧；超 depth 拒绝 |
| 帧内 `from` 伪装成 Alice | 不影响授权；tenant/principal 由认证上下文派生 |
| token 撤销/拒绝 | 后续校验失败 |

### 3.3 操作目录与渐进暴露

| 用例 | 期望 |
|---|---|
| `agent.describe` | 返回授权摘要；不含额外 op |
| `agent.help` 无参数 | 返回调用方可见的 OperationDescriptor[] |
| `agent.help("session.create")` | 返回 schema/requiredActions/errors；未授权 operation 不可见 |
| L0–L3 | 目录→describe→help→execute 依次受权限约束 |
| `effectiveActions` 过滤 | 调用方无 `session:control` 时 help 不出现 `session.rename`/`session.cancel`；直接调用返回与不存在一致的错误 |
| L1 不能替代 L3 | 调用方有 `inspect` 但无 `requiredActions`：describe/help 可见但不允许 execute |
| `catalogVersion` 变更 | 新增/移除 operation 后 help 只反映当前 Adapter 声明；旧 operation 返回 `E_UNSUPPORTED` |
| 网络层缓存边界 | 网络层缓存仅按 `(agentId, catalogVersion)` 失效；不把缓存 schema 当真；按 Principal 分区；撤销失效 |
| 重复 `idempotencyKey` | 返回首个结果或 `duplicate:true`；不重复执行 |
| `session.create` 返回 | 含 sessionId；audit；无 DSH 类型字段 |
| `session.message.append` | ack + turnId；fake event 流按 sequence 递增 |
| `session.events.subscribe(sinceSeq)` | 从 cursor 续传；snapshot + latestEventSeq 一致 |

### 3.4 安全与兼容

| 用例 | 期望 |
|---|---|
| 未知/无权资源 | 统一 `E_NOT_FOUND`（不区分）；不返回内部细节 |
| 跨 Principal 访问 | 拒绝；审计记录 principal/agent/action |
| 不存在/未授权 agent 的路由 | 先授权再解析；不返回存在性 oracle |
| 网络层依赖 | 无 DSH import；Fake Adapter 可独立跑通 |
| 现有测试 | 全量 Maven 测试通过；无既有行为变更 |
| 文档链接 | `check_docs.py` 通过 |

### 3.5 Agent Network 服务边界

| 用例 | 期望 |
|---|---|
| 服务边界依赖 | `core` 契约可脱离 `portal`/web/DSH 测试；Network 不依赖 UI、DSH 或 Portal 控制器 |
| 进程内适配器 | v41 `InProcessAgentTransport` 只替换传输，不改变 Directory/Authorizer/帧契约；v42 独立进程复用同一契约测试 |
| 数据归属 | Network 只引用 principalId/agentId/projectId/sessionId 等 ID；不读写业务表、不读 DSH JSONL、不持久化会话正文 |
| 职责边界 | `project.*`/`session.*` 由实例 OperationCatalog 定义并执行；Network 只做门禁/目录/路由/审计 |
| 网络不可用（契约层） | 不绕过 Network 直连实例；新发现/路由 fail closed 或 `E_UNAVAILABLE` / `E_UNKNOWN`；已有会话不因网络层失败而丢失 |
| 外部扩展 | v45 外部协议适配只接 Network 边界，不要求修改 core 契约或 Portal/DSH 内核（后续版本验证） |

## 4. 执行命令

```bash
# 仓库根
mvn -B -f services/agent-network/pom.xml verify
mvn -B -f core/pom.xml verify
python3 scripts/check_docs.py
```

如 v41 增加 PG 持久化（待 ADR），补 `Postgres...Test` 与 Docker/Testcontainers 环境；当前草案默认 v41 先内存/Fake。

## 5. 退出判据

- 以上用例全部通过，且不需要真实 DSH/WSS/UI；
- 无 DSH 依赖泄漏；现有测试全绿；
- 契约/安全/架构测试结果记录在 PR；
- 未实现 v42+ 的 WSS/真实 Adapter/UI 聚合，不冒充完成。
