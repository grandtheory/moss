# v1 技术设计

## 分层

- `domain`：Tenant / Principal / Workspace / Agent / Session / SessionScope / TenancyRules；无 IO。
- `application`：服务 + port；不依赖 adapters / harness。
- `adapters`：`dsh`、`postgres` 目前只有 `package-info`（规划）。
- `harness`：组装与契约测试。

## 关键决定

1. **归属主体**是 `(tenant, principal, workspace, agent)`；`SessionScope` 四元组全必填。
2. **Workspace 路径是归属的一部分**：id 为 `ws_<principalId>`，relativePath 为
   `tenants/<tenant>/principals/<principal>`；构造时校验，损坏的存储行不能把 Runtime 指到别人的目录。
3. **唯一性由存储端口负责**：human 的 `(tenant, account)`、Principal 的 Workspace 1:1；
   应用层先查后建，内存实现用“保留先写入者”模拟 `ON CONFLICT DO NOTHING`。
4. **Runtime seam**：`KernelPort`（prompt / compact / shutdown）+ `KernelRuntime`（begin / reset）
   + `KernelRuntimeFactory.start(sessionId)`；`SessionKernelRegistry` 只做注册、复用、关闭。
5. **失败语义**：begin 被占用（`IllegalStateException`）不关闭 Runtime；begin 真实故障、
   prompt 失败、超时、中断都摘除并关闭 Runtime，下一轮重新启动。
6. **鉴权只在派发前做一次**；Runtime 的文件访问由 POSIX 权限负责（尚未实现，见 ADR 0001）。

## 端口

```text
TenantStore  PrincipalStore  WorkspaceStore  AgentCatalog  SessionStore
KernelPort  KernelRuntime  KernelRuntimeFactory
TurnObserver  TurnResult  Usage
Clock  IdGenerator  UidAllocator
```

规划中：`WorkspaceFiles`、`ToolAuthorizer`、`ApprovalPort`、`AuditPort`。

## 数据

本版无 PostgreSQL；归属数据只在内存实现里，进程退出即丢。

## 未决

- `SessionStore` 并发首次创建的原子性：PG 适配器需要部分唯一索引 + 冲突后重读。
- `TurnService` 超时按 `sessionId` 关闭，可能误关同一 Session 的新 Runtime；需要 lease / fencing（ADR 0001 §4）。
