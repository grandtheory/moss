# v46 · Project Agent 独立迁入 services 并嵌入 Lattice SDK · 需求

> 状态：**已按所有者 2026-12-27 决策重写（Lattice SDK 1.2.0 + core 源码搬入 + 独立构建），所有者 2026-12-27 已确认并进入实现；当前实现完成，待 PR/CI/合并**。本单元是 v44 Project Agent 的结构与依赖改造：不新增用户能力、不改对外契约；把实例入口迁到 monorepo `services/project-agent/`，把运行所需 core 源码搬入该模块使其**完全去除 core Maven 依赖并独立构建**，并用已发布的 Lattice Java SDK v1.2.0（GitHub Packages）承接入网协议，删除 Moss 自研 Gateway 客户端实现。`core` 暂时保留给 `portal` 等模块使用，后续由所有者删除。架构背景：[v44 Project Agent](../v44-project-agent/prd.md) · [v44 技术设计](../v44-project-agent/technical-design.md) · [ADR 0047](../../decisions/0047-project-agent-instance-boundary.md) · [ADR 0049](../../decisions/0049-project-agent-service-self-contained.md)。

## 用户与场景

| 用户 | 场景 | 现在用什么 | 本版之后 |
|---|---|---|---|
| 平台 / 实例开发者 | 维护并发布可独立运行的 Project Agent 实例，让它作为 `moss.project-agent` 入网 | Project Agent 在 `core/project-agent/`，依赖 `moss-harness` 等 core Maven 坐标，与 core 同一反应堆；入网协议（WSS、hello、心跳、重连、epoch、catalog/command/event）由 Moss 自研 `GatewayClient` 维护 | Project Agent 位于 `services/project-agent/`，拥有独立 POM 与运行所需源码/资源（从 core 搬入，不引用 core Maven 坐标）；入网通过 `cn.grandtheory:lattice-sdk:1.2.0` 的 `LatticeNode`，Moss 只保留实例业务与 SDK 适配 |
| 现有 Project Agent 调用方（Main Agent / 自动化调用方） | 通过 Agent Network 发现、help、调用 Project Agent 的 14 个 operation 并订阅会话事件 | 依赖 v43/v44 契约：L0/L1 资料、L2 catalog、L3 命令/结果/事件、`/healthz` | 完全不变：同一 `agentType`、同一 14 个 operation、同一事件顺序/重放/重连语义与健康响应 |
| 项目所有者 / 运维 | 部署本地或服务器上的 Project Agent 实例 | 使用 `--agent-*`、环境变量与受保护凭据文件；jar 来自 `core/project-agent/target` | 配置入口、凭据边界、部署目标目录 `/srv/moss/staging/services/project-agent` 不变；构建产物改到 `services/project-agent/target/moss-project-agent-*.jar`，流水线同步更新 |
| 后续清理 core 的所有者 | 最终删除 `core/` | Project Agent 运行时依赖 core 模块，删除 core 会破坏 service | Project Agent 不依赖 core 模块/坐标，可独立构建运行；`core` 当前仅因 `portal` 等暂留（源码暂时重复），删除 core 不再影响 Project Agent |

## 范围

### 做

1. **Project Agent 迁入 `services/project-agent/` 并自包含**
   - 将 `core/project-agent/` 的 `src/main`、`src/test` 与资源整体迁到 `services/project-agent/`；Java 包名保持 `io.github.grandtheory.moss.projectagent`，可执行 jar 主类仍为 `ProjectAgentMain`，artifactId 仍为 `moss-project-agent`（group `io.github.grandtheory`，version `0.1.0-SNAPSHOT`）。
   - 将运行所需 core `src/main` 源码与资源复制到 `services/project-agent/`，保持原包名 `io.github.grandtheory.moss.*`：
     - `core/domain/src/main`（domain）
     - `core/application/src/main`（application）
     - `core/adapters/dsh/src/main`（含 DSH 插件资源；并复用 `web/src/moss-model-router.mjs` 作为 `dsh/` 资源，单一来源仍在 `web/src`）
     - `core/adapters/filesystem/src/main`
     - `core/adapters/postgres/src/main`（含 `db/migration/*.sql`）
     - `core/harness/src/main`（含 `logback.xml`、`tool-catalog.json`）
   - `services/project-agent/pom.xml` 为独立 POM：以 Spring Boot parent 直接管理依赖/构建，不继承 `moss-parent`，不依赖任何 `io.github.grandtheory:moss-*` Maven 坐标；声明 Lattice SDK 及上述源码所需的直接第三方依赖（见技术设计）。
   - `core/pom.xml` 移除 `project-agent` 模块；`core/domain`、`core/application`、`core/adapters`、`core/harness`、`core/portal` 保持不变（暂时保留一份重复源码）；删除 `core/project-agent/` 旧目录及构建/部署脚本/文档中的旧路径引用。
   - 不复制 core 模块既有测试到 service：Project Agent 自身测试整体迁移并重写适配层测试；core 的 domain/application/adapters/harness 测试继续留在 core 直到后续清理（Core 删除时的测试迁移另立单元评估）。
   - 更新 `.github/workflows/ci.yml`（新增独立 service 构建/测试）、`.github/workflows/staging-build.yml`（jar 路径与断言/上传）；`deploy/` 目标路径与启动脚本只引用 jar 文件名，保持不变；`online-build.yml` 只构建 portal，不需要 project-agent 变更。

