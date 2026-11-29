# v3 PG 持久化 · 需求

- 状态：需求已确认（2026-11-30；身份映射采用多渠道 identities）

## 用户与场景

- **谁**：跑 Moss headless CLI 的开发/运维，以及下一阶段飞书适配器的调用方。
- **场景一**：同一账号今天进入过一次，服务重启或换一个进程后再进入，要拿回同一个
  Principal、Workspace、Agent，并续上未结束的 Session。
- **场景二**：同一个人从飞书和 CLI 进来，应该认成同一个 Principal，而不是两套身份、
  两个工作区、两份历史。
- **现在的替代**：v2 的进程内内存 stores。进程一退出，租户、身份、归属和会话绑定
  全部丢失；且一个 Principal 只能绑定一个账号，跨渠道无法合并。

## 数据边界

PostgreSQL 只存**身份、归属、状态与会话绑定**；DSH 产生的会话正文与事件不进来。

| 存在哪 | 存什么 |
|---|---|
| PostgreSQL | `tenants`、`principals`、`principal_identities`、`workspaces`、`agents`、`sessions` 六张表的元数据 |
| DSH JSONL | 对话正文、DSH 事件、工具调用记录、压缩状态 |
| Workspace 目录 | 用户文件与产物 |

六张表的职责：

| 表 | 存什么 |
|---|---|
| `tenants` | 租户 id、名称、状态 |
| `principals` | 业务身份：kind（human/agent）、owner、显示名、系统 UID、状态 |
| `principal_identities` | 渠道身份 → Principal：`(provider, external_id)`，如 `feishu:<union_id>`、`cli:<account>` |
| `workspaces` | 每个 Principal 一个工作区：id、相对路径、状态 |
| `agents` | Principal 名下的执行配置：id、kind（main/sub）、显示名、状态 |
| `sessions` | 会话绑定：id、归属四元组、状态、创建/最近活动/结束时间 |

**不存**：会话摘要、Turn 账本、工具调用明细、文件内容、角色权限。它们分别属于后续的
生命周期、账本/审批与权限单元。

## 范围

### 做

1. **PostgreSQL schema**：上述六张表，含唯一约束、复合外键与索引；用 Flyway 管理
   `V1__init.sql`。
2. **JDBC 适配器**：实现 `TenantStore`、`PrincipalStore`、`WorkspaceStore`、
   `AgentCatalog`、`SessionStore`，包括身份的查找与绑定。
3. **身份模型调整**：`Principal` 不再自带 `accountId`；身份映射只放在
   `principal_identities`。`TenancyService.enter` 改为按 `(provider, externalId)` 进入，
   CLI 用 `cli`，飞书用 `feishu`。
4. **UID 持久化分配**：Principal 的系统 UID 跨进程、跨重启唯一且稳定，不复用、
   不分配 root。
5. **首次进入原子化**：同一身份并发首次进入，只产生一套 Principal /
   Workspace / Agent / 未结束 Session，并完成身份绑定；中途失败不留半套数据。
6. **装配与配置**：Harness 在提供数据库配置时走 PG，未提供时保留内存实现；
   连接信息只从参数/环境读取，密钥不入库、不写日志。
