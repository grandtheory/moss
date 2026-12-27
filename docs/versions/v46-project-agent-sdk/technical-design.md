# v46 · core 共享内核 + services 双服务（portal / project-agent）与 Lattice SDK 1.2.0 · 技术设计

> 输入：[prd.md](prd.md)。本设计把前一版 PR #91 的“core 源码复制进 `services/project-agent`”返工为规范形态：`core/` 只保留共享内核（domain/application/adapters/harness），`services/portal` 与 `services/project-agent` 依赖同一版本 core 制品，Project Agent 继续使用已发布 Lattice SDK 1.2.0（`cn.grandtheory:lattice-sdk:1.2.0`，GitHub Packages）。v44 对外契约见 [outbound-api-contract.md](../v44-project-agent/outbound-api-contract.md)，旧边界见 [ADR 0047](../../decisions/0047-project-agent-instance-boundary.md)，SDK 1.2 适配与兼容性差异沿用 [ADR 0049](../../decisions/0049-project-agent-service-self-contained.md)（其复制/零 core 坐标与资源映射部分由本版 [ADR 0050](../../decisions/0050-core-shared-kernel-and-two-services.md) 取代）。

## 架构

### 目录与依赖边界

```text
core/                            共享内核（Maven 多模块，不产出可部署入口）
  pom.xml                        parent `io.github.grandtheory:moss-parent:0.1.0-SNAPSHOT`（parent=Spring Boot 4.1.1）
  domain/                        `moss-domain`：纯模型
  application/                   `moss-application`：用例 + 端口
  adapters/                      `moss-adapters`（pom）→ dsh / filesystem / postgres
  harness/                       `moss-harness`：MossAssembly、MossConfig、MossWebControl、DshWebHost 等组合根库

services/                        可独立部署的服务
  portal/                        服务端 Moss：原 core/portal 整体迁入，`moss-portal` 可执行 jar（Spring Boot）
  project-agent/                 本地 Project Agent：`moss-project-agent` 可执行 jar（Spring Boot）
  agent-network/                 历史网络服务（已迁 Lattice；本版不改）
```

- `core/pom.xml` `<modules>` 收敛为 `domain`、`application`、`adapters`、`harness`；移除 `portal` 模块，`core/portal` 不再存在。
- `core/portal/**` 整体迁到 `services/portal/**`，包名 `io.github.grandtheory.moss.portal` 与主类 `MossPortalApplication` 不变；`templates/portal/**`、`static/**`、`application.yml` 原样随迁；`PortalArchitectureTest` 随测试迁移。
- `services/project-agent/**` 删除前一版搬入的 core 源码与资源副本（`io/github/grandtheory/moss/{domain,application,adapter,harness}` 与 `src/main/resources/**`，共 272 个文件/约 2.43 万行与 core 逐字节相同），只保留 `ProjectAgentMain`、`ProjectAgentRuntime`、`projectagent/**` 适配层、服务自身测试与 POM。
- 依赖方向：
  - `services/portal → core` 的 `moss-harness`/`moss-application`（及其传递的 domain/adapters），不依赖 `moss-project-agent`/`services/agent-network`；
  - `services/project-agent → core` 的 `moss-harness`/`moss-application`/`moss-domain`（传递 adapters）+ `cn.grandtheory:lattice-sdk:1.2.0`，不依赖 `moss-portal`/`services/agent-network`；
  - `core` 不依赖任何 `services/*`；
  - 由 `core/harness/.../arch/ArchitectureTest`（core 内无循环与内层方向）、`services/portal/.../PortalArchitectureTest`（内层不反向依赖 portal）、`services/project-agent/.../arch/ProjectAgentArchitectureTest`（内层不依赖 `projectagent`/Lattice SDK、`projectagent` 不依赖 portal、legacy Gateway 已删）守门；服务间依赖由独立 Maven 工程/classpath 与 CI 布局/POM 检查约束（`core` 无 `services/*` 依赖、两服务互不依赖；`core/portal`、`core/project-agent` 与 service 内 core 源码/资源目录均不存在）。

### Maven 模块与制品

| 目录 | artifactId | packaging | parent | 主要依赖 |
|---|---|---|---|---|
| `core/pom.xml` | `moss-parent` | pom | Spring Boot `4.1.1` | dependencyManagement 管理 `moss-*` 版本 |
| `core/domain` | `moss-domain` | jar | `moss-parent` | 无运行时依赖 |
| `core/application` | `moss-application` | jar | `moss-parent` | `moss-domain`、`slf4j-api` |
| `core/adapters/dsh` | `moss-adapter-dsh` | jar | `moss-adapters` | `moss-application`、jackson、resources 含 `dsh/moss-tool-guard.mjs` + `dsh/moss-model-router.mjs`（POM 从 `web/src` 映射） |
| `core/adapters/filesystem` | `moss-adapter-filesystem` | jar | `moss-adapters` | `moss-application` |
| `core/adapters/postgres` | `moss-adapter-postgres` | jar | `moss-adapters` | `moss-application`、spring-jdbc、HikariCP、postgresql、Flyway；resources 含 `db/migration/V1..V14` |
| `core/harness` | `moss-harness` | jar | `moss-parent` | application + 三个 adapter + logback；resources 含 `logback.xml`、`tool-catalog.json` |
| `services/portal` | `moss-portal` | jar（可执行） | Spring Boot `4.1.1` | `moss-harness:${moss.version}`、`moss-application:${moss.version}`、Spring Boot starters（web/security/oauth2-client/thymeleaf/websocket） |
| `services/project-agent` | `moss-project-agent` | jar（可执行） | Spring Boot `4.1.1` | `moss-harness:${moss.version}`、`moss-application:${moss.version}`、`moss-domain:${moss.version}`、`lattice-sdk:1.2.0`、既有直接第三方依赖 |
| `services/agent-network` | `moss-agent-network` | jar（可执行） | 独立 POM | 保持不变 |

