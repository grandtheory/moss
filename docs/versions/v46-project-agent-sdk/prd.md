# v46 · core 共享内核与 services 双服务归位（含 Lattice SDK 1.2.0）· 需求

> 状态：**2026-12-27 第 1 关范围与第 3/4 关设计/测试方案已确认；实现与本地验证完成，2 轮循环审计无 blocker/high，PR #91 待最终 CI 与所有者合并**。前版方案（把 core main 源码复制进 `services/project-agent` 以实现零 core 依赖）未合并、由本版替代：`core` 回归唯一共享内核，`services/` 只保留可部署的两个服务（服务端 portal 与本地 project-agent），Project Agent 继续使用已发布的 Lattice SDK 1.2.0 承接入网协议并保持 v43/v44 对外契约不变。架构背景：[v44 Project Agent](../v44-project-agent/prd.md) · [v44 技术设计](../v44-project-agent/technical-design.md) · [ADR 0047](../../decisions/0047-project-agent-instance-boundary.md) · [ADR 0049](../../decisions/0049-project-agent-service-self-contained.md)（部分被本版 ADR 0050 取代） · [repository policy](../../repository-policy.md)。

## 用户与场景

| 用户 | 场景 | 现在用什么 | 本版之后 |
|---|---|---|---|
| 平台维护者 / 后续 Agent 开发者 | 修改一次共享业务逻辑，让 portal 与本地 Project Agent 同时生效；避免两份 24k 行副本漂移 | v46 前一版把 core `domain/application/adapters/harness` 272 个文件复制进 `services/project-agent`；任何改动要改两份，测试/迁移也各维护一份 | `core/` 是唯一共享内核（domain/application/adapters/harness）；`services/portal` 与 `services/project-agent` 都只依赖 core 的发布制品，各自只保留入口/适配层 |
| Portal 用户 / 运维 | 继续通过现有域名、OIDC、工作台、通知与 Host 使用 Moss | 服务端入口在 `core/portal`，构建产物 `moss-portal`，unit 名 `moss-portal.service` | 行为与部署布局不变；入口迁到 `services/portal`，产物名/启动方式/部署目录保持不变 |
| Project Agent 开发者 / 本地部署者 | 构建一个可独立部署的本地 `moss-project-agent` 可执行 jar，通过 Lattice SDK 1.2.0 入网 | 可执行 jar 已可独立构建，但带着 core 源码副本 | 仍可独立构建可执行 jar；不再带 core 源码副本，改为依赖同一版本的 core 发布制品 + `cn.grandtheory:lattice-sdk:1.2.0`；配置/契约/行为不变 |
| 后续本地 Project Agent 接入 Moss 的使用者 | 在 Moss UI 里绑定并使用本地 Project Agent | 尚未提供（下一交付单元） | 本版只完成结构地基；下一单元在稳定的 core/services 边界上做 Portal 绑定/BFF/UI read-through |

## 范围

### 做

1. **`core` 回归唯一共享内核**
   - `core/` 只保留共享库模块：`domain`、`application`、`adapters/{dsh,filesystem,postgres}`、`harness`；不包含可部署入口（无 `core/portal`、无 `core/project-agent`）。
   - core 各模块按统一版本构建并作为同一版本的 Maven 制品供两个服务依赖（构建顺序与制品获取方式见技术设计）；业务语义、包名、Schema/Flyway 迁移文件内容保持不变。
   - 依赖方向由架构测试/校验守卫：`core` 不依赖 `services`；`services/portal` 不依赖 `services/project-agent`；`services/project-agent` 不依赖 `portal` 或 `core` 的源码副本。
   - 删除 `services/project-agent` 中搬入的 core main 源码与资源副本（不再存在两份 `domain/application/adapters/harness` 源码）。

2. **`core/portal` 迁出为 `services/portal`**
   - 将现有 `core/portal` 整体迁到 `services/portal`（保持现有 Spring Boot 可执行入口、主类、artifactId `moss-portal`、version `0.1.0-SNAPSHOT`；目录名取 `portal`，与产物 `moss-portal`/`moss-portal.service` 对齐）。
   - `services/portal` 依赖 core 发布制品；OIDC/BFF/Host 管理/反代/WebSocket/通知/Thymeleaf 页面/配置模板/健康行为保持不变；现有 Portal 测试随迁移保留。
   - `core/pom.xml` 移除 `portal` 模块；`core` 不再产出 `moss-portal`。
   - `online-build.yml`、`staging-build.yml` 等构建路径更新到 `services/portal`；部署目标目录、jar 文件名、systemd unit 与运行脚本的对外约定保持不变（只改内部构建路径）。

