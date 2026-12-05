# v10 staging 预检（2026-12-05）

> 这不是 T9 执行记录：staging 环境未接入，T9 未执行。这里只记录可部署产物的构建结果与尚缺的前置。

## 已做

| 检查 | 命令 | 结果 |
|---|---|---|
| 全量构建与测试 | `mvn -B -f core/pom.xml verify` | BUILD SUCCESS；portal 70、harness 245（26 个 PG 用例按本机环境跳过） |
| 可执行 jar | `mvn -B -q -f core/pom.xml -pl portal -am clean package -DskipTests` | `core/portal/target/moss-portal-0.1.0-SNAPSHOT.jar`，31 MB，JDK 25 |
| jar 内容 | `unzip -l` | 含 `BOOT-INF/classes/templates/portal/entry.html`、`static/portal.css`、`application.yml`；clean 构建不含已改名的 `app.html` |
| CI 覆盖 | `.github/workflows/ci.yml` | `core/pom.xml` 的 modules 含 `portal`；CI 跑 check_docs、ADR 编号、`mvn verify`、PG 用例断言与 Linux 隔离探针 |

- 产物 sha256：`cdfab47d4158bf241bc99ee4ed929ada3583bad799a5b2bd7a3471eace3f84e9`
- 该 jar 从**未提交的工作区**构建（`feat/v10-moss-portal@715a133` + 22 个改动），只用于验证打包，**不是可追溯的 staging 候选**。

## 产物边界

- jar 不含 `web/src/`（`install-profile.mjs` 与两个插件）；部署时要单独带这份源码，并把 `MOSS_PORTAL_WEB_ROOT` 指向它（见 [technical-design.md](../technical-design.md) §3）。
- staging 候选必须来自已提交并推送的 commit；当前工作区改动尚未提交（是否提交由所有者定）。
- 发布流水线目前只有 CI；Staging Build / Staging Deploy 尚未实现（见 [`.dev-sop/release.md`](../../../../.dev-sop/release.md)）。M1 的 staging 部署路径需所有者确定：手动私有仓脚本，或先落流水线交付单元。

## 外部前置（均未验证）

- Grand Theory staging：`moss-web` client（授权码 + PKCE、无 consent、`aud=moss`、redirect URI 与 secret 两端一致）、`moss` 系统与角色、测试用户 active grant、`MOSS_PORTAL_ALLOWED_SUB`。
- staging 主机：portal jar、PG（Flyway V1–V6）、DSH profile（首次安装约 1.4G，需预热或缓存）、`XIAOMI_API_KEY`。
- M1 同 UID：staging 只能 `MOSS_PORTAL_FILE_ISOLATION=off` 并接受启动警告，不能当隔离验收。
- 环境变量清单不在此重复，见 [technical-design.md](../technical-design.md) §12.1。

## 下一步

1. 所有者确认 `moss-web` client 与测试账号在 Grand Theory staging 的就绪状态。
2. 所有者决定 staging 部署路径（手动或先落 Staging Build/Deploy）。
3. v10 分支提交、推送、开 PR，CI 绿后作为候选；按 [test-plan.md](../test-plan.md) T9 执行并收证据。
