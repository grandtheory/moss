# v3 PG 持久化 · 技术设计

- 状态：技术设计已确认并实现（2026-11-30）
- 需求：[`prd.md`](prd.md)；决策：[ADR 0002](../../decisions/0002-identity-mapping.md)

## 架构

### 组件

```text
core/domain
  Principal.java            去掉 accountId；身份不再挂在 Principal 上
  PrincipalIdentity.java    新增：tenant + principal + provider + externalId

core/application/port
  TenantStore.java          增加 ensure(Tenant)
  PrincipalStore.java       增加 findByIdentity / saveHumanWithIdentity / bindIdentity / listIdentities
  SessionStore.java         增加 findOrCreate(scope, candidateId, at)
  TransactionRunner.java    新增：把一次入口解析包进同一事务

core/application
  PrincipalService.java     resolveHuman(tenantId, provider, externalId, displayName)
  TenancyService.java       enter(tenantId, provider, externalId, displayName)

core/adapters/postgres
  PostgresSettings.java     连接参数与池大小
  PostgresDatabase.java     HikariCP DataSource + Flyway migrate + close
  JdbcConnections.java      thread-bound Connection（事务内复用）
  JdbcTransactions.java     TransactionRunner 实现（begin/commit/rollback）
  JdbcTenantStore.java / JdbcPrincipalStore.java / JdbcWorkspaceStore.java
  JdbcAgentCatalog.java / JdbcSessionStore.java / JdbcUidAllocator.java
  db/migration/V1__init.sql

core/harness
  MossHarness.java          有 --db-url 走 PG，否则内存
  memory/ImmediateTransactions.java  内存模式的空事务
```

依赖方向不变：`adapters/postgres → application → domain`；`harness` 组装。新增模块不依赖
`harness`，`ArchitectureTest` 不需要放行新方向。

### 数据流

```text
CLI / 未来飞书
  → MossHarness 启动时 tenants.ensure（单条幂等写入，不进 enter 事务）
  → TenancyService.enter(tenant, provider, externalId, displayName)
    → TransactionRunner.run(
         principals.saveHumanWithIdentity
         → workspaces.save → agents.save → sessions.findOrCreate → sessions.touch)
  → TurnService → KernelRuntime
```

PG 与 DSH JSONL 的分工见 PRD「数据边界」；本设计只保证 PG 内的原子性，不承诺跨文件系统事务。

### 装配

- `MossHarness` 新增 `--db-url`、`--db-user`、`--db-password`（或
  `MOSS_DB_URL`、`MOSS_DB_USER`、`MOSS_DB_PASSWORD`）与 `--db-pool-size`（默认 10）；连接参数只给部分时
  报错，不静默降级。生产用环境变量传密码，`--db-password` 只用于本地/测试。
- 提供数据库时：打开 `PostgresDatabase`，跑 Flyway，构造 JDBC stores 与
  `JdbcTransactions`，退出时关闭连接池。
- 不提供时：沿用内存 stores 与 `ImmediateTransactions`，v2 行为不变。
- CLI 的 `--account` 在 v3 映射为 `provider=cli` 的 `externalId`；新增可选
  `--account-provider` 默认 `cli`，供测试与手工验证。`--tenant-name` 默认 `Default`，
  用于 `ensure`。

## 数据模型

### 表与列

所有 id 用 `TEXT`，状态用 `TEXT + CHECK`（不用 PG enum，便于后续加状态），时间用
`TIMESTAMPTZ`。不设数据库触发器，`updated_at` 由写语句维护。

#### tenants

| 列 | 类型 | 约束 |
|---|---|---|
| `tenant_id` | TEXT | PK |
| `name` | TEXT | NOT NULL |
| `status` | TEXT | NOT NULL, CHECK IN ('ACTIVE','SUSPENDED') |
| `created_at` / `updated_at` | TIMESTAMPTZ | NOT NULL |

#### principals

| 列 | 类型 | 约束 |
|---|---|---|
| `principal_id` | TEXT | PK |
| `tenant_id` | TEXT | NOT NULL, FK tenants |
| `kind` | TEXT | NOT NULL, CHECK IN ('HUMAN','AGENT') |
| `owner_principal_id` | TEXT | NULL, 复合 FK `(tenant_id, owner_principal_id) → principals(tenant_id, principal_id)` |
| `display_name` | TEXT | NOT NULL |
| `os_uid` | INTEGER | NOT NULL, UNIQUE, CHECK (os_uid > 0) |
| `status` | TEXT | NOT NULL, CHECK IN ('ACTIVE','DISABLED') |
| `created_at` / `updated_at` | TIMESTAMPTZ | NOT NULL |

约束：

- `CHECK`：HUMAN 时 `owner_principal_id IS NULL`；AGENT 时 `owner_principal_id IS NOT NULL`。
- `UNIQUE (tenant_id, principal_id)`：供 `principal_identities`、`workspaces`、`agents`
  的复合外键引用。
- `UNIQUE (os_uid)`：全局唯一，不随租户复用。
- owner 必须是 HUMAN 由应用层校验（数据库无法跨行校验 kind）。