3. **`services/project-agent` 去副本、保留独立部署与 SDK 适配**
   - 只保留 `ProjectAgentMain`、`ProjectAgentRuntime`、`projectagent/**` 适配层（含 `CatalogResponder`、`Ops/CommandDispatcher`、`events/EventPublisher`、`health/HealthServer`、`config/ProjectAgentConfig`）与 Project Agent 自身测试；删除复制进来的 core 源码/资源目录（不保留 `src/main/resources`，core 资源全部来自 core 制品）。
   - `services/project-agent/pom.xml` 保持独立可执行 jar 入口（不继承 `moss-parent`），声明对**同一版本 core 制品**（直接依赖 `moss-harness`/`moss-application`/`moss-domain`，传递 `moss-adapter-*`）与 `cn.grandtheory:lattice-sdk:1.2.0` 的依赖；产物仍为 `moss-project-agent-0.1.0-SNAPSHOT.jar`，主类仍为 `ProjectAgentMain`。
   - 继续使用 GitHub Packages 的 `cn.grandtheory:lattice-sdk:1.2.0`（与 Lattice 仓库协议实现保持单源），保留 v46 已完成的 SDK 适配层与全部测试（含真实 SDK 假传输/真实 loopback WS/PG 持久化/E2E）；不复制/fork SDK。
   - core 模块的 classpath 资源（Flyway SQL 迁移、DSH 插件 `dsh/moss-tool-guard.mjs`、`dsh/moss-model-router.mjs`、`tool-catalog.json` 等）由 core 制品提供；若某资源目前依赖 service POM 的资源映射，迁移到其归属的 core 模块（技术设计列出）。

4. **构建、CI、部署与文档同步**
   - CI（`.github/workflows/ci.yml`）分别验证 core 共享模块、`services/portal`、`services/project-agent`、`services/agent-network`；保留现有 PG 测试执行断言，并确保 core 制品在服务构建时可解析/可用；凭据只通过环境变量/受保护配置文件注入，不打印、不提交。
   - `online-build.yml`、`staging-build.yml`、相关 `deploy/` 脚本更新 `portal` 构建源路径（`core/portal` → `services/portal`）与 project-agent 路径；jar 断言/上传/部署目录/unit 名保持兼容。
   - 新增 ADR 0050，记录“core 为唯一共享内核发布制品 + services 只放 portal/project-agent 两个可部署服务”，并显式取代 ADR 0049 中“复制 core 源码进 services、零 core Maven 坐标、core 暂留重复”的部分；ADR 0049 其余内容（Lattice SDK 1.2、对外契约零变更、兼容性差异接受）继续有效。
   - 更新 `docs/versions/v46-project-agent-sdk/{prd,technical-design,test-plan}.md`、`docs/architecture/overview.md`、`docs/architecture/code-map.md`、`docs/architecture/agent-collaboration/ROADMAP.md`、`docs/README.md`（如需）、`README.md` Layout 与相关注释。
   - 提议更新 `.dev-sop/profile.md` 与 `.dev-sop/audit.md` 的验证命令与过时说明（`services/portal`、`services/project-agent`、core 共享模块；`.dev-sop/` 仅所有者可改，本单元只提议）。

5. **外部契约与运行语义零回归**
   - Portal：同一域名/路由/OIDC 登录/Cookie/会话/反代/通知 API/`/portal/host-status`/启动页/静态资源/健康端点行为不变；Moss PG Schema/迁移不变。
   - Project Agent：`agentType=moss.project-agent`、L0/L1 hello、14 个 operation 与 `sourceRef` 策略、命令/结果/错误信封、幂等/deadline/会话串行/取消/重启恢复、事件先持久化与 `event_ack`/重放、`--agent-*`/`MOSS_PROJECT_AGENT_*` 配置与受保护凭据文件、回环 `/healthz` 与 SDK 1.2 兼容性差异（见技术设计/ADR 0049）均不变；Project Agent 本地 PG Schema/迁移不变。
   - 不修改 Lattice 服务端/协议/SDK 仓库与制品；不修改 v43/v44 对外契约。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 本地 Project Agent 接入 Moss 的 Portal 绑定、BFF API、SSE 代理、工作台 UI 适配 | 本版是结构归位，先消除双份 core 并明确两个服务边界；UI 接入依赖这个稳定结构 | 下一交付单元（本地 Project Agent 接入 Moss） |
