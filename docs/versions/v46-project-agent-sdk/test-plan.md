# v46 · core 共享内核与 services 双服务归位（含 Lattice SDK 1.2.0）· 测试方案

> 输入：[prd.md](prd.md) / [technical-design.md](technical-design.md)。结果约定：逐项填写「通过 / 失败 / 未执行」并附命令与证据摘要；**未执行不得写成通过**。当前为 PR #91 返工（结构重构）的测试方案；执行结果见 §结果，实现后逐项更新。测试环境按 [`.dev-sop/profile.md`](../../../.dev-sop/profile.md) 环境声明执行。前版“core 源码搬入 service”的测试结果仅作为历史记录，不作为本版证据。

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 core 回归唯一共享内核、无源码副本 | T1 |
| A2 两个服务只依赖 core 发布制品、可独立构建 | T2 |
| A3 Portal 迁出零回归 | T3 |
| A4 Project Agent 去副本后契约与测试零回归（含 SDK 适配） | T4 |
| A5 CI/部署路径正确且无凭据泄漏 | T5 |
| A6 架构守卫与文档自洽（ADR 0050 等） | T6 |
| A7 行为零回归与数据不变 | T7 |
| A8 评审收口与 PR #91 返工 | T8 |

## 用例

### T1 · core 唯一共享内核与无源码副本布局（A1）

- 前置：干净工作区（`git status --short` 只含本单元预期文件，无 `target/`）；C3 已确认 Q1/Q2。
- 步骤：
  1. `test ! -d core/portal && test ! -d core/project-agent`；`services/project-agent/src/main/java/io/github/grandtheory/moss/` 下不存在 `domain`、`application`、`adapter`（含 `adapters`）、`harness` 目录及对应类/资源文件；`services/project-agent/src/main/resources` 不存在（不得创建；core 资源由 core 制品提供）。
  2. 检查 `core/pom.xml` `<modules>` 精确为 `domain`、`application`、`adapters`、`harness`（不含 `portal`/`project-agent`）；检查 `core/domain`、`core/application`、`core/adapters/{dsh,filesystem,postgres}`、`core/harness` POM 不含 `services` 路径或 `moss-portal`/`moss-project-agent` 依赖。
  3. 检查唯一来源：`core/adapters/postgres/src/main/resources/db/migration/V1..V14` 存在；`core/adapters/dsh/src/main/resources/dsh/moss-tool-guard.mjs` 存在且 `core/adapters/dsh/pom.xml` 从 `../../../web/src/moss-model-router.mjs` 映射 `dsh/moss-model-router.mjs`；`core/harness/src/main/resources/{logback.xml,tool-catalog.json}` 存在。
  4. 运行 `mvn -B -ntp -f core/pom.xml verify`：domain/application/adapters/harness 测试全绿（含 `ArchitectureTest`，core 不依赖外层/ProcessBuilder 等既有规则；含 PostgreSQL Testcontainers 用例），BUILD SUCCESS。
  5. 检查 CI 新增布局断言（脚本或 shell）覆盖上述不存在目录（可被 `scripts/check_docs.py` 或独立脚本执行）；运行 `skmr` 外的本地等价命令确认断言对当前树通过、人为检查旧路径不会再出现（不实际改文件）。
- 期望：core 只含共享内核模块；service 无 core 源码/资源副本；core 无 services 依赖；core verify 全绿。

### T2 · 服务依赖 core 制品与独立构建（A2）

