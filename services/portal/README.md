# moss-portal

服务端 Moss Web 入口（原 `core/portal`，v46 迁入 `services/portal`）：Spring Boot 可执行 jar，主类 `io.github.grandtheory.moss.portal.MossPortalApplication`，artifactId `moss-portal`。负责 OIDC 登录/安全/Cookie/会话、每个 Principal 的 Host 管理、`/workbench/**` HTTP/WebSocket/SSE 反代、Thymeleaf 页面、Host 状态、通知 API 与门户审计；共享业务内核来自同一版本的 `core` Maven 制品。行为、配置、模板/静态资源与对外路由保持不变。决策见 [ADR 0050](../../docs/decisions/0050-core-shared-kernel-and-two-services.md)。

## 本地构建与验证

先安装同版本 `core` 制品（CI/online/staging/本地流程一致）：

```bash
mvn -B -ntp -f core/pom.xml install -DskipTests
mvn -B -ntp -f services/portal/pom.xml verify
```

- `core` 制品（`moss-domain`、`moss-application`、`moss-adapter-*`、`moss-harness`）由 `core/pom.xml install` 安装到本地 Maven 仓库；portal 构建不需要 GitHub Packages 凭据，也不依赖 `lattice-sdk`。
- 产物：`services/portal/target/moss-portal-0.1.0-SNAPSHOT.jar`（`core` jar 内嵌在 `BOOT-INF/lib/`，无需单独部署 `core`）。
- 部署目录、`moss-portal.service`、启动脚本与 artifact 名保持不变（见 `deploy/` 与 `.github/workflows/online-build.yml`/`staging-build.yml`）。
