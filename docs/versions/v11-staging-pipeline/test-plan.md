# v11 staging 流水线 · 测试方案

- 状态：v1.1（2026-12-05），待实现
- 需求：[prd.md](prd.md)
- 技术设计：[technical-design.md](technical-design.md)

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 分支保护 | T1 |
| A2 构建产物与缺 jar 失败 | T2、T3 |
| A3 只部署已有 Build 的 SHA | T4 |
| A4 实例健康与可访问 | T5 |
| A5 多实例隔离 | T6 |
| A6 失败清理与旧实例保护 | T7 |
| A7 destroy / cleanup / 上限 | T8 |
| A8 密钥不落日志、缺变量前置失败 | T9 |
| A9 只改流水线 | T10 |
| A10 bootstrap 与 host-check | T11 |

## 用例

### T0 · 静态检查（本地）

- 前置：工作区 `feat/staging-pipeline`；`bash`、`shellcheck`、`ruby`；可选 `actionlint`。
- 步骤：
  1. `bash -n deploy/staging/*.sh`；
  2. `shellcheck deploy/staging/*.sh`；
  3. `ruby -ryaml -e 'Dir[".github/workflows/staging-*.yml"].each { |p| YAML.load_file(p) }'`；
  4. 有 `actionlint` 时 `actionlint .github/workflows/staging-*.yml`；
  5. `python3 scripts/check_docs.py`；
  6. `mvn -B -f core/pom.xml verify`（确认未改业务代码后仍全绿）。
- 期望：全部退出 0。

### T1 · `staging` 分支保护

- 前置：`staging` 已从 `main` 创建；保护规则已配置（`enforce_admins=true`）。
- 步骤：
  1. 在本机基于 `staging` 做空提交，`git push origin staging`（用所有者账号）；
  2. `gh api repos/grandtheory/moss/branches/staging/protection`；
  3. 用一个 PR 合入 `staging`，检查 `verify` 为必需检查。
- 期望：1 被拒绝（管理员也不能绕过）；2 返回 `enforce_admins.enabled=true`、`required_pull_request_reviews` 与 `required_status_checks`；3 PR 的 CI 通过后才能合并。

### T2 · Staging Build 产出候选

- 前置：`staging` 上有一次合并；Actions 可运行。
- 步骤：
  1. 观察 push `staging` 触发的 `Staging Build`；
  2. `gh run download <run-id> -n moss-portal-jar -D /tmp/t2/jar`；
  3. `gh run download <run-id> -n moss-web-src -D /tmp/t2/web`；
  4. `unzip -l /tmp/t2/jar/moss-portal-*.jar`；`tar -tzf /tmp/t2/web/web-src.tar.gz`；
  5. 核对 artifact 的 run `head_sha` 等于 `staging` 顶端。
- 期望：两个 artifact 都存在；jar 含 `BOOT-INF/classes/templates/portal/entry.html`；`web-src.tar.gz` 含 `src/install-profile.mjs`、`src/moss-runtime-plugin.mjs`、`src/moss-tool-guard.mjs`、`src/cordis.patch.yml`；SHA 一致。

### T3 · 缺 portal jar 时 Build 失败

- 前置：一个从 `main` 拉出、删掉 `core/portal` 的临时分支（不合并）；该分支上有 `staging-build.yml`（PR 合并后才有）。
- 步骤：`gh workflow run staging-build.yml --ref <临时分支>`；观察 Build。
- 期望：Build 失败（Maven reactor 找不到 `portal`，或走到 assert 报 `no portal jar at this commit`）；不上传空 artifact。

### T4 · Deploy 拒绝无 Build 的 SHA

- 前置：一个完整 40 位 SHA，它没有成功的 Staging Build；Environment `staging` 的 `STAGING_DEPLOY_HOST/USER/KEY` 已配置。
- 步骤：在 `staging` 上 dispatch，用 `sha` 输入指定该 commit：`gh workflow run staging-deploy.yml --ref staging -f action=deploy -f sha=<40hex>`。
- 期望：在 “Require the Build” 步骤失败，信息包含 `no successful Build for <sha>`；不连接主机。