- 前置：本地 `~/.m2/settings.xml` 有 server id `github` 的 `read:packages` token（仅 `services/project-agent` 解析 `lattice-sdk` 需要）；JDK 25 + Maven 3.9+；先执行 `mvn -B -ntp -f core/pom.xml install -DskipTests` 安装同版本 core 制品到本地仓库（与 CI/online/staging 一致）。
- 步骤：
  1. 检查 `core` 本地仓库制品：`io.github.grandtheory:moss-parent:0.1.0-SNAPSHOT`（pom）、`moss-domain`/`moss-application`/`moss-adapter-dsh`/`moss-adapter-filesystem`/`moss-adapter-postgres`/`moss-harness`（jar）已安装。
  2. 检查 `services/portal/pom.xml`：parent 为 `org.springframework.boot:spring-boot-starter-parent:4.1.1`、`groupId=io.github.grandtheory`、`artifactId=moss-portal`、`version=0.1.0-SNAPSHOT`、`<moss.version>0.1.0-SNAPSHOT</moss.version>`；依赖含 `moss-harness:${moss.version}`、`moss-application:${moss.version}` 与既有 Spring Boot starters/test 依赖；无 `core/portal` 源码路径/模块引用；`spring-boot-maven-plugin` 主类 `io.github.grandtheory.moss.portal.MossPortalApplication`。
  3. 检查 `services/project-agent/pom.xml`：parent 仍为 `org.springframework.boot:spring-boot-starter-parent:4.1.1`（不继承 `moss-parent`）；artifactId `moss-project-agent`、version `0.1.0-SNAPSHOT`；依赖含同一版本 `moss-harness`/`moss-application`/`moss-domain` 与 `cn.grandtheory:lattice-sdk:1.2.0`（仓库 id `github` URL）；无 `<resources>` 映射 `web/src/moss-model-router.mjs`（由 `moss-adapter-dsh` 提供）；主类 `ProjectAgentMain`。
  4. 从仓库根分别运行 `mvn -B -ntp -f services/portal/pom.xml verify` 与 `mvn -B -ntp -f services/project-agent/pom.xml verify`（不经过 `core/pom.xml` 反应堆）：两者全绿；运行 `dependency:tree` 断言 `moss-*` 版本均为 `0.1.0-SNAPSHOT`、无 `moss-portal` 出现在 project-agent、无 `moss-project-agent` 出现在 portal；project-agent 树含 `cn.grandtheory:lattice-sdk:1.2.0`。
  5. 分别 `clean package -DskipTests` 生成 `services/portal/target/moss-portal-0.1.0-SNAPSHOT.jar` 与 `services/project-agent/target/moss-project-agent-0.1.0-SNAPSHOT.jar`；解包/`jar tf` 断言 `BOOT-INF/lib/moss-harness-0.1.0-SNAPSHOT.jar`、`moss-application-*.jar`、`moss-adapter-*.jar`（project-agent 含 `lattice-sdk-1.2.0.jar`）存在，jar 内无重复的 core class（无 `services/project-agent` 自编译的 `io/github/grandtheory/moss/domain|application|adapter|harness` 类）。
  6. 记录 jar sha256 供 T4/T7 证据使用。
- 期望：core 制品可安装；两个服务 POM 仅依赖 core 制品与各自第三方依赖；独立 verify/package 通过；jar 内容正确、无源码副本。

### T3 · Portal 迁出零回归（A3）

- 前置：T2 已安装 core 制品；Portal 源/测试/资源已从 `core/portal` 整体迁到 `services/portal`。
- 步骤：
  1. 检查 `test ! -d core/portal`、`test -d services/portal`；`git diff --find-renames`/`git status` 确认源码、测试、`templates/portal/**`、`static/**`、`application.yml` 内容未改（仅路径移动与 POM 重写）；包名/主类仍为 `io.github.grandtheory.moss.portal.MossPortalApplication`。
  2. 运行 `mvn -B -ntp -f services/portal/pom.xml verify`：原 Portal 测试全量随迁并通过（`PortalArchitectureTest`、`config/*`、`host/*`、`security/*`、`web/*` 共 23 个测试类）；解析 surefire 报告断言 tests>0、failures/errors/skipped=0（CI 同步断言）。
  3. 检查 `spring-boot-maven-plugin` 打包产物 `moss-portal-0.1.0-SNAPSHOT.jar`，`jar tf` 主类/模板/静态资源/`application.yml` 存在；无参 `java -jar ...` 可启动到配置/端口阶段（不修改环境），确认入口与配置键不变；若本地有安全配置可走既有 Portal 启动脚本（只读检查脚本仍引用 jar 文件名）。
  4. 检查 `.github/workflows/online-build.yml` 构建/断言/上传路径为 `services/portal/target/moss-portal-*.jar` 且先 `core/pom.xml install -DskipTests`；`.github/workflows/staging-build.yml` 同样更新并保留 artifact 名 `moss-portal-jar`。
  5. 检查 `deploy/online/**`、`deploy/staging/**`、`online-deploy.yml`、`staging-deploy.yml` 未因本版改变目标目录、`moss-portal.service`、启动脚本或 jar 文件名约定。
- 期望：Portal 测试与打包入口零回归；CI/部署从新路径产出并消费同名 jar；部署拓扑不变。

### T4 · Project Agent 去副本后契约、SDK 适配与端到端零回归（A4）