- 版本属性：两服务与 core 同版本 `0.1.0-SNAPSHOT`；服务 POM 用 `<moss.version>0.1.0-SNAPSHOT</moss.version>` 声明 core 依赖；core 发布/版本升级时同步修改。
- 制品获取（Q1）：**本版不新增 GitHub Packages `moss-*` 发布 workflow**。所有构建流程按顺序执行 `mvn -B -ntp -f core/pom.xml install -DskipTests`，把 `moss-parent`、`moss-domain`、`moss-application`、`moss-adapters`、`moss-adapter-{dsh,filesystem,postgres}`、`moss-harness` 安装到当前 Maven 本地仓库；随后两个服务各自以独立 Maven 调用解析同一版本制品。`services/project-agent` 仍需从 GitHub Packages 解析 `lattice-sdk:1.2.0`（仓库 id `github`，本地 `~/.m2/settings.xml` / CI `LATTICE_PACKAGES_TOKEN`，沿用 v46 已验证配置）；`portal`/core 本身不再需要 packages 凭据。独立发布 core 制品到 GitHub Packages 留待后续发布单元。
- `services/project-agent/pom.xml` 不再继承 `moss-parent`，不改 Spring Boot parent；其 `<resources>` 删除 `web/src/moss-model-router.mjs` 映射（`moss-adapter-dsh` 的 POM 已有同一映射并打入 jar）；`src/main/resources` 副本删除，资源由 core 依赖 jar 提供：
  - `db/migration/*.sql` → `moss-adapter-postgres` jar，`PostgresDatabase.open` 仍使用 `classpath:db/migration`；
  - `dsh/moss-tool-guard.mjs`、`dsh/moss-model-router.mjs` → `moss-adapter-dsh` jar（`DshToolGuardPlugin.RESOURCE`/`DshModelRouterPlugin.RESOURCE`）；
  - `logback.xml`、`tool-catalog.json` → `moss-harness` jar（`StaticToolCatalog` 用 `/tool-catalog.json`）。
  - 风险与回退：Spring Boot 可执行 jar 的嵌套依赖 jar 需能被 Flyway/类加载器正确枚举；实现时用打包后 jar + 真实 PostgreSQL 验证迁移与资源加载。若 Flyway 无法扫描嵌套 jar，允许在 `spring-boot-maven-plugin` 配置中对 `moss-adapter-postgres`/`moss-adapter-dsh`/`moss-harness` 加 `<requiresUnpack>`（仅解包依赖 jar，不复制源码/资源），或等价 classpath 方案；若 `logback.xml` 不被 Spring Boot 从依赖 jar 自动发现，同样用 `requiresUnpack`/显式资源定位解决，不把资源复制回 service。
- `services/portal/pom.xml`：独立 POM，parent `org.springframework.boot:spring-boot-starter-parent:4.1.1`，`groupId=io.github.grandtheory`、`artifactId=moss-portal`、`version=0.1.0-SNAPSHOT`；`<properties>` 设 `java.version=25`、`archunit.version=1.5.1`、`moss.version=0.1.0-SNAPSHOT`；依赖 `moss-harness`/`moss-application`（版本 `${moss.version}`）与原有 Spring Boot 依赖；`spring-boot-maven-plugin` 配置 `mainClass=io.github.grandtheory.moss.portal.MossPortalApplication`，确保产物仍为 `moss-portal-0.1.0-SNAPSHOT.jar`。

### Portal 迁移

- 迁移方式：`git mv core/portal services/portal`（保留全部源码/测试/资源历史），替换 POM；源码不修改业务逻辑、不改包名/类名/路由/配置键/OAuth2 注册/模板/静态资源/`application.yml`。
- 行为不变的依据：`PortalArchitectureTest`、`MossPortalPropertiesTest`、`HostManagerTest`、`DshCookieJarTest`、`security/*`、`web/*` 等原有测试全量随迁并通过；`MossPortalApplication` 仍为唯一 `@SpringBootApplication` 入口。
- `core` 移除 portal 后，`core/pom.xml` 的 Spring Boot dependencyManagement 仍服务内核模块（`spring-jdbc` 等），不删除 parent；core 模块不依赖 Spring Web/Portal。
- CI/构建/部署路径：
  - `.github/workflows/ci.yml`：`core` verify 后 `mvn -f core/pom.xml install -DskipTests`，再 `services/portal` verify、`services/project-agent` verify、`services/agent-network` verify；保留 core/project-agent PostgreSQL 断言与 isolation probe（`core/pom.xml -pl harness -am ...` 仍有效）；新增 portal surefire 报告非空断言。`setup-java` 的 job 级 `LATTICE_PACKAGES_TOKEN` 保留（供 project-agent 的 lattice-sdk）。
  - `.github/workflows/online-build.yml`：`mvn -f core/pom.xml install -DskipTests` + `mvn -f services/portal/pom.xml clean package -DskipTests`；jar 断言/上传路径改为 `services/portal/target/moss-portal-*.jar`；上传 artifact 名 `moss-online-jar` 不变；不需要 GitHub Packages 凭据。
  - `.github/workflows/staging-build.yml`：先 `mvn -f core/pom.xml install -DskipTests`，再分别构建 `services/portal`、`services/project-agent`、`services/agent-network`；portal/project-agent/agent-network jar 断言路径更新；artifact 名 `moss-portal-jar` / `moss-project-agent-jar` / `moss-agent-network-jar` 不变；保留 job 级 `LATTICE_PACKAGES_TOKEN` 供 project-agent。
  - `staging-deploy.yml`、`online-deploy.yml` 与 `deploy/**` 继续按 artifact 名/文件名消费 jar；部署目标目录、启动脚本、systemd unit 名（`moss-portal.service`、`moss-staging-project-agent.service`）不变；本版不改部署拓扑（staging project-agent 停用另立部署清理单元）。
  - `services/project-agent/README.md` 更新构建步骤（先 `mvn -f core/pom.xml install -DskipTests` 或一次安装，再 service verify）；不再描述“core 源码搬入/零 core 坐标”。
  - 本地开发者也可先运行 `mvn -B -ntp -f core/pom.xml install`（含测试），再运行服务 verify；CI 与打包流程使用 `-DskipTests` 的 install（core 测试另在上一步 verify）。
