# 0041 · Agent Network 独立服务与自带数据库边界

- **状态**：已接受（2026-12-25，所有者确认）
- **日期**：2026-12-25
- **相关**：[v41 技术设计](../versions/v41-agent-network-foundation/technical-design.md) · [v42 PRD](../versions/v42-agent-network-service/prd.md) · [Agent 网络架构](../architecture/agent-collaboration/agent-network-architecture.html)

## 背景

v41 已在独立目录 `services/agent-network` 落地通用 Agent 网络契约、端口、内存参考实现和 Fake Adapter，但当时没有真实服务进程和持久化。仓库现有 core 的数据库管理在 `core/adapters/postgres`：`PostgresDatabase` 用 HikariCP + Flyway 打开数据库，migration 位于 `core/adapters/postgres/src/main/resources/db/migration/`，由 `core/harness` 装配。

v42 要落地 Agent Network 真实服务，必须先确定两个边界：

1. Agent Network 服务是否依赖 `core` 的构建、类路径和数据库管理；
2. Agent Network 的数据表、migration、repository 和迁移历史放在哪里。

可选方案：

- **方案 A：复用 `core/adapters/postgres`**。实现快，但网络服务会依赖 core 的构建、schema、迁移节奏和业务模型，违反独立服务与通用网络层边界。
- **方案 B：Agent Network 自带独立数据库管理**。服务拥有自己的 DataSource、Flyway、schema、migration、迁移历史、repository 和测试；数据库实例/角色由部署提供。
- **方案 C：先不落持久化**。无法支撑 v42 的重连、fencing、幂等、审计和重启恢复验收。

## 决定

1. **`services/agent-network` 是独立可部署服务**
   - 独立 Maven 工程、独立可执行 Spring Boot 进程、独立配置、健康/就绪检查和运行产物；
   - 构建、启动、运行、测试均不依赖 `core` / `core/portal` / `core/adapters/postgres` / DSH / Portal；
   - 一个 Service 代码自成一体，可单独交付、单独部署；
   - 通用网络核心（`network.domain` / `network.application`）不依赖任何业务域或业务适配器实现。

2. **Agent Network 自己管理数据库**
   - 使用独立 schema `agent_network`，拥有自己的 Flyway 配置、migration 文件、迁移历史（在 `agent_network` schema 内）；
   - 拥有自己的 DataSource/连接池、repository/SQL 和迁移/重启测试；
   - 不复用 `core/adapters/postgres` 的 `PostgresDatabase`，不引用 core 的 `db/migration`，不把网络层表写入 core 的 schema 或 migration；
   - 数据库实例、database、角色与基础权限由部署/私有配置创建；服务运行时只连接并执行自己的 schema migration，不在应用运行时执行 `CREATE DATABASE`；
   - 服务提供自己的部署初始化说明/脚本（如有），部署产物不依赖 core 进程或 core 数据库迁移。

3. **边界与接入顺序**
   - v42 先接入服务端 AgentInstance，再接入本地/外部环境 AgentInstance；
   - 实例通过出站 WSS 与 per-instance 凭据接入；业务数据留在实例侧，网络只持久化目录/连接/命令元数据/传输审计；业务授权/委托归目标 Agent；
   - 审批/确认继续归实例或调用方侧的业务逻辑，不进入网络协议或网络状态；
   - v42 不切 UI、不迁移主目录、不执行生产部署。

## 理由

- **独立交付与部署**：网络服务不应随 core 的构建、发布和数据库迁移节奏发布；独立工程和独立进程才能独立验证、回滚与扩容。
- **数据所有权**：Agent Network 的表和迁移归网络服务自己管，避免两个 bounded context 共享 schema、迁移序列和外键；后续拆独立数据库时不需要改领域/端口。
- **通用性**：网络核心只认 Agent/Topology/Connection/Operation/Event/Audit 等通用契约；业务系统通过 Adapter 接入，不能反向把业务模型或 core 持久化带进网络层。
- **被否掉的方案**：复用 core PostgreSQL 适配器会让网络服务依赖 core 的类路径、migration 与发布节奏，并可能产生跨边界 join/外键；不落持久化无法满足 v42 的持久连接/fencing/幂等/重启恢复验收。

## 后果

- v42 必须在 `services/agent-network` 内新增自己的 PostgreSQL 适配层、Flyway migration、Testcontainers 测试和启动迁移校验；
- 部署必须为 Agent Network 提供 database/role/权限与连接配置，并负责创建数据库实例；服务只负责创建和升级自己的 `agent_network` schema/表；
- 现有 `core/adapters/postgres` 和 core migration 保持不变，不承担网络层表；
- 增加少量部署与运维成本（独立服务、独立数据库角色/迁移），换来独立构建、独立部署和清晰数据边界；
- 后续若拆为独立数据库实例，可以复用同一 schema/migration 与端口，不改变网络契约。