#### principal_identities

| 列 | 类型 | 约束 |
|---|---|---|
| `tenant_id` | TEXT | NOT NULL |
| `principal_id` | TEXT | NOT NULL |
| `provider` | TEXT | NOT NULL, CHECK (provider <> '') |
| `external_id` | TEXT | NOT NULL, CHECK (external_id <> '') |
| `created_at` | TIMESTAMPTZ | NOT NULL |

约束：

- `PRIMARY KEY (tenant_id, provider, external_id)`：一个渠道身份只能指向一个 Principal。
- `FOREIGN KEY (tenant_id, principal_id) REFERENCES principals(tenant_id, principal_id)`。
- `INDEX (tenant_id, principal_id)`：列出一个人的全部渠道身份。

#### workspaces

| 列 | 类型 | 约束 |
|---|---|---|
| `workspace_id` | TEXT | PK |
| `tenant_id` | TEXT | NOT NULL |
| `principal_id` | TEXT | NOT NULL |
| `relative_path` | TEXT | NOT NULL |
| `status` | TEXT | NOT NULL, CHECK IN ('ACTIVE','SUSPENDED') |
| `created_at` / `updated_at` | TIMESTAMPTZ | NOT NULL |

约束：

- `UNIQUE (tenant_id, principal_id)`：一个 Principal 一个 Workspace。
- `FOREIGN KEY (tenant_id, principal_id) REFERENCES principals(tenant_id, principal_id)`。
- `UNIQUE (tenant_id, principal_id, workspace_id)`：供 `sessions` 复合外键引用。

#### agents

| 列 | 类型 | 约束 |
|---|---|---|
| `agent_id` | TEXT | PK |
| `tenant_id` | TEXT | NOT NULL |
| `principal_id` | TEXT | NOT NULL |
| `kind` | TEXT | NOT NULL, CHECK IN ('MAIN','SUB') |
| `display_name` | TEXT | NOT NULL |
| `status` | TEXT | NOT NULL, CHECK IN ('ACTIVE','DISABLED') |
| `created_at` / `updated_at` | TIMESTAMPTZ | NOT NULL |

约束：

- `FOREIGN KEY (tenant_id, principal_id) REFERENCES principals(tenant_id, principal_id)`。
- `UNIQUE (tenant_id, principal_id, agent_id)`：供 `sessions` 复合外键引用。
- `UNIQUE (tenant_id, principal_id) WHERE kind = 'MAIN'`：一个 Principal 只有一个主 Agent。
- `INDEX (tenant_id, principal_id)`：`listByPrincipal`。

#### sessions

| 列 | 类型 | 约束 |
|---|---|---|
| `session_id` | TEXT | PK；同时是 DSH JSONL 的 id |
| `tenant_id` | TEXT | NOT NULL |
| `principal_id` | TEXT | NOT NULL |
| `workspace_id` | TEXT | NOT NULL |
| `agent_id` | TEXT | NOT NULL |
| `status` | TEXT | NOT NULL, CHECK IN ('ACTIVE','IDLE','ENDED') |
| `created_at` | TIMESTAMPTZ | NOT NULL |
| `last_active_at` | TIMESTAMPTZ | NOT NULL |
| `ended_at` | TIMESTAMPTZ | NULL；`status='ENDED'` 时必填 |

约束：

- `FOREIGN KEY (tenant_id, principal_id, workspace_id) REFERENCES workspaces(...)`。
- `FOREIGN KEY (tenant_id, principal_id, agent_id) REFERENCES agents(...)`。
- `UNIQUE (tenant_id, principal_id, workspace_id, agent_id) WHERE status <> 'ENDED'`：
  同一归属只能有一条未结束会话。
- `INDEX (tenant_id, principal_id, last_active_at DESC)`：列出/查找最近活动。

#### 序列

```sql
CREATE SEQUENCE principal_uid_seq START WITH 30000;
```

`os_uid` 由 `nextval` 取；事务回滚会留下空号，但不会重号。序列上限不设，
耗尽前另行扩容。

### 写路径与并发

1. **首次进入同身份**（`saveHumanWithIdentity`）
   - 先 `SELECT` 身份；命中直接返回 Principal。
   - 未命中：`SAVEPOINT candidate` → 插入 Principal → 插入身份
     `ON CONFLICT DO NOTHING`。
   - 身份插入 0 行：`ROLLBACK TO SAVEPOINT candidate`（丢掉候选 Principal），
     按身份重读，返回赢家。
   - 身份插入 1 行：`RELEASE SAVEPOINT`，继续后面步骤。
2. **绑定额外身份**（`bindIdentity`）
   - `INSERT ... ON CONFLICT DO NOTHING`。
   - 0 行时查当前 owner：同一个 Principal → 幂等成功；另一个 → 抛
     `IdentityAlreadyBoundException`，不静默合并。
3. **会话首次创建**（`findOrCreate`）
   - `INSERT ... ON CONFLICT DO NOTHING` 后按 `session_id` 读回；没有再按 scope 查未结束会话。
   - 依赖部分唯一索引，两个并发事务只有一个能插入，另一个读回赢家。