- 文档与守卫：
  - 新增 `docs/decisions/0050-core-shared-kernel-and-two-services.md`，记录 core 唯一共享内核 + services/portal + services/project-agent、无源码复制、构建消费方式；标记 ADR 0049 中“搬入并复制 core 源码、零 core Maven 坐标、service POM 资源映射、core 暂留重复”由 0050 取代，其余（SDK 1.2、对外契约、兼容性差异、凭据原则）继续有效；`docs/decisions/0049-*.md` 状态补“部分被 0050 取代”。
  - 更新 `docs/architecture/overview.md` §5、`docs/architecture/code-map.md` 目录与依赖图、`docs/architecture/agent-collaboration/ROADMAP.md`、`README.md` Layout、`docs/README.md`（如需）与 `services/project-agent/README.md`；`scripts/check_docs.py` 已扫描 `services/`，无需改逻辑。
  - `.dev-sop/profile.md`/`audit.md` 仅提议（由所有者更新）：命令表与 `audit.md` 第 6 关增加 `mvn -B -ntp -f core/pom.xml verify`、`mvn -B -ntp -f core/pom.xml install -DskipTests`、`mvn -B -ntp -f services/portal/pom.xml verify`、`mvn -B -ntp -f services/project-agent/pom.xml verify`，说明先安装 core 再构建服务；环境说明补充 GitHub Packages `read:packages` 凭据仅 project-agent 使用；并更新 `audit.md` 中“本仓目前只有 core”的过时说明。
  - `ProjectAgentArchitectureTest` 保留现有规则（内层不依赖 `projectagent`/Lattice SDK、legacy Gateway 已删、project-agent 不依赖 portal）；新增 CI 布局/POM 检查：`test ! -d core/portal`、`test ! -d core/project-agent`、`services/project-agent/src/main/java/io/github/grandtheory/moss/{domain,application,adapter,harness}` 不存在、`services/project-agent/src/main/resources` 不存在，core 各 POM 不含 `services/` 或 `moss-portal`/`moss-project-agent`/`moss-agent-network`，portal 与 project-agent POM 互不依赖；`PortalArchitectureTest` 保留“内核不反向依赖 portal”。

### 组件职责与旧→新映射（Project Agent）

沿用前一版 v46 的 Lattice SDK 1.2 适配，不在本版改动适配层实现（仅删除源码副本并改为依赖 core 制品）：

| 旧实现（`core/project-agent`） | 落点（`services/project-agent`） | 说明 |
|---|---|---|
| `gateway/GatewayClient`、`JdkWebSocketTransport`、`GatewayTransport`、`GatewaySender`、`GatewayOutbound` | **删除**，由 `cn.grandtheory.lattice.sdk.node.LatticeNode` + SDK `JdkWebSocketTransport` + `CredentialProvider.staticToken` 承接 | SDK 独占 WSS、Bearer 鉴权、hello/心跳/重连/退避、epoch fencing、catalog/command 帧校验与 ack/result/error、事件发送/`event_ack`/pending 补发 |
| `ProjectAgentRuntime` | 组装 `LatticeNode.Builder`；`gateway/ProjectAgentProfile` 构造 `AgentProfile` | 关闭顺序保留：命令收口→DSH 轮次→`node.close()`→存储/健康 |
| `CatalogResponder` | 实现 SDK `CatalogHandler`，返回 `List<OperationDescriptor>` | 14 个描述符与顺序、`sourceRef` 可见性、错误语义保持 |
| `CommandDispatcher` | 实现 SDK `CommandHandler`（含 `beforeAck`） | `CommandDecision` 对齐终态/在途重投；策略/缓存/deadline/operation 执行/afterResult 保留；`ACK_AND_HANDLE` 预留与缓存计数规则见下 |
| `EventPublisher` | 实现 SDK `EventReplayHandler`，经 `LatticeNode.publish` 发送 | 事件存储/投影/顺序/hold/重启游标保留；SDK 管 pending/`event_ack`/重连补发 |
| `HealthServer` | 依赖 `LatticeNode` 的 `isEstablished()`/`connectionId()`/`epoch()` | `/healthz` 字段、回环绑定、200/503 规则不变 |
| `SourceRefPolicy`、`ProjectOperationCatalog`、`OperationOutcome`/`OperationException`、`ErrorCodes`、`EventProjector`、`EventRecorder`、`ProjectAgentOperations`、`turns/*` | 随 Project Agent 迁移 | 业务语义与错误模型不变 |
| `ProjectAgentConfig` | 配置入口/凭据安全语义不变；gateway URL 回环判定与路径归一对齐 SDK | 省略路径归一为 `/ws/agent-gateway`；`ws://` 仅认 `localhost`/四段 `127.*`/`::1`（不再 DNS 解析），见兼容性差异 |
| core 搬入的 `domain`/`application`/`adapters`/`harness` 源码与资源 | **不再复制**；由 `services/project-agent` 依赖 core 制品 jar | 与 `core` 单一来源一致；本版不改 core 业务语义 |

### Project Agent 运行时装配（沿用 v46 适配）

`ProjectAgentRuntime.start(ProjectAgentConfig)`（及测试注入 SDK `WebSocketTransport`、重连/握手参数）：

