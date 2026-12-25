# v42 · Agent Network 独立部署与运行配置

> 状态：实现配套说明（2026-12-25）。技术设计：[technical-design.md](technical-design.md) · Gateway 契约：[gateway-protocol.md](gateway-protocol.md) · 测试方案：[test-plan.md](test-plan.md)
>
> 本文件只列运行配置键、环境变量与初始化步骤，不包含任何密钥/密码/生产连接串；实际值由私有部署环境注入。

## 1. 前置条件

- JDK 25、Maven 3.9+（构建）；运行时只需 JDK 25 与 PostgreSQL 16 兼容数据库；
- 独立数据库/schema/角色由部署环境提供；服务启动不执行 `CREATE DATABASE`，Flyway 在自己的 `agent_network` schema 中创建/迁移表；
- 若数据库角色没有 `CREATE SCHEMA` 权限，部署初始化脚本先创建 `agent_network` schema 并授权给运行角色；
- 服务不依赖 `core`、Portal、DSH 或任何业务模块进程。

## 2. 构建与启动

```bash
mvn -B -f services/agent-network/pom.xml verify
java -jar services/agent-network/target/moss-agent-network-0.1.0-SNAPSHOT.jar
```

启动时必须提供数据库连接；缺少 `moss.agent-network.db.url` 或迁移失败会直接启动失败（fail fast）并关闭连接池。

## 3. 配置键与环境变量

所有配置前缀为 `moss.agent-network`。

| 配置键 | 环境变量 | 默认值 | 必填 | 说明 |
|---|---|---|---|---|
| `moss.agent-network.db.url` | `MOSS_AGENT_NETWORK_DB_URL` | 无 | 是 | PostgreSQL JDBC URL；数据库需提前存在 |
| `moss.agent-network.db.username` | `MOSS_AGENT_NETWORK_DB_USER` | 无 | 是 | 运行角色 |
| `moss.agent-network.db.password` | `MOSS_AGENT_NETWORK_DB_PASSWORD` | 无 | 是 | 运行角色密码（只从环境注入） |
| `server.port` | `MOSS_AGENT_NETWORK_PORT`（`application.yml` 映射） | `8080` | 否 | 服务 HTTP/WS 端口 |
| `moss.agent-network.gateway-id` | `MOSS_AGENT_NETWORK_GATEWAY_ID` | `gateway-local` | 否 | v42 单 Gateway 注册标识；启动时自注册并清理残留连接 |
| `moss.agent-network.gateway-endpoint` | `MOSS_AGENT_NETWORK_GATEWAY_ENDPOINT` | 空 | 否 | 记录在 `agent_gateways.endpoint`；同进程部署可空 |
| `moss.agent-network.heartbeat-interval-ms` | `MOSS_AGENT_NETWORK_HEARTBEAT_INTERVAL_MS` | `15000` | 否 | 下发给 Agent 的心跳间隔 |
| `moss.agent-network.heartbeat-timeout-ms` | `MOSS_AGENT_NETWORK_HEARTBEAT_TIMEOUT_MS` | `45000` | 否 | 心跳超时；超时关闭连接并写 `HEARTBEAT_TIMEOUT` |
| `moss.agent-network.heartbeat-sweep-ms` | `MOSS_AGENT_NETWORK_HEARTBEAT_SWEEP_MS` | `1000` | 否 | 心跳清扫周期 |
| `moss.agent-network.command-sweep-ms` | `MOSS_AGENT_NETWORK_COMMAND_SWEEP_MS` | `1000` | 否 | 命令 deadline 清扫周期 |
| `moss.agent-network.command-timeout-ms` | `MOSS_AGENT_NETWORK_COMMAND_TIMEOUT_MS` | `30000` | 否 | HTTP 等待结果/默认 deadline |
| `moss.agent-network.admin-token` | `MOSS_AGENT_NETWORK_ADMIN_TOKEN` | 空 | 管理面必需 | 管理面凭据；为空时 `/api/v1/admin/**` 全部 401（fail-closed） |
| `moss.agent-network.allow-anonymous-callers` | `MOSS_AGENT_NETWORK_ALLOW_ANONYMOUS_CALLERS` | `false` | 否 | 显式允许无 token 调用公开 API，得到 `sourceRef=anonymous`；无效 token 不会降级匿名 |
| `moss.agent-network.caller-tokens.<token>` | 通过 YAML/配置中心注入 | 空 | 公开 API 认证时必需 | 静态 token → opaque `sourceRef` 映射；不引入 JWT/JWKS |
| `moss.agent-network.heartbeat-interval-ms` 等 | — | — | — | 以上默认值与 `application.yml` 保持一致 |