4. **事务边界**
   - `TenancyService.enter/enterAs` 整体包在 `TransactionRunner.run` 内；Principal、
     Workspace、Agent、Session、身份绑定同一事务。
   - 隔离级别用默认 `READ COMMITTED`，唯一约束负责并发收敛。
   - 内存实现 `ImmediateTransactions` 直接执行，不做回滚。
5. **UID**
   - `JdbcUidAllocator.allocate()` 执行 `SELECT nextval('principal_uid_seq')`。
   - 内存模式仍是进程内 `AtomicUidAllocator`；多进程共享同一存储根时可能重号，
     这是内存模式的已知边界。
6. **PG 与 JSONL 的顺序**
   - 先建 PG 会话绑定，再启动 Runtime；DSH 负责写 JSONL。
   - 若 DSH 启动失败，PG 留下一条未结束会话但没有 JSONL：下一次 resume 收到
     “not found”，按新会话继续，绑定仍是同一条。孤儿 JSONL（PG 无行）由后续
     清理任务处理，不在本单元。

## 接口

### 领域

```java
public record Principal(
        String principalId, String tenantId, PrincipalKind kind,
        String ownerPrincipalId, String displayName, int osUid, PrincipalStatus status) {}

public record PrincipalIdentity(
        String tenantId, String principalId, String provider, String externalId) {}
```

`PrincipalIdentity` 校验：provider 匹配 `[a-z][a-z0-9_-]*`，externalId 非空；
不允许换行等控制字符。

### 端口

```java
public interface TransactionRunner {
    <T> T run(Supplier<T> work);
}

public interface TenantStore {
    Optional<Tenant> find(String tenantId);
    void ensure(Tenant tenant);            // 已存在则不覆盖
}

public interface PrincipalStore {
    Optional<Principal> find(String tenantId, String principalId);
    Optional<Principal> findByIdentity(String tenantId, String provider, String externalId);
    List<Principal> listByTenant(String tenantId);
    List<PrincipalIdentity> listIdentities(String tenantId, String principalId);
    Principal saveHumanWithIdentity(Principal candidate, PrincipalIdentity identity);
    void bindIdentity(PrincipalIdentity identity);
    void save(Principal principal);
}

public interface SessionStore {
    Optional<Session> find(String sessionId);
    Optional<Session> findLatestResumable(SessionScope scope);
    Session findOrCreate(SessionScope scope, String candidateSessionId, Instant at);
    void save(Session session);
    void touch(String sessionId, Instant at);
}
```

`WorkspaceStore`、`AgentCatalog`、`UidAllocator` 签名不变；JDBC 实现按主键 upsert。

### 应用服务

```java
PrincipalService.resolveHuman(String tenantId, String provider,
                              String externalId, String displayName);

TenancyService.enter(String tenantId, String provider,
                     String externalId, String displayName);
```

`enterAs(tenantId, principalId)` 不变，供已建档身份使用。

### 错误

| 场景 | 异常 | 对外表现 |
|---|---|---|
| 身份已绑定到另一个 Principal | `IdentityAlreadyBoundException` | 拒绝绑定，不合并 |
| 未知/停用租户 | `TenancyAccessException` | 入口拒绝 |
| 数据库配置不完整 | `IllegalArgumentException` | CLI 启动失败，不降级 |
| 迁移失败 | `IllegalStateException`（带 Flyway 原因） | 启动失败 |

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | 领域与端口调整、内存实现同步、应用服务改签名；PG 尚未接入 | 现有测试改完仍全绿；A9/A10 用内存实现先覆盖 |
| 2 | `V1__init.sql`、Flyway、五个 JDBC store、UID 分配器、事务实现、Testcontainers 契约测试 | A1、A2、A3、A5、A7 |
| 3 | harness 装配与 CLI、跨进程恢复测试、内存回退 | A4、A6、A8 |
| 4 | 真实 DSH + PG 的手工重启证据 | A4 的真实进程补充 |

每一期结束都能构建通过；第 2 期起 CI 需要 Docker 跑 Testcontainers。

## 开放问题（已收敛）

1. **Q1**：集成测试用 Testcontainers 还是 CI 的 Postgres service？**已定**：
   Testcontainers，镜像 `postgres:16`；本机 Colima 需 `DOCKER_HOST`，CI 用默认 socket。
2. **Q2**：租户由 `--tenant-name` 自动 `ensure`，还是要求运维先手工插入？**已定**：
   自动 `ensure`，已存在不改写。
3. **Q3**：真实 DSH 的跨进程恢复证据放 CI 还是人工？**已定**：CI 用 `recall` 脚本化
   DSH；真实 DSH + PG 人工跑过一轮（T7），证据进 PR。
4. **Q4**：PG 集成测试放在 `harness` 还是 `adapters/postgres`？**已定**：`harness`，
   复用 FakeDshMain 与组装根；`adapters/postgres` 不引入 test 依赖。