1. 打开 `MossAssembly`、解析 Principal、注册 `moss.project-agent/TODO` 策略、确保 MAIN 会话、`SessionRecovery` 先恢复补终态。
2. 构造 `EventProjector`、`EventPublisher`、`EventRecorder`、`SessionTurnRunner`、`ProjectAgentOperations`、`CatalogResponder`、`CommandDispatcher`。
3. `ProjectAgentProfile.build(config, identity)` 构造 SDK `AgentProfile`：`agentId`、`agentType=moss.project-agent`、`runtimeRef`、`displayName`（空则 `"Project Agent · " + principalId`）、`description`/`instructions`、`protocolVersion=v1`、`catalogVersion=v1`、`capabilitySummary`（`domains=project,session,todo`、`project/session/todo/streaming=true`、`operations=ProjectOperationCatalog.names()`）、同值 `capabilities`、`metadata={packageVersion:"0.1.0", domains:"project,session,todo"}`；不发送 `listed`。
4. `LatticeNode.builder()`：`gatewayUrl`、`CredentialProvider.staticToken(agentToken)`、`profile`、`catalogHandler(catalogResponder)`、`commandHandler(dispatcher)`、`eventReplayHandler(publisher)`、`reconnect(1s, 30s, true)`、`handshakeTimeout(10s)`、`maxBufferedEvents(10_000)`；生产默认 `JdkWebSocketTransport`，测试注入 SDK `WebSocketTransport` 假实现；`publisher.bind(node::publish)` → 启动 `HealthServer` → `node.start()`。
5. `close()`：`closing=true` → `dispatcher.beginShutdown()`/`awaitIdle(grace)` → `assembly.server().close(grace)` → `turnRunner.awaitIdle(grace)` → `node.close()` → `assembly.close()` → `healthServer.close()`。
6. `ProjectAgentRuntime.node()` 暴露 `LatticeNode` 供健康/测试断言。

### 事件适配（`EventPublisher implements EventReplayHandler`）

- **发送通道**：`EventReplayHandler` 只接收 `SubscribeRequest` 并检查 `EventReplaySink.isCancelled()`，**不调用 `sink.send`**；实时与回放统一经 `LatticeNode.publish(StreamEvent)` 进入 SDK 的序列校验/去重/pending/`event_ack`/重连补发，避免重连时倒序。
- `EventPublisher.EventSink { void publish(StreamEvent event); }`（运行时 `node::publish`，测试可注入记录器/抛异常假实现）。
- `StreamState` 保留 `lock`/`sendLock`/`heldEventIds`/`baselineSeq`/`sentSeq`/`replayPending`/`drainPending`/`drainWorker`；不再维护 `ackedSeq`/`inFlightSeq`/`onConnected`/`onDisconnected`/`onEventAck`。
- `prepare`/`onEvent`/`hold`/`release` 语义不变：`onEvent` 以事件存储为顺序来源触发 `drainLocked`；`replayPending` 时等待首个订阅游标，不提前发送更高 seq。
- `drainLocked`：`events.listAfter(sessionId, sentSeq, 200)`；跳过 `<=sentSeq`、遇 `heldEventIds` 停止、投影异常/空跳过并推进；发送前按旧完整帧预算预检（`MAX_FRAME_BYTES=262144`，`connectionId` 256 字符上界、`epoch=Long.MAX_VALUE`），超限/不可序列化记录并跳过并推进 `sentSeq`；否则构造 `StreamEvent` 调用 `sink.publish`。`publish` 入 SDK pending 视为已入队（无论当前是否已连接）并推进 `sentSeq`；抛运行时异常（SDK 典型 `IllegalArgumentException`：重复 eventId/非递增 sequence/帧超限，或传输状态异常）记录日志并停止本轮、不推进。
- `replay(SubscribeRequest, EventReplaySink)`：按旧 `subscribe` 状态机（`effectiveRequested = min(max(0, sinceSeq), latest)`；`replayPending` 重置/否则 `start=max(effectiveRequested, sentSeq)`），每批/每条检查 `sink.isCancelled()` 与 `heldEventIds`；通过 `sink.publish` 同通道发送并推进 `sentSeq`；取消或异常立即停止；结束时若未取消推进到 `min(start, latest)`。
- 断线/重连：SDK 在 `hello.ack` 后按插入顺序补发 pending（含实时与回放经 `publish` 的事件）；SDK `event_ack` 严格校验 sequence/当前连接代际；Moss 不再发送/处理 `event_ack` 状态。订阅游标推进到 `sentSeq` 之后时，`replay` 从持久化事件存储读取缺失区间。
- 内存/驱逐边界：SDK 每流 buffer/pending 受 `maxBufferedEvents=10_000` 限制（与 Gateway 窗口一致），超窗 oldest 从 SDK pending 驱逐且 `publish` 拒绝重复 eventId/非递增 sequence；被驱逐的旧事件本进程内不再由 SDK 重发，也**不会**被 `EventPublisher.replay` 以低于 `sentSeq` 的游标从 DB 补发；跨进程重启后新 SDK buffer 可再经 `subscribe` 尝试从 DB 重放，但 Gateway 已接受更高 seq 时仍以 sequence conflict 拒绝（已知边界）。

### 命令适配（`CommandDispatcher implements CommandHandler`）

SDK 1.2 在 `CommandHandler.beforeAck(NodeCommandRequest)` 返回 `CommandDecision`，再由 SDK 执行 ack/handle/result；`CommandDispatcher` 据此对齐 v44 语义：

