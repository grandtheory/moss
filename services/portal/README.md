# moss-portal

服务端 Moss Web 入口（原 `core/portal`，v46 迁入 `services/portal`）：Spring Boot 可执行 jar，主类 `io.github.grandtheory.moss.portal.MossPortalApplication`，artifactId `moss-portal`。负责 OIDC 登录/安全/Cookie/会话、每个 Principal 的 Host 管理、`/workbench/**` HTTP/WebSocket/SSE 反代、Thymeleaf 页面、Host 状态、通知 API 与门户审计；共享业务内核来自同一版本的 `core` Maven 制品。既有行为/配置/模板/静态资源与对外路由保持不变；v47 新增可选的只读本地 Agent BFF/SSE（`/portal/local-agents/api/**`）与 `moss.portal.local-agent.*` 配置。决策见 [ADR 0050](../../docs/decisions/0050-core-shared-kernel-and-two-services.md)。

## 本地构建与验证

先安装同版本 `core` 制品（CI/online/staging/本地流程一致）：

```bash
mvn -B -ntp -f core/pom.xml install -DskipTests
mvn -B -ntp -f services/portal/pom.xml verify
```

- `core` 制品（`moss-domain`、`moss-application`、`moss-adapter-*`、`moss-harness`）由 `core/pom.xml install` 安装到本地 Maven 仓库；`services/portal` 额外依赖 GitHub Packages 的 `cn.grandtheory:lattice-sdk:1.2.0`（仓库 `https://maven.pkg.github.com/grandtheory/lattice`，id `github`，v47 起）。
- 本地构建需在 `~/.m2/settings.xml` 配置 `github` server：用户名填 GitHub 账号，密码填有 `read:packages` 的 token（只放本机，不提交真实 token）；CI/online/staging 已通过 `LATTICE_PACKAGES_TOKEN` 与 `setup-java` 注入。
- 本地 Agent 集成默认关闭：`moss.portal.local-agent.enabled=false`；启用时在私有部署的 `portal.env`/`instance.env` 配置 `MOSS_PORTAL_LOCAL_AGENT_ENABLED`、`MOSS_LATTICE_HTTP_URL`、`MOSS_LATTICE_GATEWAY_URL`、`MOSS_LATTICE_CALLER_TOKEN`、`MOSS_LATTICE_ADMIN_TOKEN`（缺任一即 fail-closed 禁用），详见 [ADR 0051](../../docs/decisions/0051-portal-main-agent-nodes-and-local-project-agent-readonly.md)。
- 产物：`services/portal/target/moss-portal-0.1.0-SNAPSHOT.jar`（`core` jar 内嵌在 `BOOT-INF/lib/`，无需单独部署 `core`）。
- 部署目录、`moss-portal.service`、启动脚本与 artifact 名保持不变（见 `deploy/` 与 `.github/workflows/online-build.yml`/`staging-build.yml`）。