### T5 · Deploy 创建健康实例

- 前置：T2 的 Build 存在；`STAGING_*` 齐；主机 bootstrap + 模板 + 证书完成；Q4（通配 DNS/证书）已确认，否则本用例 blocked。Q7（Grand Theory 通配 redirect）未满足时只执行 host 链路：用本地 fake OIDC 验证部署与 `/portal` 302，真实 Grand Theory 登录标记未执行（用例记“部分执行”）。
- 步骤：
  1. `gh workflow run staging-deploy.yml -f action=deploy -f instance=t5 --ref staging`；
  2. 从 run 的 step summary 记录 URL；
  3. `curl -fsS <url>/portal.css -o /dev/null -w '%{http_code}'`；
  4. `curl -I <url>/portal`（未登录应 302）；
  5. `ssh` 检查 `systemctl list-units 'moss-preview-t5-*'`、`ss -ltn | grep 185`（应只监听 127.0.0.1）、`/srv/moss/staging/instances/t5/`。
- 期望：3 为 200；4 为 302 `/oauth2/authorization/grandtheory`；unit 为 `moss-preview-t5-<gen>.service` 且 active；实例端口只绑 `127.0.0.1`；目录与 env 权限符合设计。

### T6 · 两个实例并存

- 前置：T5 通过；Q4（通配 DNS/证书）已确认，否则本用例 blocked。Q7 只影响真实登录，不影响两实例并存的验证。
- 步骤：
  1. 用另一个 id（如 `t6`）再部署一次；
  2. 同时访问两个 URL；
  3. 检查两实例的端口、dsh-home、storage、work、tenant 不重叠；
  4. 若 T5 能登录（真实或 fake OIDC），在两个实例各发一条消息或写一条会话；否则跳过；
  5. `destroy t5` 后再访问 `t6`。
- 期望：两个 URL 都 200；端口不同；目录不同；能登录或已写入会话时，数据库里两个 tenant 的 Principal/Session 不互相复用；销毁 t5 后 t6 仍 200。

### T7 · 失败清理与旧实例保护

- 前置：T5 通过；`t5` 已部署且运行（若 T6 已 `destroy t5`，先重新部署 `t5`）。
- 步骤：
  1. **首次创建失败**：用新 id `t7bad`，把 `STAGING_DB_URL` 临时改成不可达的 `jdbc:postgresql://127.0.0.1:1/nope`，部署；
  2. 检查 `t7bad` 的 unit、include、env 与实例目录；
  3. 恢复 `STAGING_DB_URL`，确认 `t5` 仍 200；再临时把它设为坏值，**对已运行的 `t5` 重部署一次**，然后恢复；
  4. 再访问 `t5`，检查它的 unit、include、env 与目录；
  5. 确认没有残留的新 generation unit。
- 期望：1/2 新实例启动失败，健康超时后不留 `moss-preview-t7bad-*` unit、include、env 或半成品目录；3/4 旧 `t5` 仍 200，旧 include/env/目录未被删除，新 generation 被停掉；`list` 仍显示 t5 的 URL。

### T8 · 生命周期与上限

- 前置：T5/T6 通过。
- 步骤：
  1. `list` 输出实例；
  2. 创建到默认上限 4 个实例（未改 `MOSS_PREVIEW_MAX`），再创建第 5 个；
  3. `destroy` 一个后重建；
  4. 对一个运行中的实例把 `created-at` 改成 4 天前，跑 `cleanup 3`；该实例应被跳过；
  5. 用 `systemctl stop $(systemctl list-units --all --no-legend 'moss-preview-<id>-*' | awk '{print $1}')` 停掉它（不删目录），再跑 `cleanup 3`。
- 期望：1 列出 id/SHA/端口/运行状态/URL；2 第 5 个被拒绝并提示上限；3 重建成功；4 运行中实例被跳过；5 已停止的过期实例被删除，其余不受影响。