- 前置：T2 已安装 core 制品；`services/project-agent` 只保留 `ProjectAgentMain`/`ProjectAgentRuntime`/`projectagent/**`/自身测试；SDK `lattice-sdk:1.2.0` 可解析；Docker/Colima 可用（PostgreSQL Testcontainers）；本地真实 Lattice server jar 与 E2E 脚本路径来自前版 v46。
- 步骤（自动化基线）：
  1. 运行 `mvn -B -ntp -f services/project-agent/pom.xml verify`：原 89 个测试全部保留并通过、0 skipped/failures/errors；含 `ProjectAgentArchitectureTest` 5 条（无循环、内层不依赖 `projectagent`/Lattice SDK、legacy Gateway 已删、project-agent 不依赖 portal）、`ProjectAgentPostgresPersistenceTest` 2（PostgreSQL 16 Testcontainers 持久化/重启/幂等）。
  2. **L0/L1/L2 契约（沿用前版 T2/T3）**：
     - `ProjectAgentConfigCatalogTest` 4：配置多实例描述/instructions/runtimeRef/displayName/长度/URL 校验/凭据 600/CLI 与 env 优先级；`CatalogResponder` 顶层 `sourceRef` 原值（含不可见空白/伪造来源）、默认 5/白名单/`*`/空/不可用；14 描述符顺序与字段。
     - `ProjectAgentLatticeNodeTest`（13）逐字段 hello（`agentId`/`agentType=moss.project-agent`/`protocolVersion`/`catalogVersion`/`description`/`instructions`/`displayName`/`runtimeRef`/`capabilitySummary`/`capabilities` 同值/14 operation 顺序/metadata 含 packageVersion 与 domains/无 `listed`/不含 token）；心跳与超时重连新 epoch；`hello.ack` 非法重连；`hello` error `E_UNAUTHORIZED`/`E_NOT_FOUND`/`E_UNSUPPORTED` fatal；4400/4401/4403/4409 fatal；1013 重连；握手超时/超长 connectionId；catalog/command/subscribe/health；`catalog.response` 的 `connectionId`/`epoch`/`operations`、`available=false` 的 `E_UNAVAILABLE`+`"operation catalog unavailable"`+`operations: []`、缺 `requestId` `E_VALIDATION`；旧 epoch 帧拒绝。
     - `ProjectAgentRealWebSocketTest` 2：真实 loopback TCP/WS（SDK `JdkWebSocketTransport` + `LatticeNode`）握手、catalog/command 往返、断线重连新 epoch、旧 epoch command `E_CONFLICT` 不执行、超 256KiB 入站帧断线重连。
     - `ProjectAgentRuntimeTest` 1：注入 SDK `WebSocketTransport` 验证装配、hello/建连、健康端口与优雅关闭。
  3. **L3 命令与 operation（沿用前版 T4）**：
     - `ProjectAgentOperationsTest` 7、`ProjectAgentTurnTest` 6、`ProjectAgentAuditFixesTest` 38：14 operation 成功/失败/错误信封、`sourceRef` 策略、`session.message.append` 幂等/冲突、会话串行/超时/取消/恢复/INTERRUPTED、产物/工具摘要/事件投影、todo 状态机/越权/审批、事件顺序、结果预算 `details.maxFrameBytes=262144`、缓存重投。
     - `ProjectAgentCommandDispatcherTest` 7、`CommandDispatcherInternalTest` 1、`ProjectAgentLatticeNodeTest` 真实 SDK+真实 `CommandDispatcher` 用例：`beforeAck` 返回 `RESULT_ONLY`/`ACK_ONLY`/`ACK_AND_HANDLE` 与缓存/在途/关闭窗口对齐；终态重投 `resultOnly` 不 ack 不重跑不重挂 afterResult；执行中重投 `ackOnly`；同缓存键换 sourceRef/operation 冲突 `E_CONFLICT`，策略先于缓存；并发窗口 `awaitInFlight` 只执行一次、`withoutAfterResult` 仅剥离业务 afterResult、afterResult 只执行一次；关闭窗口 `resultOnly` 失败计数与 `ACK_AND_HANDLE` admitted 预留、`awaitIdle` 等 afterResult；过期 deadline `E_TIMEOUT` 不执行；失败 result 顶层 error 含 `code/message/retryable` 且 body 保留 v44 完整 error；真实 SDK 假传输畸形成员帧（缺 connectionId/epoch、非法 deadlineAt、非对象 headers）返回 `error E_VALIDATION` 无 ack/result；`afterResult` 释放事件排在 result 之后。
  4. **事件与重放（沿用前版 T5）**：
     - `ProjectAgentEventPublisherTest` 3：重放合并、`publish` 拒绝重试、取消重放、按存储顺序/hold/release/超限跳过。
     - `ProjectAgentAuditFixesTest` 与 `ProjectAgentLatticeNodeTest`：事件先持久化；实时/回放统一 `LatticeNode.publish`；`event_ack` 合法 ack 后重连不重发、伪造/负序/小数/旧代际 ack 忽略且 pending 保留；断线期间 `publish` 入 pending，重连按插入顺序补发（evt-1→evt-2）、已 ack 不重发；订阅重放经 `publish`；`maxBufferedEvents=2` 驱逐边界；`afterResult` 事件顺序；事件帧 `connectionId`/`epoch` 当前代际。
     - `ProjectAgentPostgresPersistenceTest` 2 在 PG16 验证重启后事件/轮次/幂等/标题/已读/todo 持久化与 `SessionRecovery` 补 `TURN_ENDED`；跨进程游标重放由 T4 步骤 6 E2E 验证。
  5. **配置、健康与安全（沿用前版 T6）**：`ProjectAgentConfigCatalogTest` 回环/路径归一（`ws://127.1` 拒绝、`wss://` 接受、空/`/` 路径归一 `/ws/agent-gateway`）；健康 200/503/404/405、`gatewayConnected`/`connectionId`/`epoch` 与 `LatticeNode` 一致、closing/store 失败 503、无 token；`sourceRef` 只认顶层原值（`CatalogRequest.sourceRef()`/`NodeCommandRequest.sourceRef()`），headers/args 伪造无效；hello JSON/health/错误不含 `secret-token`；`ProjectAgentArchitectureTest` 通过。
  6. **打包 jar 资源与真实 E2E**：
     - 用 T2 生成的 jar 无参运行到配置校验错误并退出（不连网关）；解包/启动检查 core 资源可加载：Flyway 迁移来自 `moss-adapter-postgres` jar（真实 PostgreSQL 启动日志/执行后 `flyway_schema_history` 有 V1..V14 且无缺失）、`dsh/moss-tool-guard.mjs`/`dsh/moss-model-router.mjs`/`logback.xml`/`tool-catalog.json` 从 core 依赖 jar 可读；若使用 `<requiresUnpack>` 回退，记录对应依赖与验证结果（Q4）。
     - 本地真实 Lattice server jar + 本地 PostgreSQL 16 独立库 + 新 jar + 假 DSH：运行 `node scripts/acceptance/v44-project-agent-e2e.mjs`（仅更新 jar 路径/证据目录，不改 HTTP/WS 断言）→ PASS 62/0；证据写到 `/private/tmp/moss-v46-acceptance/`（jar/serve sha256、epoch、Flyway、SSE sequence，不打印 token）。