- **`beforeAck(request)`**（worker 线程，SDK 已完成协议帧校验；不执行副作用）：
  1. `shuttingDown` → `resultOnlyCounted` 返回失败 `E_UNAVAILABLE`（无 ack，有失败 result；计入 `activeCommands`，SDK 发送 result 后执行 `afterResult` 收口）。
  2. 策略检查（未知 operation→`E_UNSUPPORTED`；`SourceRefPolicy.canInvoke` 不可见→`E_FORBIDDEN`）不通过 → `CommandDecision.ackAndHandle()`（保留旧 ack→失败 result）。
  3. 在 `cacheLock` 下 `purgeExpired`，查 `completed`/`inProgress`；缓存 `resultOnly` 分支先 `resultOnlyCounted` 占用 `activeCommands`，释放锁后 `operations.requireLiveIdentity()`：
     - `completed` 同 `(operation, sourceRef)` → 成功缓存 reply `resultOnly`（不 ack、不重新挂业务 `afterResult`、不执行；仅内部计数收口）；活性检查失败映射为失败 `resultOnly`；
     - `completed` 冲突 → `ackAndHandle()`（`handle` 返回 `E_CONFLICT` 不泄漏旧结果）；
     - `inProgress` 同 `(operation, sourceRef)` → `ackOnly()`（只 ack，不 handle/result，不重复执行）；
     - `inProgress` 冲突 → `ackAndHandle()`；
     - 未命中 → `ackAndHandle()`。
  4. 返回 `ACK_AND_HANDLE` 时 `ackAndHandleCounted` 在 `shutdownMonitor` 下 `activeCommands++` 并按 request 身份登记 `admittedRequests`（`IdentityHashMap`），使 close 不会在 ack 与 `handle` 入口之间误判空闲；`beforeAck` 不修改缓存/在途表，并发窗口由 `handle` 二次判定。
- **`handle(request)`**：
  1. 在 `shutdownMonitor` 下消费 admitted 登记（存在则不重复计数且跳过关闭复查，保证已放行命令不被改判 `E_UNAVAILABLE`）；无登记的直接调用则 `activeCommands++` 并复查 `shuttingDown`（已关闭返回失败 `E_UNAVAILABLE`）；返回的 reply 统一包装「执行原 `afterResult`（若有）→ `activeCommands--` 并通知」，由 SDK 在 result 发送尝试后执行，保证 `beginShutdown/awaitIdle` 等到 result 帧发出。
  2. 策略检查 → 在 `cacheLock` 下最终去重（同键 inProgress 等 future；future 保存剥离 `afterResult` 的 reply，避免重复执行；键冲突 `E_CONFLICT`；否则登记 `inProgress` + future）。
  3. `request.deadlineAt()` 已过期返回 `E_TIMEOUT`（retryable=true，不执行）→ `CommandContext` + `operations.invoke`。
  4. 异常经 `CommandErrors.map` 映射为旧 v44 失败 body（`accepted:false, error:<完整 errorMap>, correlationId?`）缓存；成功结果构造 `{accepted:true, result:<payload>, correlationId?}`；按 SDK `result` 帧预算预检（`MAX_FRAME_BYTES - 1024`）超限改为旧 `E_VALIDATION` 消息 + `details.maxFrameBytes=262144` 并缓存。
  5. 缓存 `completed`（LRU 1024、TTL 10min）、移除 inProgress 并完成 future；外层兜底意外异常映射 `E_INTERNAL` 并缓存；成功首次返回 `CommandReply.success(body)`（有 `OperationOutcome.afterResult()` 则 `.withAfterResult`），失败返回 `CommandReply.failure(code, message, retryable, failureBody)`（body 保留 v44 完整 error；SDK 顶层 `error` 为 `{code,message,retryable}`）。
- `commandId`/`correlationId` 长度、类型、缺 `args`、`headers` 非对象、`deadlineAt` 非法等帧级错误由 SDK 1.2 在进入 handler 前返回 `error E_VALIDATION`/`E_CONFLICT`（不 ack、不执行）；适配层保留防御性检查仅用于直接单测。
- `sourceRef` 由 `NodeCommandRequest.sourceRef()` 提供（SDK 原值保真，不 trim）；`headers/args` 内伪造 `sourceRef` 不生效。
- 关闭语义：`beginShutdown()` 置位；`awaitIdle(Duration)` 等 `activeCommands==0`（覆盖从 `beforeAck` 放行 `ACK_AND_HANDLE` 起以及 `RESULT_ONLY` 的缓存/关闭失败结果，直到 SDK 发送 result 并执行包装后的 `afterResult`）；关闭后新命令在 `beforeAck` 返回失败 result（无 ack）；`handle` 关闭复查仅兜底无 admitted 登记的直接调用。

### 目录/Profile/Catalog/健康

- **L2 `CatalogResponder implements CatalogHandler`**：`List<OperationDescriptor> catalog(CatalogRequest request)`；`sourceRef` 取 `request.sourceRef()`（SDK 原值，不 trim；缺失为 null）；`policy.visibleOperations(sourceRef)`；按 `ProjectOperationCatalog.descriptors()` 顺序映射 SDK `OperationDescriptor`；`available=false` 抛 `IllegalStateException("operation catalog unavailable")`，SDK 输出 `error:{code:E_UNAVAILABLE,message:"operation catalog unavailable"}` 并附 `operations: []`。
- **L0/L1**：`ProjectAgentProfile` 用 `AgentProfile.builder(agentId)` 设置字段；hello 与旧 `GatewayClient.sendHello` 逐字段等价（`capabilitySummary`=`capabilities`、metadata 同值、无 `listed`）。
- **健康 `HealthServer`**：构造参数 `LatticeNode`（非 `GatewayClient`）；`gatewayConnected=node.isEstablished()`、`connectionId=node.connectionId()`、`epoch=node.epoch()`（未连接为 null）；其余字段/绑定/200/503/404/405/脱敏不变。
- **配置/凭据**：`agentToken` 仅传 `CredentialProvider.staticToken`；SDK/适配层不打印 token；gateway URL 回环判定与 SDK `UriSafety` 一致（仅 `localhost`/四段 `127.*`/`::1`，不再 DNS 解析），空或 `/` 路径归一为 `/ws/agent-gateway`。