7. **集成测试**：迁移、五个 store 与身份的契约、并发唯一、跨渠道身份、跨进程重启恢复。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 角色与权限矩阵（`principal_roles`） | 身份与归属先落库；权限模型要单独设计审批与审计 | 权限闭环交付单元 |
| Turn 账本与审计事件 | 账本模型尚未定 | 与 Tool Guard/审批一起 |
| 每 Principal UID 的 POSIX 落地 | v3 只持久化 UID；文件隔离要改运行身份与目录权限 | v4 |
| DSH 会话正文入库 | 正文仍由 DSH JSONL 保存 | 保持现状 |
| 两个已有 Principal 的合并/身份解绑 | 本单元只做“绑定新身份”，合并涉及数据迁移与冲突策略 | 有真实合并需求时 |
| 每 Agent 的模型/prompt/skills 配置 | 当前由 DSH profile 提供；避免空 JSONB 列 | 多 Agent 配置需求出现时 |
| 会话摘要、idle 切分、lease/fencing | 属于生命周期单元 | 生命周期交付单元 |
| 存量数据迁移 | 当前没有生产数据 | 首次上线前按需 |
| 飞书/渠道接入 | 依赖本单元的稳定路由 | 下一交付单元 |
| 连接池调优、监控、备份 | 属于部署形态 | v5 |
| 多租户管理 API | 还没有管理面需求 | 管理面立项时 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/domain/Principal.java`、新增 `PrincipalIdentity.java` | **共享面**（领域模型） | application、adapters、harness、测试 |
| `core/application/port/{Tenant,Principal,Workspace}Store.java`、`AgentCatalog.java`、`SessionStore.java` | **共享面**（store 契约） | application 服务、内存实现、未来渠道 |
| `core/application/PrincipalService.java`、`TenancyService.java` | **共享面**（入口契约） | CLI、未来飞书 |
| `core/application/port/UidAllocator.java` 的 PG 实现 | **共享面**（分配语义） | `PrincipalService` |
| `core/application/port/TransactionRunner.java`、`core/application/IdentityAlreadyBoundException.java` | **共享面**（事务边界与错误语义） | `TenancyService`、未来渠道 |
| `core/adapters/postgres/**` | 新适配器 | harness 装配 |
| `core/adapters/postgres/src/main/resources/db/migration/V1__init.sql` | **新权威**（schema） | 所有持久化实现 |
| `core/harness/**`（装配、CLI 参数、内存实现、测试） | 组装根 | CLI |
| `core/pom.xml`、`core/adapters/postgres/pom.xml` | 构建面 | CI |
| `docs/versions/v3-pg/**`、`docs/decisions/0002-identity-mapping.md`、`docs/architecture/overview.md`、`docs/architecture/system-diagram.html`、`docs/architecture/code-map.md`、`README.md`、`.dev-sop/profile.md`、`.dev-sop/release.md` | 文档 | 所有人 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 空库启动时 Flyway 自动建出六张表、唯一约束、复合外键与索引 | 迁移测试：空库跑迁移后查 `information_schema` |
| A2 | 五个 store 与身份绑定的读写/列表行为与内存实现一致 | 同一套契约测试分别跑 PG 与内存实现 |
| A3 | 16 线程并发首次进入同一身份，只留下 1 个 human Principal、1 个 Workspace、1 个 Agent、1 条未结束 Session、1 条身份 | 并发测试查行数 |
| A4 | 进程 A 跑一轮后退出，进程 B 用同一身份与存储根跑第二轮，能续上同一 Session 并答出上一轮内容 | 两个组装根 + 脚本化 DSH 的重启恢复测试 |
| A5 | UID 跨重启唯一、稳定、非 root；已分配的 UID 不再分配给别人 | 分配器测试：分配、重启、再分配 |
| A6 | 不提供数据库配置时 CLI 仍走内存实现；无 Docker 时 94 个非 PG 用例保持通过 | `mvn verify` + CLI 用例 |
| A7 | 重复启动不会重复执行迁移，迁移历史只有一条 V1 | 同库连续初始化两次后查 `flyway_schema_history` |
| A8 | 仓库不含数据库凭据；连接信息只从 CLI 参数或 `MOSS_DB_*` 环境变量读取 | 密钥扫描 + PR 评审 |
| A9 | 同一 Principal 绑定 `cli` 与 `feishu` 两个身份后，两种身份进入都解析到同一个 Principal | 绑定两个身份后分别 `enter`，比较 Principal id |
| A10 | 把一个已被占用的身份绑到另一个 Principal 会被拒绝，不静默合并 | 冲突绑定测试 |

每条验收在测试方案里落到具体用例名。

## 依赖与前置

- v2 已合并（`67371a0`）。
- 本地与 CI 需要 PostgreSQL 16（已验证）；17 未验证。本地用 Docker，CI 使用宿主 runner 的 Docker。
- Flyway、PostgreSQL JDBC 驱动的版本由 Spring Boot BOM 管理。
- 只支持 PostgreSQL；其它数据库不在本单元。
