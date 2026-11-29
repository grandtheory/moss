# 代码地图：框架写在哪里

> 结论：**框架不是 `adapters`。框架是 `domain` + `application`。**
> `adapters` 只是把外部系统接到框架上的插头；`harness` 负责把它们组装起来。

## 1. 四层职责

| 层 | 回答的问题 | 允许依赖 | 典型内容 |
|---|---|---|---|
| `domain` | 系统里有什么、什么规则永远成立 | 无 | Tenant、Principal、Workspace、Agent、Session、SessionScope、权限不变式 |
| `application` | 一次请求按什么顺序做、需要什么能力 | `domain` | 用例、端口、事务边界、策略编排 |
| `adapters` | 外部系统怎么被接进来 | `application`、`domain` | DSH 进程、PostgreSQL、飞书、文件系统 |
| `harness` | 怎么把真实适配器装成可运行系统 | 所有层 | composition root、CLI、契约测试 |

```text
domain（是什么）
   ↑
application（框架行为 + 端口）
   ↑
adapters（可替换实现）
   ↑
harness（组装）
```

依赖箭头指向内层；`application` 不知道 `adapters` 的存在。

## 2. 框架文件将来长什么样

### `domain/`

```text
Tenant.java
Principal.java
Workspace.java
Agent.java
AgentKind.java
Session.java
SessionScope.java
PrincipalStatus.java
WorkspaceStatus.java
```

这里放**没有 IO 的模型和规则**：

- 一个 Principal 一个 Workspace；
- human Principal 必须绑定 account；
- agent Principal 必须有 owner；
- Session 的归属是 `(principal, workspace, agent)`；
- 停用的 Principal/Workspace/Agent 不能进入路由。

### `application/`

```text
PrincipalService.java        账号 → Principal
WorkspaceService.java        Principal → Workspace 策略
AgentCatalogService.java     Principal → 可用 Agent
SessionService.java          续跑 / 切分 / scope
TurnService.java             一轮编排：授权 → Runtime → 终态
ToolAuthorizationService.java 工具策略与审批

port/
  PrincipalStore.java
  WorkspaceStore.java
  AgentCatalog.java
  SessionStore.java
  RuntimePort.java
  KernelRuntime.java
  KernelRuntimeFactory.java
  WorkspaceFiles.java
  ToolAuthorizer.java
  ApprovalPort.java
  AuditPort.java
  Clock.java
```

这里才是**框架真正“怎么跑”**的地方：

- `TurnService` 决定一轮的顺序；
- `SessionService` 决定续跑还是新会话；
- `ToolAuthorizationService` 决定 allow/deny/ask；
- 端口是框架对外的能力清单，不暴露 JDBC/DSH/HTTP 类型。

### `adapters/`

```text
adapters/dsh/
  DshRuntime.java              ProcessBuilder / JSON-RPC
  DshRuntimeConfig.java        命令、cwd、env、patch
  DshEventTranslator.java      DSH 事件 → 内核事件
  DshKernelRuntime.java        RuntimePort 实现
  DshRuntimeFactory.java       KernelRuntimeFactory 实现

adapters/postgres/
  JdbcPrincipalStore.java
  JdbcWorkspaceStore.java
  JdbcAgentCatalog.java
  JdbcSessionStore.java
  JdbcAuditStore.java
  V1__init.sql
```

这里不做业务决策：

- 不问“这个用户能不能用这个工具”——那是 application 的事；
- 不问“会话该不该切”——那是 application 的事；
- 只负责“怎么存、怎么起进程、怎么发请求”。

### `harness/`

```text
MossHarness.java               composition root / CLI
PrincipalIsolationContractTest.java
ToolGuardContractTest.java
```

这里把 `JdbcPrincipalStore`、`DshRuntimeFactory` 装进 `PrincipalService`、`TurnService`，然后从 CLI 驱动。

## 3. 为什么把 `WorkspaceService` 拆开

旧代码里 `WorkspaceService` 同时做：

- 查 PG：这个 Session 属于哪个 Principal；
- 拼路径：`tenants/t_default/principals/p_A`；
- 建目录、写 patch、`chmod/chown`。

这会让“框架策略”和“文件系统适配器”粘在一起。新 core 拆成：

| 关注点 | 层 | 例子 |
|---|---|---|
| Session 归属、Workspace 策略 | `application` | `WorkspaceService` |
| 目录创建、权限、patch 写入 | `adapters/postgres` 或独立 `adapters/filesystem` | `WorkspaceFiles` |
| PG 查询 | `adapters/postgres` | `JdbcSessionStore` |

这样换 NAS、换容器挂载、换 UID 方案时，不需要改应用层策略。

## 4. 端口与适配器对照

| 端口（application） | 适配器 | 替换场景 |
|---|---|---|
| `RuntimePort` / `KernelRuntimeFactory` | `adapters/dsh`、未来 `adapters/sandbox` | 本机 DSH → 共享沙箱 |
| `PrincipalStore` / `WorkspaceStore` / `AgentCatalog` | `adapters/postgres` | 单库 → 分库/远程管理面 |
| `SessionStore` | `adapters/postgres` | 内部会话元数据迁移 |
| `WorkspaceFiles` | `adapters/filesystem` | 本地目录 → NAS/容器挂载 |
| `ToolAuthorizer` | 未来 `adapters/tool-guard` | 网关端点 / 本地策略 |
| `ApprovalPort` | 未来 `adapters/feishu` | 飞书审批卡 |
| `AuditPort` | `adapters/postgres` | 账本/事件 |

## 5. SubAgent 将来放在哪

SubAgent 不是新的 core 层，而是 `application` 里的运行期角色：

```text
application/SubAgentService.java
application/port/AgentDefinitionCatalog.java
domain/AgentDefinition.java
domain/SubAgentRun.java
```

- `AgentDefinition` 描述模型、prompt、skills、工具白名单；
- `SubAgentRun` 描述一次派生的生命周期；
- 权限是父 Principal 的子集，不新建 Principal/Workspace；
- 具体的 Agent 定义放 `moss-agents` 仓库，不放 core。

## 6. 为什么目录看起来这么深

```text
application/src/main/java/io/github/grandtheory/moss/application/port/
```

这是两件事叠在一起：

1. **Maven 标准目录**：`src/main/java`；
2. **Java 包命名空间**：`io.github.grandtheory.moss`。

它们不是六个架构层。真正的架构层只有：

```text
domain / application / adapters / harness
```

为了减少视觉层级，`application` 下只保留 `port/` 一个子包；service 类直接放在 `application` 根，不再多套一层 `service/`。VS Code 可以打开 `Explorer: Compact Folders` 把中间目录折叠成一行。

## 7. 加代码前的检查

1. 这段逻辑有没有 IO？有 → 不要放 `domain`/`application`，放 `adapters`。
2. 这段逻辑是不是业务规则/顺序？是 → 放 `application`，不要放 controller/adapter。
3. 这段逻辑是不是“永远成立”的模型约束？是 → 放 `domain`。
4. 这段代码需要 JDBC/进程/HTTP 类型吗？需要 → 端口定义在 `application`，实现放 `adapters`。
5. 这段代码在组装依赖吗？是 → 放 `harness`。