- 期望：89 tests 全通过；SDK 适配/兼容差异断言全部保留；打包 jar 可从 core 依赖 jar 加载迁移/插件/目录资源并完成真实 E2E 62/0；无源码副本。

### T5 · CI、构建流水线与凭据安全（A5）

- 前置：`.github/workflows/{ci,online-build,staging-build}.yml` 与 `deploy/**` 更新完成；本地可读 YAML/脚本。
- 步骤：
  1. 检查 `ci.yml`：core verify → core install `-DskipTests` → `services/portal` verify（含 surefire 断言）→ `services/project-agent` verify → `services/agent-network` verify；保留 core/Project Agent PostgreSQL 断言与 isolation probe（`core/pom.xml -pl harness -am ...`）；job 级 `LATTICE_PACKAGES_TOKEN`（`secrets.LATTICE_PACKAGES_TOKEN || github.token`）保留用于 project-agent 解析 SDK；权限 `contents: read`、`packages: read`；步骤中无打印 token。
  2. 检查 `online-build.yml`：`core/pom.xml install -DskipTests` + `services/portal/pom.xml clean package -DskipTests`；断言/上传路径 `services/portal/target/moss-portal-*.jar`；artifact 名 `moss-online-jar` 不变；无新增 packages 凭据需求。
  3. 检查 `staging-build.yml`：先 core install，再 portal/project-agent/agent-network 三个服务构建；jar 断言/上传路径更新；artifact 名不变；保留 GitHub Packages 凭据仅用于 project-agent。
  4. 检查 deploy 脚本/工作流无旧路径 `core/portal` 现行引用、无本版拓扑变更；`grep -R "core/portal" .github deploy scripts README.md docs/architecture services` 只命中 CI 布局守卫与迁移/历史说明（不把旧路径当现行位置）。
  5. 本地镜像验证（不依赖 GitHub Actions）：按 online/staging 同样命令执行 core install + portal/package + project-agent/package + agent-network/package（跳过测试或带测试），确认产物存在、jar 名/sha 可记录；`python3 scripts/check_docs.py`、ADR 编号、web/egress/nginx render 既有本地检查通过。
  6. 推送后等待 PR #91 CI 绿：验证 `verify` job 各步（含 PG 断言、portal 断言、isolation probe）全部通过；检查日志/PR/仓库无 token（`git diff` 与工作区、证据文件均不含 `ghp_`/`LATTICE_PACKAGES_TOKEN` 值等；仅记录秘密变量名）。
