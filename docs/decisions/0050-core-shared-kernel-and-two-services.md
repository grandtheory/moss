# 0050 · core 为唯一共享内核，services 只放 portal 与 project-agent 两个可部署服务

- **状态**：已接受（2026-12-27，所有者架构讨论确认；实现随 v46 PR #91 返工落地）
- **日期**：2026-12-27
- **相关**：[ADR 0047](0047-project-agent-instance-boundary.md) · [ADR 0049](0049-project-agent-service-self-contained.md) · [v46 需求](../versions/v46-project-agent-sdk/prd.md) · [v46 技术设计](../versions/v46-project-agent-sdk/technical-design.md) · [repository policy](../repository-policy.md)

## 背景

v46 前一版（PR #91，未合并）为了避免 Project Agent 依赖 core，把 core 的 `domain`/`application`/`adapters/{dsh,filesystem,postgres}`/`harness` main 源码与资源 272 个文件（约 2.43 万行）逐字节复制进 `services/project-agent`，并计划后续删除 core（原 ADR 0049 决策 1/2/6）。所有者重新讨论了目标架构：

- 远端 Moss 保持一个 Agent（Portal/Host 内的 Main + Worker），不拆成 Lattice 的独立 AgentInstance；
- 本地 Project Agent 作为独立可执行 jar 部署在本地 Mac，同时未来同一 jar 也可选服务端运行；本地 Project Agent 接入 Moss UI 另立交付单元；
- 按 monorepo 规范，共享模块应归 `core/`（红线 1：`core` 是唯一内核；`services/` 只放可部署服务），而不是把内核复制进服务或新建 `libs/`/`shared/`。

因此需要决定：core 与两个服务（服务端 Portal、本地 Project Agent）的源码归属、Maven 依赖与构建方式，以及对 ADR 0049 的替代范围。

## 决定

1. **`core/` 回归唯一共享内核**。`core/` 只保留共享库模块：`domain`、`application`、`adapters/{dsh,filesystem,postgres}`、`harness`，由 `core/pom.xml`（`moss-parent`）统一构建/版本管理；不包含可部署入口（无 `core/portal`、无 `core/project-agent`）。`core` 不依赖任何 `services/*`。
2. **`core/portal` 整体迁出为 `services/portal`**。Spring Boot 可执行入口、主类 `MossPortalApplication`、artifactId `moss-portal`、version `0.1.0-SNAPSHOT`、包名、配置、模板/静态资源、测试与部署 unit/目录约定保持不变；POM 独立声明 Spring Boot parent `4.1.1` 并依赖同一版本的 core 制品（`moss-harness`/`moss-application`）。`core/pom.xml` 移除 `portal` 模块。
3. **`services/project-agent` 去副本，只保留 Project Agent 适配层与自身测试**。删除复制进来的 core `domain`/`application`/`adapters`/`harness` 源码与 `db/migration`、DSH 插件、`logback.xml`、`tool-catalog.json` 资源副本；保留 `ProjectAgentMain`、`ProjectAgentRuntime`、`projectagent/**`（含 Lattice SDK 1.2 适配层）与既有测试。`services/project-agent/pom.xml` 继续以 Spring Boot parent `4.1.1` 独立构建，显式依赖同一版本的 core 制品（`moss-harness`/`moss-application`/`moss-domain`）与 `cn.grandtheory:lattice-sdk:1.2.0`；core 资源由依赖 jar 提供（`moss-adapter-postgres` 的迁移 SQL、`moss-adapter-dsh` 的插件与 `moss-model-router.mjs`、`moss-harness` 的 `logback.xml`/`tool-catalog.json`），若 Spring Boot 嵌套 jar 读取需要，允许在 service 的 `spring-boot-maven-plugin` 对相关 core 依赖使用 `<requiresUnpack>`，不复制源码/资源回 service。
4. **构建时消费同版本 core 制品，本版不新增远端发布**。CI/online/staging/本地流程先执行 `mvn -B -ntp -f core/pom.xml install -DskipTests`，将 `moss-parent` 与 `moss-domain`/`moss-application`/`moss-adapter-*`/`moss-harness` 安装到当前 Maven 本地仓库，再以独立 Maven 调用构建 `services/portal`、`services/project-agent`、`services/agent-network`。`services/project-agent` 解析 `lattice-sdk:1.2.0` 仍使用 GitHub Packages（id `github`，CI `LATTICE_PACKAGES_TOKEN`）；core install 与 portal 不需要 packages 凭据。是否把 core 制品额外发布到 GitHub Packages 或 Maven Central 留待后续发布单元。
5. **外部契约与部署拓扑零变更**。Portal 与 Project Agent 的 HTTP/WS/OIDC/配置/健康/数据库 Schema 与 Flyway 迁移、部署 unit 名/目标目录、artifact 名不变；v44 对外契约与 SDK 1.2 适配/兼容性差异（ADR 0049 决策 3/4 与决策 5 的凭据注入原则）继续有效。预发仍有 project-agent 部署配置，是否停用另立部署清理单元；本地 Project Agent 接入 Moss 的 Portal 绑定/BFF/UI 另立交付单元。
6. **对 ADR 0049 的替代范围**。ADR 0049 决策 1 中复制 core 源码/资源与 core 暂留重复的部分、决策 2 中零 core Maven 坐标与 service POM 资源映射/迁移打包方式、决策 5 中 `staging-build.yml` 的 portal 构建源路径描述、决策 6 中“后续 core 删除与重复源码清理另立单元”以及后果中的重复源码描述由本 ADR 取代；ADR 0049 决策 1 中迁入 `services/project-agent`、决策 2 中 Spring Boot parent/artifactId/主类/version 与 `web/src` 单一来源、决策 3（只消费已发布 Lattice SDK 1.2.0）、决策 4（v43/v44 契约与兼容性差异接受）、决策 5 的凭据只经环境/受保护配置注入原则、决策 6 对 ADR 0047 契约语义的替代继续有效。ADR 0047 关于 `sourceRef`、事件先持久化与业务语义归属的决定继续有效，其决策 1 的 `core/project-agent` 模块位置部分由 ADR 0049/本 ADR 取代。