### 兼容性差异（Lattice SDK 1.2.0，2026-12-27 所有者已接受，沿用）

| 场景 | v44 旧行为 | v46 + SDK 1.2 | 影响/处置 |
|---|---|---|---|
| 畸形 command（缺/非法 connectionId/epoch、缺 operation/args、args 非对象、commandId/correlationId >256） | `error E_VALIDATION`/`E_CONFLICT` 不 ack 不执行 | SDK 1.2 返回 `error E_VALIDATION`/`E_CONFLICT`（带 `retryable=false` 等）不 ack 不执行 | 一致；错误帧多 `retryable` 等字段 |
| `headers` 非对象 | 旧实现不校验 headers | SDK 1.2 前置返回 `error E_VALIDATION` 不 ack 不执行 | 更严格；正常 Gateway 发送对象 headers，记录接受 |
| gateway URL `ws://` 回环判定/省略路径 | DNS 解析判断回环、省略路径原样连接 | 配置校验对齐 SDK `UriSafety`（仅 `localhost`/四段 `127.*`/`::1`），空/`/` 路径归一 `/ws/agent-gateway` | `127.1`/解析回环主机需用 `wss://` 或字面回环；记录接受 |
| 非法 `deadlineAt` | 旧先 ack 再 result `E_VALIDATION` | SDK 前置返回 `error E_VALIDATION` 不 ack 不执行 | 正常 Gateway 不产生；记录接受 |
| commandId 终态重投 | 重发缓存 result，不再 ack | `beforeAck` 返回 `resultOnly(cachedReply)`；result 帧 correlationId 用本次请求值（旧用缓存值），body 保留旧 value | 服务端 `onResult` 幂等；记录细微差异 |
| commandId 执行中重投 | ack only | `beforeAck` 返回 `ackOnly()`；极小并发窗口进入 `handle` 则等 future 返回同结果 | 窗口内多一个 result，记录 |
| 关闭窗口新命令 | `error E_UNAVAILABLE` 无 ack | `resultOnly` 失败 `E_UNAVAILABLE`（无 ack/error 帧，有失败 result） | 仅关闭宽限窗口；服务端 onResult 收敛 FAILED；记录 |
| 失败 result 顶层 `error` | `{code,message}` | SDK 顶层 `{code,message,retryable}`；`result.error` 保留 v44 完整字段 | 字段加法；记录 |
| 结果帧大小预算 | ≤256KiB | 适配层按 `MAX_FRAME_BYTES-1024` 预检；SDK 也按 headroom 校验 | 255–256KiB 更早 `E_VALIDATION`；仍不超帧 |
| catalog unavailable | 无 `operations` 键 | SDK 多 `operations: []` + `error` | 字段加法；错误码/消息不变 |
| `event_ack` 校验 | 旧校验事件存在/seq/不越位，不按连接代际 | SDK 严格校验事件存在、整数 seq、当前连接代际、已发送/发送中；非法忽略 | 更严格，正常 Gateway 合法 ack 等价 |
| 重连补发未确认事件 | Moss 按 `ackedSeq` 重发 | SDK 按 per-stream pending 插入顺序重发；上限 10_000，超窗 oldest 驱逐 | 与 Gateway 窗口一致；超窗旧未确认本进程不可补发；记录 |
| `subscribe` 取消/替换 | Moss 维护 subscriptionId | SDK 管理订阅取消/替换/断线/关闭并置 `sink.isCancelled()`；Moss 每批/每条检查 | 行为一致 |
| `StreamEvent` 身份字符串 | 原样携带 | SDK trim `eventId`/`streamId`/`commandId`/`correlationId` | 生成的 id 无空白；记录 |
| fatal close | 4400/4401/4409 | SDK 另将 4403 视为 fatal | 更保守，正常路径无影响 |
| `hello` 阶段 error | 一律 disconnect 重连 | SDK 对 `E_UNAUTHORIZED`/`E_NOT_FOUND` 置 4401 fatal、`E_UNSUPPORTED` 置 4400 fatal；其他重连 | 鉴权/协议错误不再无限重试；记录接受 |

### SDK 1.2.0 已知边界（记录接受，不在本仓 fork/修 SDK）

1. **pending 10k 超窗驱逐**：超窗 oldest 未确认事件本进程内不补发，跨进程 DB 重放受 Gateway 已接受更高 seq 约束；`maxBufferedEvents=10_000` 为接受上限。
2. **重连 flush 与 publish 的时序竞争**：SDK `handleHelloAck` 先置 ESTABLISHED 再获取 `eventLock` 执行 `flushPendingEvents`；若新事件 `publish` 在窗口内先拿到 `eventLock`，新 seq 可能先于 pending 旧 seq 发出，Gateway 对旧 seq 返回 sequence conflict 后 SDK 移除该 pending。概率低但会导致事件缺失；需在 Lattice 仓库另立版本修复。
3. **flushPendingEvents 同步发送**：SDK 在传输接收线程同步逐条重发并持有 `eventLock`；大积压/慢链路可能阻塞心跳 ack 与其他流发布。
4. **Gateway event error 帧**：SDK 收到 `error`（`frameType=event`）会移除对应 pending，Moss 不自动重试。
5. **hello error fatal**：见兼容性表。

## 数据模型

无新增数据库表/列/Schema/迁移；Moss PG 与 Project Agent PG 的 `db/migration/V1..V14` 文件内容不变（唯一家仍在 `core/adapters/postgres/src/main/resources/db/migration/`，随 `moss-adapter-postgres` jar 提供）。进程内状态沿用 v46 适配：