### T9 · 密钥与前置校验

- 前置：一次成功部署的 run。
- 步骤：
  1. `gh run view <run-id> --log` 与下载的 artifact 中搜索 `STAGING_DB_PASSWORD`、`STAGING_OIDC_CLIENT_SECRET`、`STAGING_MODEL_API_KEY` 的值；
  2. 删除 `STAGING_DEPLOY_HOST` 后 dispatch；
  3. 删除一个业务 required 项（如 `STAGING_ALLOWED_SUB`）后 dispatch；
  4. 检查失败发生在 “Resolve the deployment target” / “Render the instance environment”。
- 期望：1 无命中；2/3 按变量名失败，未连接主机。

### T10 · 只改流水线

- 前置：PR 分支。
- 步骤：`git fetch origin main && git diff --name-only origin/main...HEAD`；检查 `core/`、`web/` 无改动；`git diff origin/main...HEAD -- README.md` 确认根 README 只有 `deploy/staging/` 一行。
- 期望：只有 `.github/workflows/staging-*.yml`、`deploy/staging/**`、`docs/versions/v11-staging-pipeline/**`、`docs/decisions/0010-*.md`、根 `README.md` 的 `deploy/staging/` 一行，以及（由所有者改的）`release.md`。

### T11 · bootstrap 与 host-check

- 前置：共享预发机；root；Java 25、Node、`dsh`、nginx、证书已按 runbook 准备。
- 步骤：
  1. `sudo bash deploy/staging/bootstrap.sh`；
  2. 按 runbook 预热 `/opt/moss/staging/template/dsh-home`；
  3. `sudo bash deploy/staging/host-check.sh`；
  4. 检查用户、目录、nginx include、模板 `profiles/<profile>/node_modules`、证书路径、`moss` 用户 PATH 下 java/node/dsh；
  5. 临时移走模板（`mv /opt/moss/staging/template/dsh-home{,.bak}`），再跑 host-check，确认按名字报 `DSH template profile ... is not installed`，然后恢复。
- 期望：bootstrap 幂等；模板预热后 host-check 退出 0；移走模板后按名字报错；不渲染任何密钥、不启动服务。

## 环境与数据

- **本地**：macOS/Linux，JDK 25、Maven 3.9+、`bash`、`shellcheck`、`ruby`；可选 `actionlint`。静态检查与 `mvn verify` 不依赖预发机。
- **GitHub**：仓库 `grandtheory/moss`；Environment `staging`；`staging` 分支保护；Actions 可用。
- **预发机**：SkillMaster staging ECS `106.15.158.236`（内网 `172.16.1.223`）；Java 25、Node、`dsh`、nginx、`runuser`、`tar`、`rsync`（≥ 3.1）；`moss` 用户；证书 `/etc/moss/tls/`。
- **数据**：`moss_staging` 库（Moss RDS PG17，白名单 `172.16.1.223/32`）；测试 principal（`STAGING_ALLOWED_SUB`）；Grand Theory staging `moss-web` client。没有可用 client 时，T5 的登录部分用本地 fake OIDC + 主机上的 portal 验证，v10 T9 仍标记未执行。
- **清理**：`moss-preview.sh destroy <id>`；`cleanup 3`；测试结束删掉实例与 nginx include，不动 SkillMaster 的目录与服务。

## 结果

- 2026-12-05：T0 本地通过（`bash -n`、`shellcheck` 0 告警、两份 workflow YAML 解析、`check_docs.py`、`mvn -B -f core/pom.xml verify` 退出 0）；workflow 的两个 run 块单独 `bash -n` 通过。
- T1–T11：**未执行**。需要 `staging` 分支及保护、GitHub Environment `staging`、预发主机与模板/证书、Moss RDS `moss_staging`、域名与 Grand Theory client 就绪后由所有者执行。未执行项不冒充通过。

## 已知问题

暂无。