2. **嵌入 Lattice Java SDK v1.2.0（GitHub Packages）承接入网**
   - `services/project-agent` 通过 Maven 依赖 `cn.grandtheory:lattice-sdk:1.2.0`（仓库 `https://maven.pkg.github.com/grandtheory/lattice`，id `github`；版本固定，不复制/fork SDK 源码，不加 submodule）。
   - 使用 SDK `LatticeNode` Node 模式完成出站 WSS、凭据鉴权（`Authorization: Bearer`）、`hello`/`hello.ack`、心跳、有界重连、`connectionId`/`epoch` fencing、catalog 请求/响应、命令 ack/result/error、事件发布/确认/错误处理。
   - 删除不再需要的自研协议实现：`gateway/GatewayClient`、`JdkWebSocketTransport`、`GatewayTransport`、`GatewaySender`、`GatewayOutbound` 及对应旧协议测试；保留并重写 `catalog/CatalogResponder`、`ops/CommandDispatcher`、`events/EventPublisher`、`health/HealthServer` 为 SDK 适配实现。
   - 依赖获取凭据：本地通过 `~/.m2/settings.xml` 的 server id `github` 提供具备 `read:packages` 的 token；CI 通过仓库 secret（推荐名 `LATTICE_PACKAGES_TOKEN`，PAT 需 `read:packages`）注入，若仓库 `GITHUB_TOKEN` 可读该包则回退使用；**凭据只通过环境变量/受保护文件注入，不写日志、不提交仓库**。

3. **保持 v43/v44 对外契约与运行语义不变**
   - **L0/L1**：`agentType=moss.project-agent`；`description`/`instructions`、`displayName`、`runtimeRef`、`capabilitySummary`/`capabilities`、`metadata` 字段值与 v44 一致，不发送 `listed`。
   - **L2**：固定顺序 14 个 operation 描述符；`sourceRef` 只信任网络层注入的顶层值（原值，不 trim），`SourceRefPolicy` 默认/target 可见集与 `E_FORBIDDEN`/`E_UNSUPPORTED` 语义不变。
   - **L3**：14 个 operation、结果/错误信封、commandId 去重与结果缓存、幂等/deadline、每会话串行、DSH 执行/取消/重启恢复语义不变；利用 SDK v1.2 的 `CommandDecision`/`beforeAck` 表达终态重投仅 result、执行中重投仅 ack（对齐 v44 旧语义）。
   - **事件**：事件先持久化再发送、每流 `sequence` 严格递增、发送失败/重连补发未确认事件、`event_ack` 语义、跨进程重启后持久化重放与 `sinceSeq`/`Last-Event-ID` 续传不变）；实时与回放统一经 `LatticeNode.publish`。
   - **配置与健康**：现有 `--agent-*`/`MOSS_PROJECT_AGENT_*` 配置入口、受保护凭据文件权限校验、回环 `/healthz` 字段与关闭语义不变；不新增命令行明文凭据。

4. **消费 Lattice SDK v1.2.0 能力（不再改 Lattice 源码）**
   - Lattice SDK v1.2.0 已于 2026-12-27 通过标准流程合并发布（Lattice PR #4，merge commit `744313a`，Publish SDK run `52070726376`；制品 `cn.grandtheory:lattice-sdk:1.2.0` 已上 GitHub Packages）：包含字段原值保真、严格 `event_ack`、`CommandDecision`/`CommandHandler.beforeAck`、完整命令帧校验与 `error` 帧语义、服务端 command 级 error 帧处理。
   - 本单元只消费该制品；如技术设计发现仍需通用 SDK 能力，另行在 Lattice 仓按标准流程立项，不在本仓 fork/patch。

5. **文档、构建与架构守卫**
   - 新增 ADR 0049，记录 Project Agent 自包含迁入 `services/`、去除 core 依赖、嵌入 Lattice SDK 1.2.0 的边界调整，及对 ADR 0047 相关路径/依赖决定的替代关系。
   - 更新 `docs/architecture/overview.md`、`docs/architecture/code-map.md`、`docs/architecture/agent-collaboration/ROADMAP.md` 的目录/依赖/入网客户端描述；更新架构测试/CI 守卫。
   - 提议更新 `.dev-sop/profile.md` 验证命令覆盖 `services/project-agent`（`.dev-sop/` 仅所有者可改，本单元只提议，由所有者确认更新）。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 修改 Lattice 服务端/协议/SDK 源码或仓库 | Lattice 1.2.0 已发布，本单元只消费制品 | 发现通用能力缺口时在 Lattice 仓另立版本 |