- 期望：四条工作流路径与顺序正确；本地同构构建通过；CI 全绿；凭据零泄漏。

### T6 · 架构守卫、ADR 0050 与文档自洽（A6）

- 前置：实现与文档更新完成；`.dev-sop` 仅提案不直接修改。
- 步骤：
  1. 检查 `docs/decisions/0050-core-shared-kernel-and-two-services.md` 存在且状态/编号正确；`python3 scripts/next_number.py` 结果（ADR 0050 已存在时返回冲突 1/下一个 0051；实施后以实际工具语义记录：占用 0049/0050 后下一个为 0051）；ADR 0049 状态/正文注明复制/零 core/暂留重复部分被 0050 取代、SDK 1.2/契约/兼容差异继续有效；ADR 0047 相关指针/状态一致。
  2. 对照检查 `docs/versions/v46-project-agent-sdk/{prd,technical-design,test-plan}.md`、`docs/architecture/overview.md`、`docs/architecture/code-map.md`、`docs/architecture/agent-collaboration/ROADMAP.md`、`README.md`、`docs/README.md`、`services/project-agent/README.md`、`services/portal/README.md`（新增）：目录树、依赖关系、构建命令、当前状态与仓库一致；无把旧“core 源码搬入/零 core 坐标”写成现行事实；历史版本段保留历史口径；`.dev-sop` 提议在 PR 中列出（`core verify/install` + portal/project-agent verify 命令）。
  3. 运行 `python3 scripts/check_docs.py` 退出 0；`git status` 无 `target/`/生成物/密钥/token；检查文档链接/路径（含 `docs/README.md` 权威说明）。
  4. 检查架构守卫：`ArchitectureTest`（core）、`PortalArchitectureTest`（portal 移到 services/portal 后仍断言内核不依赖 portal、无循环）、`ProjectAgentArchitectureTest`（project-agent 不依赖 portal、内层不依赖 SDK、legacy gateway 不存在）、CI 布局与 POM 依赖检查均通过。
  5. 提交前检查 PR 五节（改了什么/关卡清单/证据/没做什么/已知问题）与 `.dev-sop` 提议内容齐全。
- 期望：ADR/文档/架构守卫与实现一致；链接/编号/布局检查通过；`.dev-sop` 仅提议。

### T7 · 行为零回归与数据不变（A7）

- 前置：T1–T4 执行完成；可比较提交前基线（`65a4800` 前一版实现）与工作区。
- 步骤：
  1. 比对数据库迁移：`git diff` 检查 `core/adapters/postgres/src/main/resources/db/migration/V1..V14` 文件内容/哈希完全不变（相对迁移前基线）；Moss PG 与 Project Agent PG schema/数据不变。
  2. 检查业务语义：`git diff -M -- core/domain core/application core/adapters core/harness services/portal` 无业务逻辑修改（仅 `git mv`/路径与 POM/资源归属）；`services/project-agent` 的 `projectagent` 源码与既有测试无逻辑修改（仅 POM/删除副本/必要时 `<requiresUnpack>` 打包配置）；若为资源加载/打包做极小源码调整须评审确认无行为变化并记录。
  3. 对照 T4 自动化测试与 E2E 62/0 结果：Portal 外部路由/OIDC/Cookie/Host/通知/健康行为不变；Project Agent 14 operation、错误码、事件/幂等/重放/配置/健康与已接受 SDK 兼容差异均通过；迁移文件哈希前后一致。
  4. 复核 `services/portal` 与 `services/project-agent` 的可执行 jar 启动入口/无参行为（T3/T4 结果）；确认部署 unit/目录/配置键未改。
- 期望：数据模型/迁移零变更；业务源码语义零变更；外部行为回归测试与 E2E 通过。

### T8 · 循环审计、PR #91 返工与收口（A8）

- 前置：T1–T7 通过；工作区仅本单元改动。
- 步骤：
  1. 运行 `skmr skill invoke lijinzhao/code-audit` 至少 2 轮（覆盖正确性、规格一致、构建/CI、文档引用、测试真实性、凭据安全、资源打包/Flyway 风险），逐条修复并记录 blocker/high/medium 处理结果；无 blocker/high 才收口。
  2. 更新 PR #91 标题/描述（五节：改了什么/关卡清单/证据/没做什么/已知问题），附 T1–T8 命令与脱敏证据、已知 SDK 边界与资源回退决策（若使用）、`.dev-sop` 提议；不合并（由所有者决定）。
  3. 推送并确认 PR #91 CI 全绿（ci.yml 新步骤、PG 断言、portal 断言、isolation probe、web/egress/nginx render）；工作区清理（不删除历史证据/其他工作区），仅在工作树无未提交预期文件后向所有者报告完成。