| 拆出 Main Agent 为独立 Lattice Agent / Main Agent UI 聚合 | 已确认远端 Moss 保持一个 Agent（Portal/Host 内 Main + Worker）；UI 接入阶段只把本地 Project Agent 作为远端能力 | 出现跨 Agent 调用 Main / 跨 Principal 协作时另立单元 |
| 修改 Lattice 协议、SDK 1.2.0、Lattice 服务端或生产/预发网络配置 | 协议与 SDK 已独立发版；本版只消费已发布 SDK | 通用能力缺口在 Lattice 仓库另立版本 |
| 修改 Portal 功能/UI/路由/认证/通知/反代行为 | 结构迁移要求零行为差异 | 对应业务版本 |
| 修改 Project Agent 14 个 operation、错误码、事件类型、配置语义或健康端点 | 保持 v43/v44 契约零回归 | 有明确协议需求时另立版本 |
| 增加数据库表/列或修改 Flyway 迁移内容（Moss PG 与 Project Agent 本地 PG） | 纯结构重构，无数据模型变化 | 对应业务版本 |
| 删除 `core` 共享内核或把业务模块移出 core；新建 `libs/`/`shared/` 等并行共享目录 | 仓库规范 `core` 是唯一内核；如需改名/迁移须所有者先立 ADR | 所有者发起的 core 重构另立 ADR/单元 |
| 把 core 既有 domain/application/adapters/harness 测试迁入 service | 测试留各自归属：portal 测试随 portal 迁出，core 业务测试留 core；service 只保留 Project Agent 自身测试 | 若未来合并测试目录另立单元 |
| 调整预发/生产部署拓扑（例如停用 staging 的 project-agent 服务、取消 staging 部署链路） | 本版只做结构归位与路径兼容；部署收敛属于部署清理单元 | 所有者确认部署清理单元 |
| 删除 `services/agent-network` 旧目录或历史回滚资产 | 与本版无关 | 所有者确认后续清理 |
| 发布到 Maven Central 或把 SDK/core 二进制/token 提交进仓库 | 公开仓不含密钥/二进制制品；制品走内部 GitHub Packages | 发布策略调整另行确认 |
| 改变 `sourceRef`/Grant/跨 Principal 授权或引入 per-Principal caller 身份 | 沿用 v44 最小策略与 ADR 0044；授权模型另立单元 | 后续授权/安全单元 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/pom.xml`、`core/{domain,application,adapters,harness}` 构建/版本/发布配置 | **是（内核共享面）** | core 模块、两个服务、CI、后续 agents |
| `core/portal/**` → `services/portal/**`（整体迁移、POM/依赖/测试/资源） | **是（服务端入口）** | Portal 构建、CI、online/staging 部署 |
| `services/project-agent/**`（POM、删除 core 副本、保留适配层/测试；无 main 资源） | **是（独立可执行入口）** | 本地 Project Agent 构建/运行、CI |
| `.github/workflows/ci.yml`、`online-build.yml`、`staging-build.yml`（及必要的 `staging-deploy.yml`/`deploy/**` 路径） | **是（CI/部署共享面）** | 全部构建与发布 |
| `docs/decisions/0050-*.md`（新）、`docs/decisions/0049-*.md`（标被取代部分） | **是（决策权威）** | 后续架构与实现 |
| `docs/versions/v46-project-agent-sdk/**`、`docs/architecture/{overview,code-map}.md`、`docs/architecture/agent-collaboration/ROADMAP.md`、`README.md`、`docs/README.md`（如需） | **是（架构/文档权威）** | 所有开发者；后续版本 |
| 架构测试/校验脚本（`ArchitectureTest`/`PortalArchitectureTest`/`ProjectAgentArchitectureTest`、`scripts/check_docs.py`） | **是（架构守卫）** | 全仓构建 |
| `.dev-sop/profile.md`、`.dev-sop/audit.md`（仅提议，不直接修改） | **是（仅所有者可改）** | 所有开发者 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 对应用例 |
|---|---|---|---|
| A1 | core 回归唯一共享内核：`core` 只含 domain/application/adapters/harness；`core/portal`、`core/project-agent` 不存在；`services/project-agent` 下无 core main 源码副本（domain/application/adapters/harness）；core 内无 services 依赖 | `test ! -d core/portal && test ! -d core/project-agent`；扫描 service `src/main/java` 无 `domain/application/adapter/harness` 搬运包；core 模块 `mvn -B -ntp -f core/pom.xml verify` 全绿；架构测试/依赖检查通过 | T1 |
| A2 | 两个服务只依赖 core 发布制品：`services/portal` 与 `services/project-agent` 的 POM 不引用 core 源码路径，依赖同一版本 core 制品；project-agent 独立构建可解析 core 制品与 `lattice-sdk:1.2.0`，jar 内嵌相应依赖 | `mvn -B -ntp -f services/portal/pom.xml verify` 与 `mvn -B -ntp -f services/project-agent/pom.xml verify` 通过；`dependency:tree` 显示相同 version 的 `moss-*` 制品（无重复源码目录）；可执行 jar 含 `BOOT-INF/lib/moss-*.jar` 与 `lattice-sdk-1.2.0.jar` | T2 |
| A3 | Portal 迁出零回归：`core/portal` 已移除；`services/portal` 可执行产物仍为 `moss-portal-0.1.0-SNAPSHOT.jar`、主类/配置/OIDC/BFF/Host/通知/反代行为不变；现有 Portal 测试全绿 | `services/portal` verify 全绿（含原 `PortalArchitectureTest` 与 web/security/host 测试）；CI/online/staging build 均从 `services/portal` 产出同名 jar；部署脚本/unit 名不变断言 | T3 |
| A4 | Project Agent 去副本后契约与测试零回归：保留 v46 的 Lattice SDK 1.2 适配层与全部测试；`agentType`/L0/L1/L2/L3/事件/配置/health 语义不变 | `services/project-agent` verify 全绿（原 89 个测试，含 SDK 假传输/真实 loopback WS/PostgreSQL 持久化/架构测试）；真实 Lattice + PostgreSQL E2E 62/0 PASS | T4 |
| A5 | CI/部署路径正确且无凭据泄漏：CI 覆盖 core、services/portal、services/project-agent、services/agent-network 与 PG 断言；online/staging 构建路径更新到 `services/portal` 与 `services/project-agent`；token 不进日志/仓库 | CI 绿（含新增/调整步骤）；检查工作流与 deploy 脚本路径；E2E/jar 证据脱敏 | T5 |
| A6 | 架构守卫与文档自洽：新增 ADR 0050 并标注对 ADR 0049 的取代范围；v46 文档、overview/code-map/ROADMAP/README 与实际目录/依赖一致；链接与编号检查通过；`.dev-sop` 提议交付 | `python3 scripts/check_docs.py` 退出 0；`python3 scripts/next_number.py` 结果为 0050 后下一个编号；对照文档审阅；PR 中列出 `.dev-sop` 提议 | T6 |
| A7 | 行为零回归与数据不变：Moss PG 与 Project Agent PG 的 Schema/Flyway 迁移未变；Portal/Project Agent 外部接口、配置、健康与已接受 SDK 兼容性差异保持一致 | 对比迁移文件哈希/内容无变化；`git diff` 无业务源码语义变更；既有测试与 E2E 证据 | T7 |
| A8 | 评审收口：循环审计无 blocker/high；PR #91 返工完成、五节齐全、CI 绿 | `skmr skill invoke lijinzhao/code-audit` 至少 2 轮无 blocker/high；PR #91 更新并绿 | T8 |

## 依赖与前置

- **PR #91 返工**：当前分支 `feat/v46-project-agent-sdk` 的 v46 既有成果（Lattice SDK 1.2.0 适配、测试、真实 E2E、CI 凭据修复）保留；本版在其上替换“core 源码搬入”方案。
- **Lattice SDK 制品**：`cn.grandtheory:lattice-sdk:1.2.0` 已在 GitHub Packages（`https://maven.pkg.github.com/grandtheory/lattice`）；消费需 `read:packages`；仓库 secret `LATTICE_PACKAGES_TOKEN` 已配置（不写仓库/日志）。
- **core 制品获取**：两个服务依赖同一版本 core Maven 制品；本版由构建流程先构建/安装 core 再构建服务（CI/online/staging/本地一致），是否额外发布到 GitHub Packages 属后续发布单元；本地/CI 凭据只经 settings/secret 注入。
- **仓库规范**：`core` 唯一内核（`CLAUDE.md` 红线 1、`docs/repository-policy.md`）；`services` 仅可部署服务；本版不改变规范本身，只把实现归位。
- **编号**：ADR 0049 在本分支未合并、0048 在 v45 工作区；本版新增 ADR `0050` 已占用，占用后 `python3 scripts/next_number.py` 输出 `0051`。
- **其他工作区**：v45 `feat/v45-main-agent-ui` 未提交（ADR 0048）、v38 PR #78 Draft、S1 PR #74 open；本版不触碰其文件。
- **环境**：JDK 25、Maven 3.9+、Docker（Testcontainers PostgreSQL 16）、Node 24（web/render 与 E2E）；`.dev-sop` 更新由所有者完成。

## 确认

- 第 1 关范围与验收已由所有者确认（2026-12-27，🔵）。
- 第 3/4 关技术设计与测试方案已由所有者确认（2026-12-27，🔵）：core 本地 install、服务独立 POM 构建并内嵌 core jar；服务目录 `services/portal`；服务 POM 采用 Spring Boot parent；若嵌套 jar 资源加载失败允许 `requiresUnpack` 回退（实测打包 jar 可直接读取 core 依赖 jar 资源，本版未启用）。确认后进入第 5 关实现与第 6 关循环审计。