调用方 token 示例（`application.yml` 片段；不要在仓库提交真实值）：

```yaml
moss:
  agent-network:
    caller-tokens:
      "<opaque-caller-token>": "caller-a"
      "<another-token>": "skillmaster-console"
```

管理面请求头：`X-Admin-Token: <token>` 或 `Authorization: Bearer <token>`。

## 4. 初始化步骤

1. 准备独立数据库/角色（建议独立 database 或独立 schema 权限），设置第 3 节环境变量；
2. 启动服务，确认日志中 Flyway 在 `agent_network` schema 成功应用 `V1__init.sql`，`GatewayBootstrap` 注册 `gateway-id`；
3. 调用 `POST /api/v1/admin/instances` 创建 AgentInstance 注册记录（`listed=false` 默认；需要公开目录时设 `listed=true`）；
4. 调用 `POST /api/v1/admin/instances/{agentId}/credentials` 颁发一次性实例 token（只返回一次，数据库只存 SHA-256 hash；可在 body 传可选 `expiresAt` ISO-8601 时间，必须晚于当前时间，否则 `E_VALIDATION`）；
5. 实例 Runtime 用 `Authorization: Bearer <instanceToken>` 出站连接 `ws(s)://<host>:<port>/ws/agent-gateway` 并发送 `hello`；
6. 按需通过 `GET /api/v1/admin/gateways`、`GET /api/v1/topology`、`GET /api/v1/admin/audit` 检查状态。

## 5. 健康与就绪

- `GET /actuator/health` 与 `GET /actuator/health/readiness`：数据库可用时 `UP`；
- 服务监听 HTTP 与 WSS 都使用同一个 `server.port`；TLS 由部署层（反向代理/负载均衡）终止；
- 优雅关闭：`server.shutdown: immediate`，SSE 长连接不会阻塞进程退出。

## 6. 安全与边界

- 仓库不包含 `.env`、密钥、生产连接串；凭据/管理 token/调用方 token 只通过私有部署环境注入；
- 实例凭据绑定 `agentId`；管理面独立凭据；入口调用方 token 只派生 opaque `sourceRef`，不做 owner/Grant/委托/业务授权；
- 网络层不保存 args/headers/result/event 正文；事件正文只在 Gateway 进程内回放缓冲（每流最多 10,000 条），payload 与 eventId 去重窗口共用该上限，重启丢失；窗口外重复事件返回 `E_CONFLICT`；跨重启事件恢复由实例 outbox 负责；
- 进程内还保存每个 SSE 订阅的游标（按 `subscriptionId` 独立，初始 `subscribe.sinceSeq` 使用已回放最大 sequence；重连后按该订阅游标重发 `subscribe`；游标早于保留窗口时只回放窗口尾部，窗口外缺口在 v42 不由事件流补齐且无扩大窗口配置）和命令结果缓存（LRU 最多 10,000 条，供幂等重放/同步等待终态快速返回）；两者重启后清空，跨重启幂等只保留数据库命令元数据；
- 数据库只保存目录/拓扑、凭据、Gateway、连接、命令路由元数据与传输审计；不保存 args/headers/result/event 正文；保留/归档清理策略由部署运维任务执行（v42 未内置自动清理 job）。