- 期望：审计至少 2 轮无 blocker/high；PR #91 返工完成、描述齐全、CI 绿；未合并、未改 `.dev-sop`、未破坏其它工作区。

## 环境与数据

- **本地**：JDK 25（此前实测 OpenJDK 25.0.4.1）+ Maven 3.9.16；Node 24（web/render 与 E2E）；Docker/Colima（Testcontainers PostgreSQL 16；不可用则 PG 用例记为未执行并在 CI/后续补跑，不冒充通过）；真实 loopback WS 无需外网。
- **SDK/core 制品环境**：`cn.grandtheory:lattice-sdk:1.2.0` 已在 GitHub Packages（`https://maven.pkg.github.com/grandtheory/lattice`）；本地 `~/.m2/settings.xml` server id `github` 的 `read:packages` token 仅 project-agent 使用；CI 使用 `secrets.LATTICE_PACKAGES_TOKEN`（回退 `github.token`）配置 Maven server；core 制品由本流程 `core/pom.xml install` 安装到本地仓库，不发布到远端、不把 token/core 二进制提交进仓库。
- **数据**：单元/内存夹具使用临时字符串、临时目录与 `InMemorySessionEventStore`；PostgreSQL 用例使用 Testcontainers 临时库；E2E 使用独立临时库/容器与 `/private/tmp/moss-v46-acceptance/`，测试后清理；不写仓库任何 token/密钥。
- **CI**：`.github/workflows/ci.yml` 需新增 core install、`services/portal` verify 与断言、路径调整；online-build/staging-build 按设计更新构建路径；PR 要求 CI 全绿，并保留既有 PG 断言、isolation probe、web/egress/nginx render 测试。
- **依赖/前置**：PR #91 分支 `feat/v46-project-agent-sdk` 既有 SDK 适配/测试/CI 凭据修复保留；Lattice SDK 1.2.0 已发布；ADR 0049/0050 编号确认（v45 工作区未提交 0048 不冲突）；v38/v45 等其他工作区不触碰；`.dev-sop` 更新由所有者完成。

## 结果

> 本地结果（2026-12-27，PR #91 返工）如下；CI 与循环审计收口完成后更新 T5/T8。前版源码复制方案的通过结果不再适用，仅保留在历史分支提交与 PR 记录中。