| 修改 Agent Network 服务端协议、路由、数据库 schema 或生产 Lattice 服务 | 本单元只替换 Project Agent 实例侧；网络服务已独立为 Lattice 项目 | 网络协议缺陷或新协议版本单独在 Lattice 立项 |
| 删除 `core/`、`core/portal` 或把它们迁入 `services/` | 本单元只让 Project Agent 自包含；core 暂时保留（源码重复），由所有者后续决定删除 | 所有者下令的 core 清理单元 |
| 删除 `services/agent-network` 旧目录或旧 Moss Agent Network 预发/生产配置 | 与 Project Agent 改造无关，保留历史回滚资产 | 所有者确认后续清理单元 |
| 复制 core 模块既有测试类到 service | 本单元搬 main 源码与资源；core 测试仍在 core；Project Agent 自身测试完整迁移并重写适配层测试 | 删除 core 时另立测试迁移单元评估 |
| 修改对外 HTTP/SSE API、14 个 operation、事件类型或错误码 | 对外契约保持不变；调用方不受迁移影响 | 有明确协议需求时另立版本 |
| 改数据库表结构、Session/Task/Attention 业务模型或 DSH 运行时行为 | 沿用搬入源码的既有语义，不重写 DSH | 由对应业务版本决定 |
| 新前端页面、CLI 子命令、配置 UI 或新语言 SDK / MCP / CLI 适配器 | 本单元是结构与依赖改造，无新增用户界面/能力 | 单独的用户能力版本 |
| 引入 Grant/跨 Principal 授权或改变 `sourceRef` 安全模型 | 沿用 v44 边界，权限模型另立单元 | 后续授权单元 |
| 提交 Maven 二进制、token 或把 SDK 源码复制进 Moss | 公开仓不含密钥/二进制制品；SDK 通过 GitHub Packages 获取 | 发布策略调整时另行确认 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/project-agent/**` → `services/project-agent/**`（Project Agent 自身源码/测试/资源整体迁移 + core main 源码复制） | **是（Project Agent 唯一源码家；core 暂时重复）** | Project Agent 构建/测试/运行；后续 core 清理 |
| `core/pom.xml`（移除 `project-agent` 模块；其它 core 模块保持不变） | **是** | core 全部模块、CI |
| `.github/workflows/ci.yml`、`.github/workflows/staging-build.yml`（独立 service 构建、SDK 凭据注入、jar 路径） | **是（CI/发布流水线）** | CI、预发构建 |
| `services/project-agent/pom.xml`（独立 POM、Lattice SDK 依赖、GitHub Packages 仓库、资源） | **是（独立构建入口）** | 本地/CI 构建、下游部署 |
| `services/project-agent` 的 Gateway 适配层、`EventPublisher`、`CommandDispatcher`、`CatalogResponder`、`HealthServer`、`ProjectAgentRuntime` 与对应测试 | 否（模块内） | Project Agent 运行与测试 |
| `docs/versions/v46-project-agent-sdk/**`、`docs/decisions/0049-*.md`、`docs/architecture/overview.md`、`docs/architecture/code-map.md`、`docs/architecture/agent-collaboration/ROADMAP.md` | **是（架构权威）** | 所有开发者与后续版本 |
| 架构测试（`ProjectAgentArchitectureTest` 等）与 CI 守卫 | **是** | 全仓架构边界 |
| `.dev-sop/profile.md`、`.dev-sop/audit.md`（验证命令补充 `services/project-agent`） | **是（仅所有者可改）** | 所有开发者；agent 只提议，不修改 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 对应用例 |
|---|---|---|---|
| A1 | 目录与独立构建迁移完成：`services/project-agent` 含 Project Agent 源码/测试/资源与搬入的 core main 源码/资源；`core/project-agent` 不存在；service POM/依赖树无任何 `io.github.grandtheory:moss-*` core 坐标；`mvn -B -ntp -f services/project-agent/pom.xml verify` 可独立从干净检出通过；CI/staging-build 使用新路径 | `test ! -d core/project-agent`；`grep` 无 core 坐标依赖；`mvn -B -ntp -f services/project-agent/pom.xml verify` 通过；`mvn dependency:tree` 除根节点 `io.github.grandtheory:moss-project-agent` 外无 `io.github.grandtheory:moss-*` 制品；CI 通过 | T1 |
| A2 | 入网切换到 Lattice SDK 1.2.0：Moss 无自研 WSS/协议实现；`cn.grandtheory:lattice-sdk:1.2.0` 从 GitHub Packages 解析；`LatticeNode` 完成 hello/心跳/重连/epoch fencing/catalog/command/event | 源码无 `GatewayClient`/`JdkWebSocketTransport` 等旧类；POM 固定版本/仓库与凭据配置正确；SDK 假传输与真实 loopback WSS 测试通过 | T2 |
| A3 | L0/L1/L2 契约零回归：hello 字段、capabilitySummary/capabilities、metadata、14 个 operation 描述符与 `sourceRef` 可见性策略与 v44 一致 | 对照 v44 契约测试/快照断言；catalog 过滤/错误码；架构测试通过 | T3 |
| A4 | L3 operation 与命令语义零回归：14 个 operation、结果/错误信封、幂等与 commandId 去重、deadline、取消/恢复与并发约束不变；SDK 1.2 pre-ack 决策对齐终态/在途重投 | 迁移后的 operations/turn/audit 测试通过；`CommandDispatcher` 适配测试覆盖 `resultOnly`/`ackOnly`/`ackAndHandle`、畸形帧 `error`、afterResult 与结果超限 | T4 |
| A5 | 事件与重放零回归：先持久化、每流 sequence 递增、严格 `event_ack`、断线补发、跨进程重启持久化重放与游标续传不变；实时/回放统一走 `publish` 无倒序 | EventPublisher/事件存储/真实 WSS 测试通过；重连/重启/订阅重放断言通过；SDK pending 上限差异已记录 | T5 |
| A6 | 配置、健康与安全边界零回归：原 `--agent-*`/`MOSS_PROJECT_AGENT_*` 可解析、受保护凭据文件规则、回环 `/healthz` 响应不变（gateway URL 回环判定/省略路径归一按已接受差异对齐 SDK，见技术设计兼容性表）；token 不进入日志/错误/仓库 | Config/Catalog/Health/安全测试通过；健康端点断言 | T6 |
| A7 | 真实端到端验收通过：真实 Lattice Agent Network（预发或本地等价）+ PostgreSQL + 确定性假 DSH，SDK 入网完成 v44 T9 关键链路（发现、describe、help、命令、事件、重放、取消/重启恢复） | 本地/预发 E2E 全部通过（本地真实 Lattice 服务 + `ws://` loopback；`wss://` 配置校验与 SDK 传输测试通过，真实 wss 端点运行待预发/部署环境复核）；证据脱敏 | T7 |
| A8 | 文档、架构守卫与循环审计通过：ADR 0049 与架构图/代码地图/ROADMAP 更新；链接检查、编号检查、`services/project-agent` 与 core 全量 verify、循环审计无 blocker/high；`.dev-sop` 提议已交付所有者 | `python3 scripts/check_docs.py`、`python3 scripts/next_number.py`、`mvn -B -ntp -f services/project-agent/pom.xml verify`、`mvn -B -ntp -f core/pom.xml verify`、`skmr skill invoke lijinzhao/code-audit`、CI 绿 | T8 |

## 依赖与前置

- **Lattice SDK 制品（已就绪）**：`cn.grandtheory:lattice-sdk:1.2.0`，2026-12-27 合并（`grandtheory/lattice` PR #4，merge commit `744313a`）并发布到 GitHub Packages（Publish SDK run `52070726376`）。消费需 `read:packages` token；发布仓 URL `https://maven.pkg.github.com/grandtheory/lattice`。
- **Moss v44 实现与契约**：当前 `core/project-agent`、v43/v44 契约测试已存在；本单元迁移并重构适配层。
- **core 暂留**：`core/domain`、`core/application`、`core/adapters`、`core/harness`、`core/portal` 保留，源码与 service 暂重复；后续删除由所有者决定。
- **T7 部署环境**：本地 E2E 使用 `ws://` loopback 与真实 Lattice server；真实 `wss://` 端点需在预发/部署环境复核（配置校验与 SDK 传输已覆盖）。
- **CI 凭据**：Moss GitHub Actions 需要能读 `grandtheory/lattice` GitHub Packages；推荐仓库 secret `LATTICE_PACKAGES_TOKEN`（`read:packages`），本地用 `~/.m2/settings.xml`；secret 配置由所有者完成，不入库/不打印。
- **环境**：JDK 25 + Maven 3.9+；PostgreSQL Testcontainers（Docker）；Node 24 用于既有 web/render 测试与 E2E；预发/生产域名 `lattice.staging.skillmasterai.com` / `lattice.skillmasterai.com` 可用。
- **编号**：v46 与 ADR 0049（按 `python3 scripts/next_number.py` 实际检查为准）；v45 工作区未提交，不与 v45 抢同一共享文件。