| 状态 | 位置 | 意图 |
|---|---|---|
| `LatticeNode` 连接/epoch/pending/event buffer | SDK（`cn.grandtheory.lattice.sdk.node`） | 替代旧 Gateway 客户端全部连接与帧协议状态；每流 buffer/pending 受 `maxBufferedEvents` 限制 |
| `StreamState`（`baselineSeq`/`sentSeq`/`replayPending`/`heldEventIds`/drain worker） | `EventPublisher` | DB 为顺序与事实来源的实时/重放调度；`sentSeq` 为已交给 SDK `publish` 的最高 seq |
| `completed`（LRU 1024、TTL 10min）与 `inProgress`（`CompletableFuture<CommandReply>`） | `CommandDispatcher` | commandId 去重、结果缓存、在途等待、`activeCommands`/关闭等待、`admittedRequests` |
| `ProjectAgentProfile` 输出 `AgentProfile` | 构建后交给 SDK | L0/L1 与 capabilitySummary/capabilities/metadata 的 v44 兼容投影 |

Maven 制品/模块关系见「架构 / Maven 模块与制品」表；不新增外部数据或服务端存储。

## 接口

### 外部协议与产品接口（不变）

- Portal：全部 HTTP/WS/SSE 路由、OIDC 登录、Cookie、Host 管理、通知 API、启动页、静态资源、健康端点与 `application.yml` 配置键不变；jar 产物仍为 `moss-portal-0.1.0-SNAPSHOT.jar`，部署 unit `moss-portal.service`、目标目录 `/srv/moss/prod` / `/srv/moss/staging` 不变。
- Project Agent：Lattice Gateway WSS v1 帧、L0/L1/L2、14 个 operation 与事件类型、错误码、`--agent-*`/`MOSS_PROJECT_AGENT_*` 配置、`/healthz`、HTTP/SSE/CLI 调用方均不改；仅沿用上表 SDK 1.2 兼容性差异。
- Lattice 服务端/协议/SDK 不改；`cn.grandtheory:lattice-sdk:1.2.0` 仍从 GitHub Packages 解析（仓库 id `github`）。

### 构建接口（服务与 core）

```bash
# 共享内核：构建 + 测试 + 安装到本地 Maven 仓库（服务构建前置）
mvn -B -ntp -f core/pom.xml verify
mvn -B -ntp -f core/pom.xml install -DskipTests

# 服务端 Moss（原 core/portal）
mvn -B -ntp -f services/portal/pom.xml verify
mvn -B -ntp -f services/portal/pom.xml clean package -DskipTests
# 产物：services/portal/target/moss-portal-0.1.0-SNAPSHOT.jar

# 本地 Project Agent
mvn -B -ntp -f services/project-agent/pom.xml verify
mvn -B -ntp -f services/project-agent/pom.xml clean package -DskipTests
# 产物：services/project-agent/target/moss-project-agent-0.1.0-SNAPSHOT.jar

# 历史网络服务（不变）
mvn -B -ntp -f services/agent-network/pom.xml verify
```

- 服务 POM 的属性/依赖契约：`<moss.version>0.1.0-SNAPSHOT</moss.version>`；`services/portal` 依赖 `moss-harness`、`moss-application`；`services/project-agent` 依赖 `moss-harness`、`moss-application`、`moss-domain` 与 `lattice-sdk:1.2.0`；两者都不声明 core 源码路径。
- 本地凭据契约：`~/.m2/settings.xml` 的 server id `github` 仅 `services/project-agent` 解析 `lattice-sdk` 使用（`read:packages`）；core install 与 portal 不需要 packages 凭据；README 更新说明。

### 模块内接口（随迁移/适配）

```java
public final class ProjectAgentProfile {
    static AgentProfile build(ProjectAgentConfig config, InstanceIdentity identity);
}

public final class EventPublisher implements EventReplayHandler {
    @FunctionalInterface public interface EventSink { void publish(StreamEvent event); }
    public void bind(EventSink sink);
    public void prepare(String sessionId);
    public void hold(String sessionId, String eventId);
    public void release(String sessionId, String eventId);
    public void onEvent(SessionEvent event);
    @Override public void replay(SubscribeRequest request, EventReplaySink sink);
}

public final class CommandDispatcher implements CommandHandler {
    public CommandDispatcher(SourceRefPolicy policy, ProjectAgentOperations operations, Clock clock);
    @Override public CommandDecision beforeAck(NodeCommandRequest request);
    @Override public CommandReply handle(NodeCommandRequest request);
    public void beginShutdown();
    public boolean awaitIdle(Duration timeout);
}

public final class CatalogResponder implements CatalogHandler {
    public CatalogResponder(SourceRefPolicy policy, BooleanSupplier available);
    @Override public List<OperationDescriptor> catalog(CatalogRequest request);
}

public HealthServer(String agentId, int port, BooleanSupplier storesOk,
                    LatticeNode node, BooleanSupplier closing, Instant startedAt);
```

- 删除旧自研 `gateway/GatewayClient`、`JdkWebSocketTransport`、`GatewayTransport`、`GatewaySender`、`GatewayOutbound` 及对应旧协议测试（历史已在 v46 分支完成）；`ProjectAgentRuntime` 暴露 `node()`，测试入口可注入 SDK `WebSocketTransport`、重连/握手参数。
- 本版不新增外部接口；`services/portal` 模块内入口仍为 `MossPortalApplication`；`core` 模块内接口不变（迁移只改模块/制品归属与 POM）。

## 发布与 CI