| 用例 | 结果 | 命令 / 证据摘要 |
|---|---|---|
| T1 core 唯一共享内核/无副本 | 通过 | 布局检查通过：`core/portal`、`core/project-agent` 不存在；`core/pom.xml` `<modules>` 仅 domain/application/adapters/harness；`services/project-agent/src/main/java/io/github/grandtheory/moss/{domain,application,adapter,harness}` 与 `src/main/resources` 不存在；`mvn -B -ntp -f core/pom.xml clean verify`（Colima Docker）：**66 个测试类、444 tests，0 failures/errors，1 skipped（既有）**，`ArchitectureTest` 5 tests 通过，BUILD SUCCESS（原 577 含 portal 133，迁出后为 444）。 |
| T2 core 制品与服务构建 | 通过 | `mvn -B -ntp -f core/pom.xml install -DskipTests` 安装 moss-parent/domain/application/adapters/harness 到本地仓库；`services/portal` verify 133 tests、`services/project-agent` verify 89 tests 独立构建通过；`dependency:tree`（project-agent）显示 `moss-harness/application/domain:0.1.0-SNAPSHOT`（传递 adapter-*）与 `cn.grandtheory:lattice-sdk:1.2.0`；jar 含 `BOOT-INF/lib/moss-harness/application/domain/adapter-dsh/filesystem/postgres-0.1.0-SNAPSHOT.jar` 与 `lattice-sdk-1.2.0.jar`，`BOOT-INF/classes` 无 core 源码副本；portal jar `services/portal/target/moss-portal-0.1.0-SNAPSHOT.jar` sha256 `048b8ad78eda3bffd40b7c6b3778e61d4f11256414cbac36446fe6f41e5f0fa7`；project-agent jar sha256 `a6301340b1f9aaf297994def3946e9eddedc0c09a31bda1783bf44f843165a87`。 |
| T3 Portal 迁出零回归 | 通过 | `mvn -B -ntp -f services/portal/pom.xml clean verify`：**23 个测试类、133 tests，0 failures/errors，0 skipped，BUILD SUCCESS**（含 `PortalArchitectureTest`、config/host/security/web 全部原测试）；主类 `MossPortalApplication`、POM Spring Boot parent 4.1.1、依赖策略通过；`online-build.yml`/`staging-build.yml` jar 断言/上传路径已改 `services/portal/target/`，artifact 名与 deploy 脚本/unit 未改。 |
| T4 Project Agent 契约与 E2E | 通过 | `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock mvn -B -ntp -f services/project-agent/pom.xml clean verify`：**89 tests，0 failures/errors，0 skipped**（含架构 5、PostgreSQL 持久化 2）；打包 jar 的嵌套 core jar 内验证含迁移 V1..V14、`dsh/moss-tool-guard.mjs`、`dsh/moss-model-router.mjs`、`logback.xml`、`tool-catalog.json`；本地真实 Lattice server jar（sha256 `580c56af…`，sdk v1.2.0 worktree）+ PostgreSQL 16 独立库 + 新 jar + 假 DSH：`node scripts/acceptance/v44-project-agent-e2e.mjs` → **PASS 62 passed / 0 failed**，证据 `/private/tmp/moss-v46-acceptance/v44-e2e-v46core1227194315.json`（agentId `agent-project-v46core1227194315`，打包 jar 启动日志 `Successfully applied 14 migrations ... now at version v14`，无需 `requiresUnpack`；sha256 见 metadata）。 |
| T5 CI/部署/凭据 | 通过 | 本地同构：core install + portal/project-agent/agent-network package 成功（agent-network verify 通过，本机 Testcontainers 需设置 Colima Docker 并禁用 Ryuk 拉镜像）；`web` 385 tests pass（已同步 `v34-config-sync.test.mjs` 读取 `services/portal/src/main/resources/application.yml`）；egress/nginx render 通过；CI 绿：run `52104075982`（commit `4654631`）与 run `52104667692`（commit `5848a19`，含 CI 布局/POM 守卫、portal 断言、core/project-agent PG 断言、isolation probe）全部步骤通过；secret 模式扫描 0 命中；工作流审查确认 online/staging 路径与 artifact 名兼容。最终文档提交的 CI 见 PR #91。 |
| T6 ADR/文档/守卫 | 通过 | 新增 `docs/decisions/0050-core-shared-kernel-and-two-services.md`，ADR 0049/0047 状态与取代范围标注；PRD/TDD/测试方案、`docs/architecture/overview.md`、`docs/architecture/code-map.md`、`docs/architecture/agent-collaboration/ROADMAP.md`、`README.md`、`docs/README.md`、`services/project-agent/README.md`、`services/portal/README.md`、两处 multi-node HTML 路径已更新；`python3 scripts/check_docs.py` 通过；`python3 scripts/next_number.py` 输出 `0051`；`ArchitectureTest`/`PortalArchitectureTest`/`ProjectAgentArchitectureTest` 通过；CI 布局/POM 守卫通过；`.dev-sop` 仅提议未修改。 |
| T7 行为/数据不变 | 通过 | `git diff --stat -- core/adapters/postgres/src/main/resources/db/migration` 为空（V1..V14 未变）；`git diff --stat -- services/project-agent/src/main/java/.../projectagent services/project-agent/src/test` 为空（适配层与测试未改逻辑）；core 业务模块未改，portal 仅路径迁移与 POM 重写（测试/资源/E2E 回归通过）。 |
| T8 审计/PR 收口 | 通过（2 轮，无 blocker/high） | 第 1 轮（`4654631`）：4 路（代码正确性/规格内部/规格对代码/文档引用；无界面权威，跳过第 4 路），0 blocker/high；确认 medium：code-map 围栏与标题、test-plan 24 vs 23、overview/TDD ArchUnit 越界表述、`.dev-sop` 旧命令（所有者专有，仅提议）；low：V14 缺失、README 注释、PRD 编号/依赖/资源措辞、资源目录口径、ADR 0047/0049/0050 指针、ROADMAP #11、multi-node HTML、基线 SHA、grep 口径。除 `.dev-sop` 外全部修复。第 2 轮（`5848a19`）：同类 4 路复审，第 1/3 路 0 发现，第 2/5 路无 blocker/high/medium，仅 3 条 low（ADR 取代范围收窄、ADR 0050 决策 5 引用口径、TDD 命令清单/PRD audit.md 提议），已在最终文档提交修复。`check_docs.py`、`next_number.py`、CommonMark 围栏、全量相对链接、敏感扫描均通过；CI 绿（`52104075982`、`52104667692`；最终文档提交 CI 见 PR #91）；PR #91 五节已更新。 |

