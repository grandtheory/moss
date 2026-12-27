# moss-project-agent

本地 Project Agent 独立可执行服务（v46）：只包含 `ProjectAgentMain`、`ProjectAgentRuntime`、`projectagent/**` 适配层（Lattice SDK 1.2 适配、配置、业务编排、事件、健康端点）与自身测试。共享业务内核（domain/application/adapters/harness 及迁移、DSH 插件、`logback.xml`、`tool-catalog.json` 等资源）来自同一版本的 `core` Maven 制品，不再复制进本服务。决策见 [ADR 0050](../../docs/decisions/0050-core-shared-kernel-and-two-services.md)，SDK 适配/契约/兼容性见 [v46 技术设计](../../docs/versions/v46-project-agent-sdk/technical-design.md) 与 [ADR 0049](../../docs/decisions/0049-project-agent-service-self-contained.md)。

## 本地构建与验证

依赖已发布的 `cn.grandtheory:lattice-sdk:1.2.0`（GitHub Packages：`https://maven.pkg.github.com/grandtheory/lattice`，仓库 id `github`）。本地在 `~/.m2/settings.xml` 配置具备 `read:packages` 的凭据（占位示例，不要提交真实 token）：

```xml
<settings>
  <servers>
    <server>
      <id>github</id>
      <username>你的 GitHub 用户名</username>
      <password>${env.LATTICE_PACKAGES_TOKEN}</password>
    </server>
  </servers>
</settings>
```

构建前先把同版本 `core` 制品安装到本地 Maven 仓库（CI/online/staging/本地流程一致）：

```bash
mvn -B -ntp -f core/pom.xml install -DskipTests
mvn -B -ntp -f services/project-agent/pom.xml verify
mvn -B -ntp -f services/project-agent/pom.xml dependency:tree
```

- `core` 制品（`moss-domain`、`moss-application`、`moss-adapter-*`、`moss-harness`）由 `core/pom.xml install` 安装，不需要 GitHub Packages 凭据；`lattice-sdk` 仍从 GitHub Packages 解析。
- PostgreSQL 用例使用 Testcontainers，需要可用 Docker；CI 通过仓库 secret `LATTICE_PACKAGES_TOKEN`（回退 `github.token`）注入 Maven server 凭据。

## 产物与部署

- 可执行 jar：`services/project-agent/target/moss-project-agent-0.1.0-SNAPSHOT.jar`，主类 `io.github.grandtheory.moss.projectagent.ProjectAgentMain`；`core` 的 jar 已内嵌在 `BOOT-INF/lib/`，无需单独部署 `core`。
- 配置入口沿用 `--agent-*`/`MOSS_PROJECT_AGENT_*` 与受保护凭据文件；部署目标目录与启动脚本不变（见部署文档）。
- 入网协议由 Lattice SDK `LatticeNode` 承接；Moss 不包含自研 Gateway 客户端实现。