- `.github/workflows/ci.yml`：保留文档链接、ADR 编号、web/egress/nginx 检查与 Java setup；步骤如下：
  1. `mvn -B -ntp -f core/pom.xml verify`（core domain/application/adapters/harness 测试含 PG）；
  2. `mvn -B -ntp -f core/pom.xml install -DskipTests`（同提交 core 制品安装到本地仓库）；
  3. `mvn -B -ntp -f services/portal/pom.xml verify`（原 portal 测试全绿；Python 断言 `services/portal/target/surefire-reports` 存在且 tests>0、failures/errors/skipped 为 0）；
  4. `mvn -B -ntp -f services/project-agent/pom.xml verify`（含 89 测试与 PG 断言）；
  5. `mvn -B -ntp -f services/agent-network/pom.xml verify`（不变）；
  6. 既有 PostgreSQL 测试断言（core/harness 报告）、project-agent PostgreSQL 断言、isolation probe（`core/pom.xml -pl harness -am package dependency:copy-dependencies`）与 `verify-file-isolation.sh` 均保持并且路径仍有效。
  - job 级 `LATTICE_PACKAGES_TOKEN`（`secrets.LATTICE_PACKAGES_TOKEN || github.token`）继续存在，仅 project-agent 解析 `lattice-sdk` 使用；`permissions` 仍为 `contents: read`、`packages: read`；不写包。
- `.github/workflows/online-build.yml`：`Package the portal` 改为 `mvn -B -ntp -f core/pom.xml install -DskipTests` + `mvn -B -ntp -f services/portal/pom.xml clean package -DskipTests`；断言/上传路径 `services/portal/target/moss-portal-*.jar`；artifact 名 `moss-online-jar`、web/skmr/egress 步骤不变；不需要 GitHub Packages 凭据。
- `.github/workflows/staging-build.yml`：job 级 `LATTICE_PACKAGES_TOKEN` 保留；构建顺序 `core/pom.xml install -DskipTests` → `services/portal/pom.xml clean package -DskipTests` → `services/project-agent/pom.xml clean package -DskipTests` → `services/agent-network/pom.xml clean package -DskipTests`；jar 断言/上传路径更新 portal/project-agent/agent-network，artifact 名不变；skmr/web 步骤不变。
- `online-deploy.yml`、`staging-deploy.yml`、`deploy/online/**`、`deploy/staging/**`：本版不改部署目录/unit/启动脚本；只确认其消费的 artifact 名/文件名为 `moss-portal-*.jar`、`moss-project-agent-*.jar`（不变）。预发仍有 project-agent 部署配置（历史验证），是否停用另立部署清理单元。
- 本地开发说明：`services/project-agent/README.md` 与 `services/portal/README.md`（新增简短说明）记录构建顺序（先 core install 再服务 verify）与 GitHub Packages 仅用于 `lattice-sdk`；不写真实 token。
- 文档与状态：新增 ADR 0050；ADR 0049 标注被 0050 取代的部分；更新 `docs/architecture/overview.md`、`docs/architecture/code-map.md`、`docs/architecture/agent-collaboration/ROADMAP.md`、`README.md` Layout、`docs/README.md`（如需）、v46 PRD/TDD/test-plan；`scripts/check_docs.py` 保持通过；`.dev-sop/profile.md`/`audit.md` 仅提议由所有者更新（补 `core`/`services/portal`/`services/project-agent` 验证命令）。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | 结构归位：`core/pom.xml` 移除 portal、`core/portal` → `services/portal` + 独立 POM、删除 `services/project-agent` core 源码/资源副本 + 依赖 core 制品 `pom.xml`、`core` 模块与资源归属确认 | A1、A2（T1、T2） |
| 2 | 构建/CI/部署路径：`ci.yml`、`online-build.yml`、`staging-build.yml`、README/构建说明、布局检查 | A3、A5（T3、T5） |
| 3 | 回归与打包验证：core/portal/project-agent 全量测试、packaged jar 资源/迁移验证、真实 Lattice + PostgreSQL E2E、既有 SDK 适配/兼容测试回归 | A4、A7（T4、T7） |
| 4 | 文档/ADR 0050/架构守卫/`.dev-sop` 提议、循环审计、PR #91 更新 | A6、A8（T6、T8） |

同一 PR #91 交付；不新增外部服务、不新增数据库迁移、不改部署拓扑。

## 设计决定（C3 已确认，2026-12-27）

1. **Q1 · core 制品获取**：采用“同次构建 `core/pom.xml install` → 服务独立 POM 构建”；本版不新增 GitHub Packages `moss-*` 发布 workflow，独立制品发布另立发布单元。服务构建最终把 core jar 内嵌在各自可执行 jar 的 `BOOT-INF/lib/`，不单独部署 core。
2. **Q2 · 服务目录命名**：迁出目录采用 `services/portal`（与 artifact `moss-portal`、unit `moss-portal.service` 对齐），不采用 `services/moss`。
3. **Q3 · 服务 POM parent**：`services/portal` 与 `services/project-agent` 均以 `org.springframework.boot:spring-boot-starter-parent:4.1.1` 为 parent、显式 `${moss.version}` 依赖 core 制品，不继承 `moss-parent`。
4. **Q4 · 嵌套 jar 资源回退**：允许在 `services/project-agent` 的 `spring-boot-maven-plugin` 对 `moss-adapter-postgres`/`moss-adapter-dsh`/`moss-harness` 使用 `<requiresUnpack>`（不复制源码/资源、不改业务代码）。实现后实测 packaged jar 可直接从依赖 jar 加载迁移/插件/目录资源（T4 真实 PostgreSQL 启动应用 V1..V14），本版未启用 `requiresUnpack`，保留为后续回归回退选项。
5. **沿用已确认**：旧 v46 已确认的 Lattice SDK 1.2.0 适配、兼容性差异接受、实时/回放统一 `publish`、`.dev-sop` 仅提议、CI GitHub Packages 凭据（`LATTICE_PACKAGES_TOKEN`）继续沿用，不重新讨论。