## 理由

- 消除 2.43 万行双份源码与迁移/资源副本漂移风险，符合仓库“core 是唯一内核、services 只放可部署服务”的规范。
- `services/portal` 与 `services/project-agent` 只保留入口/适配层，服务边界清晰；后续接入 Moss UI 可以在稳定边界上做 Portal 绑定/BFF/UI，而不必同时处理源码去重。
- 服务仍可独立构建可执行 jar（project-agent 可部署本地，也可选服务端运行）；同次构建安装 core 制品避免新增远端发布权限/凭据复杂度，服务 POM 显式版本使依赖来源清晰。
- Portal 保持同名 artifact/unit/部署目录，迁移风险限于路径与 POM；不涉及业务行为变化。

被否掉的方案：

- **继续把 core 源码复制进 service（前版 ADR 0049）**：违反单一内核/单一事实，维护两份 2.43 万行源码与资源，后续本地接入还要继续维护漂移；
- **新建 `libs/`/`shared/` 并行共享目录**：仓库规范明确 `core` 是唯一内核，不允许并行共享面；
- **把 Portal 留在 `core/portal` 或命名 `services/moss`**：`core` 只放共享库；`services/portal` 与 `moss-portal`/`moss-portal.service` 对齐；
- **把 core 制品先发布到 GitHub Packages 再由服务解析**：本版增加发布 workflow/权限/凭据复杂度，且不改变服务边界；留待独立发布单元；
- **现在拆分 Main Agent/Worker 为两个 Lattice Agent 或把 Project Agent 常驻服务端**：已确认远端 Moss 保持一个 Agent，本地 Project Agent 独立部署，UI 接入另立单元。

## 后果

- 目录：`core/{domain,application,adapters,harness}`，`services/portal`，`services/project-agent`，`services/agent-network`；`core/portal` 与 `core/project-agent` 不存在；service 内无 core 源码副本。
- 构建：先 `mvn -B -ntp -f core/pom.xml verify`（测试）与 `mvn -B -ntp -f core/pom.xml install -DskipTests`（供服务解析），再分别 `mvn -B -ntp -f services/portal/pom.xml verify` 与 `mvn -B -ntp -f services/project-agent/pom.xml verify`；CI/online-build/staging-build 路径同步更新，部署脚本/artifact 名不变。`.dev-sop/profile.md`/`audit.md` 验证命令由所有者更新（本单元只提议）。
- 资源加载：core 的迁移 SQL、DSH 插件、`moss-model-router.mjs`、`logback.xml`、`tool-catalog.json` 由 core 依赖 jar 提供；若 packaged jar 无法直接扫描嵌套 jar，使用 `<requiresUnpack>` 回退，需在 packaged jar + PostgreSQL/E2E 验证。
- 文档：v46 PRD/技术设计/测试方案、`docs/architecture/overview.md`、`docs/architecture/code-map.md`、`docs/architecture/agent-collaboration/ROADMAP.md`、`README.md`、服务 README 按新结构更新；ADR 0049 标注被本 ADR 取代的部分。
- 已知 SDK 1.2 边界与兼容性差异继续按 v46 技术设计记录，不在本仓 fork/patch SDK。
