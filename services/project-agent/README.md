# moss-project-agent

Project Agent 独立实例（v46）：自包含搬入的 core main 源码与资源、Project Agent 业务与 Lattice SDK 适配层，独立 POM（不继承 `moss-parent`、不依赖 `moss-*` core 坐标）。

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

```bash
mvn -B -ntp -f services/project-agent/pom.xml verify
mvn -B -ntp -f services/project-agent/pom.xml dependency:tree
```

PostgreSQL 用例使用 Testcontainers，需要可用 Docker；CI 通过仓库 secret `LATTICE_PACKAGES_TOKEN`（回退 `github.token`）注入 Maven server 凭据。

## 产物与部署

- 可执行 jar：`services/project-agent/target/moss-project-agent-0.1.0-SNAPSHOT.jar`，主类 `io.github.grandtheory.moss.projectagent.ProjectAgentMain`。
- 配置入口沿用 `--agent-*`/`MOSS_PROJECT_AGENT_*` 与受保护凭据文件；部署目标目录与启动脚本不变（见部署文档）。
- 入网协议由 Lattice SDK `LatticeNode` 承接；Moss 不包含自研 Gateway 客户端实现。协议与目录契约、兼容性差异见 [v46 技术设计](../../docs/versions/v46-project-agent-sdk/technical-design.md) 与 [ADR 0049](../../docs/decisions/0049-project-agent-service-self-contained.md)。