## 已知问题

- **所有者前版已确认（沿用）**：Q1 CI 使用 `secrets.LATTICE_PACKAGES_TOKEN` 并回退 `github.token`（secret 由所有者配置，缺失且 `github.token` 无 `read:packages` 时 project-agent 构建无法解析 SDK，属部署前置）；Q2 `.dev-sop` 由所有者更新，本单元不直接改；Q3 接受 SDK 1.2 兼容性差异（见 [技术设计](technical-design.md)「兼容性差异」表）；Q4 实时与回放统一经 `LatticeNode.publish`。
- **本版 C3 已确认（2026-12-27）**：Q1 core 制品采用同次构建 `core/pom.xml install`、服务独立 POM 依赖并内嵌 core jar，不新增 GitHub Packages `moss-*` 发布；Q2 目录名 `services/portal`；Q3 两服务 POM parent 为 Spring Boot parent、显式 `${moss.version}`；Q4 允许嵌套 jar 资源加载失败时用 `<requiresUnpack>` 回退（实测打包 jar 可直接加载 core 资源，未启用，保留为回退选项）。
- **SDK 1.2 兼容性差异（已接受，详见技术设计表）**：gateway URL 回环判定与路径归一对齐 SDK（仅 `localhost`/四段 `127.*`/`::1` 可 `ws://`，空/`/` 路径归一为 `/ws/agent-gateway`，使用 `ws://127.1` 或解析到回环的主机名等旧写法需改用 `wss://` 或字面回环）；非法 `deadlineAt`/畸形命令帧（含非对象 `headers`）由 SDK 前置返回 `error E_VALIDATION` 不 ack；关闭窗口新命令走 `resultOnly` 失败 `E_UNAVAILABLE`（无 ack/error 帧）；失败 `result` 顶层 `error` 附带 `retryable`（body 内保留完整 v44 error）；catalog 不可用响应含 `operations: []`；结果帧预算预留 1KiB headroom；`StreamEvent` 身份字符串 trim；pending 上限 10,000；4403 与 `hello` 阶段 `E_UNAUTHORIZED`/`E_NOT_FOUND`/`E_UNSUPPORTED` 也停止重连。
- **SDK 1.2 已知边界（记录接受，需修复时在 Lattice 仓库另立版本）**：超过 `maxBufferedEvents=10_000` 时 oldest 未确认事件被 SDK pending 驱逐，本进程内不会重发，`EventPublisher.replay` 也不会以低于 `sentSeq` 的游标从 DB 补发（跨进程 DB 重放仍受 Gateway 已接受更高 seq 约束）；重连 `flushPendingEvents` 与 `publish` 存在低概率时序竞争；`flushPendingEvents` 在传输接收线程同步持 `eventLock` 发送；Gateway `event` error 帧会移除 pending，Moss 不自动重试。
- **资源/打包验证结果**：T4 已用 packaged jar + 真实 PostgreSQL 验证 Flyway 从嵌套 `moss-adapter-postgres` jar 应用 V1..V14、DSH 插件/`moss-model-router.mjs` 在 `moss-adapter-dsh` jar、`logback.xml`/`tool-catalog.json` 在 `moss-harness` jar；本版无需 `<requiresUnpack>`。若后续 Spring Boot 升级后嵌套 jar 加载失败，可按 C3 Q4 对相关 core 依赖使用 `<requiresUnpack>`，不复制资源回 service。
- **`.dev-sop` 更新提议（仅提议，由所有者改）**：`profile.md` 命令表与 `audit.md` 第 6 关增加 `mvn -B -ntp -f core/pom.xml verify`、`mvn -B -ntp -f core/pom.xml install -DskipTests`、`mvn -B -ntp -f services/portal/pom.xml verify`、`mvn -B -ntp -f services/project-agent/pom.xml verify`，说明先安装 core 再构建服务；环境说明补充 GitHub Packages `read:packages` 凭据仅 project-agent 使用（本地 id `github`，CI secret `LATTICE_PACKAGES_TOKEN`）；同时更新 `audit.md` 中“本仓目前只有 core”的过时说明。
- 本地 T7 以 `ws://` loopback 运行；真实 `wss://` 端点需在预发/部署环境复核（配置校验接受 `wss://` 且 SDK 传输层已有真实 WS 测试，但未直接跑 wss 端到端）。
- 预发仍有 project-agent 部署配置，是否停用属后续部署清理单元；本版不改部署拓扑。
- 编号：v45 工作区已有未提交 ADR 0048，v46 新增 ADR 0050（0049 已在本分支占用），合并后不冲突。
