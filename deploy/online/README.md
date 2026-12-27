# 生产运行手册

生产是 `moss-prod` 上的**单实例**门户：一个 `moss-portal.service`、一个 release 目录、一个稳定主域名（旧域名仅 301）。决策见 [ADR 0011](../../docs/decisions/0011-production-principal-uid-launch.md)；单域名部署契约见 [v12 技术设计](../../docs/versions/v12-online-deploy/technical-design.md)，主/旧域名的现行规则见 [v21 技术设计](../../docs/versions/v21-domain-fallback/technical-design.md)。

主机：`moss-prod` `106.15.67.224`（内网 `172.16.1.220`），2c8G。Hermes 0.23 的容器与目录保留在 8643（2026-12-14 起容器已停，不会自启）；**不要动**它的容器、compose、`.env.023` 与 `/opt/moss` 下 0.23 的目录。本目录的脚本只写 `/srv/moss/prod`、`/opt/moss/prod`、`/etc/moss`、`/etc/nginx/conf.d/moss-prod.conf`（以及瞬态的 `moss-prod.conf.tmp.*` 与 `moss-prod.conf.bak.*`）、`/etc/systemd/system/moss-portal.service`、`/usr/local/sbin/moss-online*.sh`、`/var/lib/moss/prod`、`/var/log/moss`、`/var/www/letsencrypt` 与运行时锁 `/run/lock/moss-online.lock`；bootstrap 还会创建 `moss` 系统用户（含 `/home/moss`）并 enable unit。不写 0.23 的目录。

## 一次性主机准备（所有者）

1. 安装运行时：Java 25、Node 24.22.3+（或 26.13.1+，DSH 0.2.3 的 `engines`）、`dsh` 与 `pnpm`（确保 `dsh`/`pnpm` 在系统 PATH）、nginx、`curl`、`rsync` ≥ 3.1、`flock`、`iproute2`（`ss`）、`runuser`、`setpriv`、`setsid`、`cmp`、`mktemp`、`tar`、`openssl`（证书域名检查；缺 `-checkhost` 时该项跳过）；切换/回切验证还需要 `dig`（bind-utils，可在操作者机器上）。SkillMaster CLI（`skmr`）不用手工装：bootstrap 按 `deploy/skmr.env` 钉住的版本下载并校验，装到 `/usr/local/bin`；每次部署再用发布产物刷新（同样校验）。
2. DNS：主域名与（可选）旧域名的 A 记录都指向 `106.15.67.224`。当前主域名是 `moss.skillmasterai.com`（已备案），旧域名 `moss.grandtheory.cn` 只做 301。
3. 证书：用 acme.sh 的阿里云 DNS 方式按域名分别签发，主域名装到独立目录，旧域名保留自己的目录（示例：`/etc/moss/tls-skillmaster/` 与 `/etc/moss/tls/`；目录 0700 root）：

   ```bash
   # 在主机上，使用 acme.sh 已配置的阿里云 DNS 凭据（dns_ali）
   sudo install -d -m 700 -o root -g root /etc/moss/tls /etc/moss/tls-skillmaster
   sudo acme.sh --issue --dns dns_ali -d moss.skillmasterai.com
   sudo acme.sh --install-cert -d moss.skillmasterai.com \
     --key-file /etc/moss/tls-skillmaster/privkey.pem \
     --fullchain-file /etc/moss/tls-skillmaster/fullchain.pem \
     --reloadcmd "systemctl reload nginx"

   # 旧域名继续用自己的证书（回切时它会变回主域名）
   sudo acme.sh --issue --dns dns_ali -d moss.grandtheory.cn
   sudo acme.sh --install-cert -d moss.grandtheory.cn \
     --key-file /etc/moss/tls/privkey.pem \
     --fullchain-file /etc/moss/tls/fullchain.pem \
     --reloadcmd "systemctl reload nginx"
   ```

4. 运行布局脚本（在仓库 checkout 里，脚本没有可执行位时用 `bash`）：

   ```bash
   sudo MOSS_PROD_DOMAIN=moss.skillmasterai.com \
        MOSS_PROD_LEGACY_DOMAINS=moss.grandtheory.cn \
        MOSS_TLS_CERT=/etc/moss/tls-skillmaster/fullchain.pem \
        MOSS_TLS_KEY=/etc/moss/tls-skillmaster/privkey.pem \
        MOSS_TLS_LEGACY_CERT=/etc/moss/tls/fullchain.pem \
        MOSS_TLS_LEGACY_KEY=/etc/moss/tls/privkey.pem \
        bash deploy/online/bootstrap.sh
   ```

   `MOSS_PROD_DOMAIN` 是唯一反代到 portal 的主域名；`MOSS_PROD_LEGACY_DOMAINS` 只允许一个旧域名（80 上除 ACME challenge 外 301、443 上 301 到主域名）。每个域名用自己的证书，路径由 `MOSS_TLS_*` / `MOSS_TLS_LEGACY_*` 给出；渲染逻辑在 `deploy/online/render-nginx.sh`，可离线跑 `deploy/online/test-render-nginx.sh` 验证。**裸跑 bootstrap（不带 `MOSS_*`）会拒绝移除当前配置里已有的任何 `server_name`（主或旧）**；必须显式传当前主/旧域名与证书，确实要移除时才设 `MOSS_ALLOW_DROP_LEGACY=1`。

   bootstrap 幂等：建 `moss` 用户、`/srv/moss/prod`（含 `storage/`）、`/opt/moss/prod`、unit、nginx site；按 `deploy/skmr.env` 安装钉住的 `skmr` 到 `/usr/local/bin`；用 `dsh plugin install`（pnpm，stdin 关闭）安装共享 DSH profile 的依赖（安装后约 111 MB，首次下载缓存峰值可能到 GB 级），再启动一次 dsh 验证，最后写 `.moss-prewarmed` 与 `.moss-deps` 标记。bootstrap 会在 `install-profile.mjs` 之后补 `strictDepBuilds: false`，所以回滚到旧 SHA 也能安装；安装期间临时给 `moss` 写权限，任何退出路径都会恢复 root 属主与只读位。**依赖集变化**（`install-profile.mjs` 改了依赖或 `pnpm-workspace.yaml` 的 overrides）时必须重跑 bootstrap，部署会拒绝而不是静默使用旧 `node_modules`；`.moss-deps` 只哈希 `package.json`，而 `package.json` 里记录了 workspace 文件的摘要，所以只改 overrides 也会触发重装。只改插件文件时部署会自动刷新。安装中断后重跑会因 `.moss-deps` 缺失/不匹配而重新安装。**已有主机刷新 profile 依赖前先 `systemctl stop moss-portal`**：bootstrap 会重写共享 `node_modules`，旧 Host 可能短时 import 失败；deploy 会重启 unit。**旧 jar 的 provision 会把 `storage/`、`principals/` 改回 0711**，所以 hotfix 的 bootstrap 与 deploy 之间保持 portal 停止，避免旧代码把权限改回去。

### SkillMaster CLI（`skmr`）

- 版本与各平台 tarball 的 SHA-256 钉在 `deploy/skmr.env`；构建时下载校验并随发布产物分发，bootstrap 与每次部署用同一份校验后原子装到 `/usr/local/bin/skmr`（root 属主、0755）。
- bootstrap 同时装 `/usr/local/sbin/skmr` wrapper：DSH 的 bash 工具只注入 `DSH_*`，Host 进程里的 `SKILLMASTER_API_KEY` 不会进模型 shell；wrapper 优先用 `moss-skillmaster` 通过 shellEnv 注入的 `DSH_SKILLMASTER_HOME`（隔离模式可回退 `$DSH_HOME`）定位 Principal home，读取 `skillmaster/api.key`（0600，由 `moss-skillmaster` 在 `agent/created` 写入），再转成 `SKILLMASTER_API_KEY`/`SKILLMASTER_HOME` 调真实二进制。没有 key 时 wrapper 仍会设置 `SKILLMASTER_HOME`，`skmr` 按退出码 4 报凭据不可用。
- Host 给 `skmr` 子进程强制 `SKILLMASTER_AUTO_UPDATE=0`；模型 bash 只拿 `DSH_*`，所以 wrapper 同时 `export SKILLMASTER_AUTO_UPDATE=0 SKILLMASTER_REPORT=0`，保证模型直接跑 `skmr` 时也不自升级/上报。升级流程：本地/预发 `skmr self update` 验证 → 改 `deploy/skmr.env` 的版本与 checksum（取自 `https://dl.skillmasterai.com/checksums.txt`）→ 跑 CI 与 A3/A5/A12 → 已有主机第一次装 wrapper 必须重跑一次 bootstrap；之后的正常部署只覆盖 `/usr/local/bin/skmr` 真实二进制，wrapper 保留。
- `host-check.sh` 要求 `skmr` 在 `moss` 的 service PATH 里，并要求 `/usr/local/sbin/skmr` wrapper 与 `/usr/local/bin/skmr` 二进制都存在；没装或路径不可达会直接报 FAIL。

### 出口代理（mihomo）

- `deploy/egress/egress.env` 钉 mihomo 与 geosite 的版本、目标架构（`EGRESS_ARCH=amd64`）和 SHA-256；geosite 用 Loyalsoldier 的日期 tag（不可变），不跟随 MetaCubeX 的可变 `latest`。Online Build 用 `deploy/egress/fetch.sh` 下载校验，并用刚下载的 mihomo + geosite 解析一份假凭据配置（`mihomo -t`），再上传 `moss-online-egress`；主机不在运行期从 GitHub 下载。
- Online Deploy 用 `deploy/egress/render.sh` 从 `PROD_EGRESS_PROXIES_JSON`（机场节点的 trojan JSON 数组）渲染 `mihomo-config.yaml` 与 `egress.conf`，随 `incoming/<sha>/` 上传；`deploy.sh` 的 `install_egress()` 在切 `current` 前校验 SHA、用新二进制跑 `mihomo -t`、备份现有文件、原子替换、装 `mihomo.service` 与 portal 的 `EnvironmentFile` drop-in，再 `systemctl enable mihomo` + `systemctl restart mihomo`。替换/`daemon-reload`/restart/健康检查失败会恢复上一份配置并重启旧配置，deploy 停在旧 release；`enable` 失败只告警。
- 规则：私网/`GEOSITE,cn`/`DOMAIN-SUFFIX,cn`/`xiaomimimo.com`/`deepseek.com`/`skillmasterai.com`/`aliyuncs.com`/`feedcoopapi.com`/`grandtheory.cn`/`qq.com` 直连，其余走机场节点（香港/台湾节点优先，自动 url-test；不通时故障转移到其余节点）；另有 7891 绑定 `egress` 选择组（默认机场、可切直连）、7892 强制直连，预留给未来的精细控制。模型不选择线路。
- **从手工方案迁移**：首次用本版本部署前，先确认没有手工启动的 mihomo 进程占着 7890（`systemctl` 同名 unit 会被覆盖并 restart；手工进程不会被自动停）。部署后 `/etc/systemd/system/mihomo.service` 与 portal 的 drop-in 会被覆盖成生成版；确认 `/opt/moss/prod/egress/version` 存在、`host-check.sh` 的 egress 项全绿后，手工删除旧的 `/opt/mihomo/`（里面有旧配置与住宅凭据副本）和旧的 `upstream.url`/`sub.url` 等临时文件。旧 `/opt/mihomo` 不会被部署脚本自动删除。
- 回滚到没有 egress 产物的旧 build：workflow 先用 GitHub API 判断目标 build 是否有 `moss-online-egress`，没有就跳过渲染/上传；确认有却下载失败会直接失败，不会静默沿用旧出口。`install_egress()` 保留主机现有安装；不会因为回滚删掉出口服务。
- 网络连通性不在 `host-check.sh` 里硬判（避免住宅抖动阻塞部署）；用 `bash deploy/egress/smoke.sh` 单独验证外网站点与国内直连（国内端点拿到 2xx/3xx/4xx 即算连通，5xx 记失败；耗时只供人工参考）。Staging 不在 v31 范围。

5. 检查主机：

   ```bash
   sudo bash deploy/online/host-check.sh
   ```

6. 数据库：Moss RDS（PG17）上的 `moss_prod` 库与角色 `moss_prod`（DDL + DML，Flyway 与运行共用），RDS 白名单加 `172.16.1.220/32`。`PROD_DB_URL` 必须是 JDBC URL，例如 `jdbc:postgresql://<host>:5432/moss_prod`。不要复用旧的 `moss` 库（线上 0.23 的 schema 在里面）。

## GitHub `production` Environment

在 `grandtheory/moss` 的 `production` Environment 设置。业务值一律用 `PROD_*` 名，避免 GitHub 回退到仓库级的 `STAGING_*`：

| 类型 | 名称 |
|---|---|
| variable | `PROD_DEPLOY_HOST`（`106.15.67.224`）、`PROD_DEPLOY_USER`（root） |
| secret | `PROD_DEPLOY_KEY`、`PROD_KNOWN_HOSTS` |
| variable | `PROD_BASE_URL`（`https://moss.skillmasterai.com`）、`PROD_PORT`（`18700`） |
| variable | `PROD_OIDC_ISSUER`（`https://id.admin.skillmasterai.com`）、`PROD_OIDC_CLIENT_ID`（`moss-web`） |
| secret | `PROD_OIDC_CLIENT_SECRET` |
| variable | `PROD_ALLOWED_SUB`（可选；留空=按 GT 授权开放，填一个 sub 仅作应急收窄）、`PROD_AUDIENCE`、`PROD_REQUIRED_ROLE` |
| variable | `PROD_DB_URL`、`PROD_DB_USER`；secret `PROD_DB_PASSWORD` |
| variable | `PROD_DSH_PROFILE`（`moss-web`）；可选 `PROD_PROVIDER`、`PROD_MODEL`（留空则 portal 用默认 `moss`/`auto`；推荐显式 `moss`/`auto`）；secret `PROD_MODEL_API_KEY`（Xiaomi MiMo key，渲染为 `XIAOMI_API_KEY`）与 `PROD_DEEPSEEK_API_KEY`（DeepSeek key，渲染为 `DEEPSEEK_API_KEY`；v40 默认自动模式非高峰与高峰都需要，部署前必须设置） |
| variable | `PROD_TOOL_GUARD_ALLOW`、`PROD_TENANT_ID`（默认 `t_prod`）、`PROD_HOST_MAX_ACTIVE`（未设置时生产默认 10）、`PROD_SESSION_*`（可选） |
| secret | `PROD_SKILLMASTER_KEYS`（v29；Principal displayName → `skm_…` 的 JSON 对象；不设置时 SkillMaster 技能不可用，插件 skill 不受影响） |
| variable | `PROD_SKILLMASTER_CONSOLE_URL`（v29 可选；不设置时用 `https://console.skillmasterai.com/`） |
| secret | `PROD_EGRESS_PROXIES_JSON`（机场 trojan 节点 JSON 数组：`name/type/server/port/password/udp/sni`；部署时渲染进 mihomo 配置，不写进 `portal.env`，不进仓库） |
| secret | `PROD_WEB_SEARCH_KEY`（v31；火山引擎联网搜索 API key；渲染进 `portal.env` 的 `WEB_SEARCH_KEY`，Host 插件读取） |
| variable | `PROD_ANDROID_PACKAGE_NAME`、`PROD_ANDROID_SHA256_FINGERPRINTS`（可选；配置后 `/.well-known/assetlinks.json` 返回 200，供 TWA 使用，见 [`deploy/android-twa/README.md`](../../deploy/android-twa/README.md)） |
| variable | `PROD_LOCAL_AGENT_ENABLED`（可选，v47：本地 Agent 只读集成开关，缺省 `false`；渲染为 `MOSS_PORTAL_LOCAL_AGENT_ENABLED`）、`PROD_LATTICE_HTTP_URL`、`PROD_LATTICE_GATEWAY_URL`（可选，v47：Lattice 控制面 HTTP/WS 地址，仅从私有配置填，占位 `https://<lattice-host>` / `wss://<lattice-host>/ws/agent-gateway`，不进仓库） |
| secret | `PROD_LATTICE_CALLER_TOKEN`、`PROD_LATTICE_ADMIN_TOKEN`（可选，v47：Portal 调 Lattice 只读 API 的 caller token 与管理面 `X-Admin-Token`；仅放 `production` Environment secret 或主机 `portal.env`，渲染为 `MOSS_LATTICE_CALLER_TOKEN`/`MOSS_LATTICE_ADMIN_TOKEN`；未设时功能保持关闭） |

v47 本地 Agent 集成为可选能力：`PROD_LOCAL_AGENT_ENABLED=true` 时必须同时提供 `PROD_LATTICE_HTTP_URL`、`PROD_LATTICE_GATEWAY_URL`、`PROD_LATTICE_CALLER_TOKEN`、`PROD_LATTICE_ADMIN_TOKEN`，否则 Portal 启动后 fail-closed 禁用并记录不含值的启用失败原因；真实地址与 token 只放私有配置，不写进公开文档/仓库。用 `gh variable set` / `gh secret set --env production` 填入，不要把值写进仓库或命令历史。`PROD_SKILLMASTER_KEYS` 的键是 Moss 里显示的 Principal 名称（OIDC `name`，不是登录用户名）；手工跑 bootstrap 时如需非默认控制台，额外带 `MOSS_SKILLMASTER_CONSOLE_URL=…`（profile 安装时写进面板）。v40 起 `MOSS_API_KEY_ENV` 不再写死，由 portal 按 `PROD_PROVIDER` 推导（`deepseek`→`DEEPSEEK_API_KEY`，其他→`XIAOMI_API_KEY`）；`PROD_PROVIDER` 只设 `deepseek` 时 `PROD_MODEL` 也可留空，由 portal 推导 `deepseek-flash`。建议同时设置 `PROD_KNOWN_HOSTS`；缺省时 SSH 使用 `accept-new`。`PROD_PORT` 渲染进 `portal.env` 的 `MOSS_PORTAL_PORT`；主机 nginx 的 `MOSS_PROD_PORT` 必须与它一致（改端口后要带同一个值重跑 bootstrap），否则部署会被 `require_nginx_matches` 拒绝。

## 构建与部署

`main` push 触发 Online Build，先等同 SHA 的 CI 成功才产出 artifact；产物绑定该 SHA。

```bash
# 构建
gh run list --workflow online-build.yml --branch main

# 部署 main 顶端（必须从 main dispatch）
gh workflow run online-deploy.yml --ref main

# 回滚：指定一个仍有 Online Build、且在 main 上的旧 SHA
gh workflow run online-deploy.yml --ref main -f sha=<40hex>

# 负向测试：非 main ref、无 Online Build，都应在 upload 前失败
```

工作流只部署同时满足“Online Build 成功 + CI 成功 + SHA 是 main 祖先”的提交。正常流程下后两道门不可构造（Build 只在 main、且同 SHA 的 CI push 成功后才产出），它们是防止旧 artifact/异常流程的防御门。主机脚本先做 sha256 比对，`moss-online.sh`、`moss-online-host-check.sh` 与 `moss-online-bootstrap.sh` 三个都必须与 **dispatch ref（`main`）** 一致；它们始终由 main 的 workflow 校验，改了它们要先合入 `main` 并在主机上重跑 bootstrap。`deploy/online/moss-portal.service.in` 不在 sha256 门禁里，且只由 `bootstrap.sh` 安装（只 `daemon-reload`、不重启门户）：改了 unit 模板要先合入 `main`、在主机重跑 bootstrap，再 dispatch 部署（会重启门户）或手工 `systemctl restart moss-portal.service`；之后用 `tr '\0' '\n' < /proc/$(systemctl show -p MainPID --value moss-portal.service)/environ | grep '^MOSS_HOST_'` 核对运行进程的实际环境（`systemctl show -p Environment` 只反映 unit 配置），并确认 `/etc/moss/prod/portal.env` 没有覆盖 `MOSS_HOST_*`（生产预设建议不覆盖；若覆盖，`host-check.sh` 按生效值校验，仍要求相等约束）。`host-check.sh` 会拒绝 `MemoryHigh!=MemoryMax` 或 `MOSS_HOST_MEMORY_HIGH!=MAX`（提醒重跑 bootstrap / 去掉 portal.env 覆盖），运行中门户进程的 `MOSS_HOST_*` 与生效值不一致时打印 warning。

回滚到**依赖集不同**的旧 SHA 时，deploy 会以“profile dependency set changed”拒绝。主机上的脚本必须留在 `main`（否则 sha256 门禁失败），依赖则要取自目标 SHA 的 `web/src`：

```bash
# 在主机上的 main checkout 里
git fetch origin && git checkout main && git pull --ff-only
git checkout <old-sha> -- web/src
# 示例是 2026-12-12 的角色布局；按「域名切换与回切」里当前角色的变量照抄。
# 裸跑会因“现有配置里的 server_name 会被移除”而被 bootstrap 拒绝。
# 旧域名已主动退役时，不要带 MOSS_PROD_LEGACY_DOMAINS。
sudo MOSS_PROD_DOMAIN=moss.skillmasterai.com \
     MOSS_PROD_LEGACY_DOMAINS=moss.grandtheory.cn \
     MOSS_TLS_CERT=/etc/moss/tls-skillmaster/fullchain.pem \
     MOSS_TLS_KEY=/etc/moss/tls-skillmaster/privkey.pem \
     MOSS_TLS_LEGACY_CERT=/etc/moss/tls/fullchain.pem \
     MOSS_TLS_LEGACY_KEY=/etc/moss/tls/privkey.pem \
     bash deploy/online/bootstrap.sh
git checkout HEAD -- web/src
```

bootstrap 用 main 的脚本与 unit、目标 SHA 的 `web/src` 重装共享 profile（pnpm 的 `strictDepBuilds: false` 由 bootstrap 自己补，不依赖旧 SHA 的脚本）；完成后再 dispatch 那个旧 SHA。

> **2026-12-13 hotfix 后的回滚副作用**：回滚到 `0746e0a` 或更旧 SHA 后，旧 jar 的 provision 会把 `storage/` 与 `principals/` 改回 0711，附件上传再次失败；`/usr/local/sbin/skmr` wrapper 会保留，但旧版 `moss-skillmaster` 不写 `api.key`，SkillMaster 回到修复前状态。下次正向部署前必须再跑一次 bootstrap（并在 bootstrap 与 deploy 之间保持 portal 停止），否则新的 host-check 会失败。

## 域名切换与回切

生产对外基址只由 `PROD_BASE_URL` 决定；旧域名只做 301。2026-12-12 因 `grandtheory.cn` 备案阻断切换到 `moss.skillmasterai.com`，决策见 [ADR 0024](../../docs/decisions/0024-domain-fallback-under-icp-block.md)。

**顺序很重要**：先让主机 nginx 认识新主域名，再改 `portal.env` 并部署。反过来，`deploy.sh` 的 `require_nginx_matches` 会拒绝（nginx 与 incoming `portal.env` 不一致）；若本次还改了 `bootstrap.sh`，主机上的旧副本也会被 sha256 门禁拦下。bootstrap 与部署之间有一个短窗口：nginx 已指向新主域名、portal 仍按旧基址生成登录跳转与 WebSocket Origin 允许列表，打开中的工作台可能短暂断线；两步紧挨着做，不要在中间停留。

切换步骤（以 2026-12-12 切到 `moss.skillmasterai.com` 为例）：

1. **DNS**（控制台操作，无命令）：新主域名 A 记录指向 `106.15.67.224`。验证：
   ```bash
   dig +short moss.skillmasterai.com      # 期望 106.15.67.224
   ```
2. **证书**：按「一次性主机准备」第 3 步为新主域名签发并安装到独立目录。验证：
   ```bash
   sudo openssl x509 -in /etc/moss/tls-skillmaster/fullchain.pem -noout -checkhost moss.skillmasterai.com
   # 期望：moss.skillmasterai.com does match certificate
   ```
3. **主机**：在主机上从与即将部署的 commit 一致的 checkout 里，先移走手写的站点文件，再带主/旧域名重跑 bootstrap（残留同名站点会被 bootstrap 拒绝）。bootstrap 失败时把备份移回，避免新域名失去唯一 vhost：
   ```bash
   # 主机上的 main checkout
   git fetch origin && git checkout main && git pull --ff-only
   hand="/etc/nginx/conf.d/moss-skillmaster.conf"
   bak="/root/moss-skillmaster.conf.bak.$(date +%F)"
   [ -e "$hand" ] && sudo mv "$hand" "$bak" || true   # 可重复执行
   if ! sudo MOSS_PROD_DOMAIN=moss.skillmasterai.com \
             MOSS_PROD_LEGACY_DOMAINS=moss.grandtheory.cn \
             MOSS_TLS_CERT=/etc/moss/tls-skillmaster/fullchain.pem \
             MOSS_TLS_KEY=/etc/moss/tls-skillmaster/privkey.pem \
             MOSS_TLS_LEGACY_CERT=/etc/moss/tls/fullchain.pem \
             MOSS_TLS_LEGACY_KEY=/etc/moss/tls/privkey.pem \
             bash deploy/online/bootstrap.sh; then
     [ -e "$bak" ] && sudo mv "$bak" "$hand" || true
     sudo nginx -t && sudo systemctl reload nginx
     echo "bootstrap failed; hand-written site restored (if it existed)" >&2
   fi
   sudo nginx -t        # 期望：syntax is ok / test is successful
   ```
4. **GT**：`GT_MOSS_REDIRECT_URIS` 同时保留旧、新回调，然后重新 dispatch GT 的 `online-deploy.yml`（main）：
   ```bash
   gh variable set GT_MOSS_REDIRECT_URIS -R grandtheory/grandtheory \
     --body "https://<旧域名>/login/oauth2/code/grandtheory,https://<新域名>/login/oauth2/code/grandtheory"
   gh workflow run online-deploy.yml -R grandtheory/grandtheory --ref main -f release=new
   ```
   期望：run 成功；对两个 `redirect_uri` 调 `authorize` 都是 302（不是 400）。该 workflow 名与 `-f release=new` 已在 2026-12-12 实际执行成功。
5. **Moss**：改 `production` Environment 的 `PROD_BASE_URL`（不是仓库级；Environment 值优先），再 dispatch 本仓 `online-deploy.yml`（main）。部署会用新值重渲染 `portal.env` 并重启 portal：
   ```bash
   gh variable set PROD_BASE_URL -R grandtheory/moss --env production \
     --body "https://<新域名>"
   gh workflow run online-deploy.yml -R grandtheory/moss --ref main
   ```
   期望：host-check 通过；`portal.env` 的 `MOSS_PORTAL_BASE_URL` 与 `MOSS_OIDC_REDIRECT_URI` 变成新域名。
6. **验证**（旧域名的 301 要在主机上验，境内公网可能先被备案阻断；`127.0.0.1` 必须指向 `moss-prod`）：
   ```bash
   curl -sSI https://moss.skillmasterai.com/ | head -2
   # 期望：HTTP/2 302，location 指向 /oauth2/authorization/grandtheory
   ssh root@106.15.67.224 \
     "curl -sSI --resolve moss.grandtheory.cn:443:127.0.0.1 'https://moss.grandtheory.cn/x?y=1'" \
     | grep -i '^location'
   # 期望：location: https://moss.skillmasterai.com/x?y=1
   ```
   最后用浏览器在主域名完成一次飞书登录并进入工作台（人工验证）。

**回切**（备案完成后）：把主/旧角色对调，顺序同样是「主机 → GT → Moss」。

1. **证书（无操作）**：两个目录沿用。验证：
   ```bash
   ssh root@106.15.67.224 \
     "openssl x509 -in /etc/moss/tls/fullchain.pem -noout -checkhost moss.grandtheory.cn"
   # 期望：moss.grandtheory.cn does match certificate
   ```
2. **主机**：在已更新到 main 的 checkout 里，用反向参数重跑 bootstrap：
   ```bash
   git fetch origin && git checkout main && git pull --ff-only
   sudo MOSS_PROD_DOMAIN=moss.grandtheory.cn \
        MOSS_PROD_LEGACY_DOMAINS=moss.skillmasterai.com \
        MOSS_TLS_CERT=/etc/moss/tls/fullchain.pem \
        MOSS_TLS_KEY=/etc/moss/tls/privkey.pem \
        MOSS_TLS_LEGACY_CERT=/etc/moss/tls-skillmaster/fullchain.pem \
        MOSS_TLS_LEGACY_KEY=/etc/moss/tls-skillmaster/privkey.pem \
        bash deploy/online/bootstrap.sh
   sudo nginx -t        # 期望：syntax is ok / test is successful
   ```
3. **GT（无操作）**：`GT_MOSS_REDIRECT_URIS` 保持两个回调，无需重新部署身份服务。确认：
   ```bash
   gh variable list -R grandtheory/grandtheory | grep GT_MOSS_REDIRECT_URIS
   # 期望：同时含 moss.grandtheory.cn 与 moss.skillmasterai.com 两个回调
   ```
   若旧回调被删过：补 `gh variable set ...` 并 dispatch GT 的 `online-deploy.yml`（同切换步骤 4）。
4. **Moss**：改 `production` Environment 的 `PROD_BASE_URL` 并 dispatch：
   ```bash
   gh variable set PROD_BASE_URL -R grandtheory/moss --env production \
     --body "https://moss.grandtheory.cn"
   gh workflow run online-deploy.yml -R grandtheory/moss --ref main
   ```
   期望：run 成功；`portal.env` 的基址与回调变回 `moss.grandtheory.cn`。
5. **验证**（主域名用主机 `--resolve` 验；旧域名 `skillmasterai.com` 已备案，可直接公网测）：
   ```bash
   ssh root@106.15.67.224 \
     "curl -sSI --resolve moss.grandtheory.cn:443:127.0.0.1 https://moss.grandtheory.cn/" | head -2
   # 期望：HTTP/2 302
   curl -sSI 'https://moss.skillmasterai.com/x?y=1' | grep -i '^location'
   # 期望：location: https://moss.grandtheory.cn/x?y=1
   ```
6. 浏览器在主域名完成一次飞书登录并进入工作台（人工验证）。

**注意**：改动 `deploy/online/bootstrap.sh` 本身要先合入 `main` 并在主机重跑，部署的 sha256 门禁会拒绝旧脚本（见上一节）。**`PROD_BASE_URL` 缺失时流水线会静默回落到被阻断的旧域名**，切换/回切前后都先核对 Environment 变量。

## 登录准入

- 默认开放：任何通过 GT 校验（`iss`、`aud=moss`、human、`roles` 含 `moss`）的账号都可登录；首次登录自动建 Principal 并分配 UID。**谁能用由 GT 的 `access_grant` 决定**，Moss 不维护名单。
- 给成员开通：在 GT 生产库给该 Principal 授予 `moss` 系统的 `moss` 角色；撤权也在 GT 做，最长一个 access token 周期（10 分钟）后生效。
- 应急收窄：给 `production` Environment 设 `PROD_ALLOWED_SUB=<sub>` 并重部署；清空即恢复开放。

## 容量

- Host 懒启动，空闲 8 小时回收（`MOSS_PORTAL_HOST_IDLE` 可覆盖）；`MOSS_PORTAL_HOST_MAX_ACTIVE`（试点 10）只限制同时运行的 Host，不限制已建档 Principal 数。
- 主机规格（2026-12-21 起）：`ecs.u1-c1m4.large`（2C 8G），40G ESSD，公网 `106.15.67.224`。8 小时常驻意味着关掉页签后 Host 仍会保留约 8 小时（可能跨日），同时活着的 Host 数会比 30 分钟时更多。10 是上限，不预分配内存，但每个 Principal UID 的 cgroup 有独立内存上限（见下）——同一 UID 的 Host、会话 runtime 与工具子进程共享该上限，单个用户的失控任务只在自己 cgroup 内被杀，不再拖死整机。上线后按 `free -m`、各 `host-<uid>/memory.current` 与 `memory.events` 观测；持续打满就调低上限或加机器。
- 本机是单实例：Host 映射与 Spring 会话在进程内存。并发持续超过单机容量时，多机 + 负载均衡需要另开单元（粘性会话/共享状态），不是直接加机器。

## 生产隔离（按 Principal UID）

- portal 以 `moss` 运行，带 `CAP_SETUID/SETGID/CHOWN/FOWNER/DAC_OVERRIDE/KILL`；`NoNewPrivileges=true`、`ProtectSystem=strict`、`PrivateTmp=true`。
- 每个 Principal 的目录在 `/srv/moss/prod/storage/tenants/<tenant>/principals/<principal>`，由 `PosixWorkspaceFiles` 建 0700 并 `chown -R <osUid>`；`storage`、`tenants/<tenant>` 与 `principals` 归 `moss`、**0755**。中间层不能是 0711：DSH 附件库持久化时会对 Principal home 的每一级祖先做 `open(O_RDONLY)` + fsync，Principal UID 没有读权限会在 `open(principals)` 处 EACCES，图片/文件上传全部失败；0755 只暴露目录名，Principal 根仍是 0700。DSH Host 用 `setpriv --reuid=<osUid> --regid=<osUid> --clear-groups --inh-caps=-all --ambient-caps=-all` 启动，`DSH_HOME` 是该 Principal 的 `.dsh-home`。
- 非 0 → 非 0 的 UID 切换不会自动清 caps；必须显式清 inheritable/ambient，否则子进程保留 `CAP_DAC_OVERRIDE/CHOWN/KILL`。
- 共享 profile `/opt/moss/prod/dsh-home/profiles/moss-web` root 所有：`profiles` 顶层 0755，profile 子树 0555/0444（owner 也无写位），other 可读可进入。DSH 每次启动都会重写 `cordis.yml`，设置页保存会把 `cordis.patch.yml` 原子替换为新文件，所以 Principal 的 `.dsh-home/profiles` 不是整目录符号链接，而是**每 Principal 一份 overlay**：`cordis.yml`、`cordis.patch.yml` 与基线 `.moss-cordis-patch.base.yml` 是 Principal UID 所有、0600 的真实文件，`.plugin-manager/` 是真实目录，`node_modules`、`plugins`、`package.json` 等其余条目符号链接到共享 profile。`cordis.patch.yml` 按条目三方合并跟随共享 profile 升级（见 ADR 0012）；`PosixWorkspaceFiles` 负责建立与迁移（旧的整目录符号链接会被替换，旧 `cordis.patch.yml` 符号链接会迁移为副本）；共享 profile 仍是只读。
- DSH 以 `HOME=<principal>/workspace` 启动（XDG、`DSH_AGENTS_HOME` 与 TMPDIR 仍在 Principal 的 `home/`、`tmp/`）。因此模型和用户在 DSH 里写 `~/x` 都落在该 Principal 的 workspace，与 shell 的 cwd 一致；Tool Guard 只在 `HOME == MOSS_WORKSPACE_PATH` 时把 `~/` 归一化为 workspace 相对路径，保证“授权检查的路径”与“实际写入的路径”是同一个（staging 的 `file-isolation=off` 继承 `HOME`，`~` 按无路径上报，需要路径的工具会被拒绝）。
- 启动前校验（`MossRuntimeConfig` 委托 `MossIsolation`）：`setpriv`/`chown` 在 PATH、portal UID < 30000、共享 profile 与 `.moss-prewarmed` 存在且 other 可遍历、`package.json` 与 `.moss-deps` 的 sha256 一致。任一不满足 portal 拒绝启动，不降级为同 UID。
- **内存隔离（[ADR 0037](../../docs/decisions/0037-host-memory-cgroup.md)）**：unit 用 `Delegate=yes` + `DelegateSubgroup=init.scope` 把 `/sys/fs/cgroup/system.slice/moss-portal.service`（不含 portal 自己的 `init.scope`）交给 `moss`；`HostCgroup` 在其中为每个 Principal UID 建 `host-<uid>` 父 cgroup（写 `memory.high`/`memory.max`/`memory.swap.max` 并启用 memory 控制器），每个受管进程再占一个 `host-<uid>/lease-<uuid>` 子 cgroup，父级限额对整个子树生效。同一 UID 的 Host、会话 runtime 与它们派生的全部工具子进程共享这一个上限；每个受管进程启动前在 portal journal 记一条 `Host cgroup ready uid=... path=...`（path 是该 lease）。8G 机型预设：每 Principal `4G`/`4G`/`256M`、整组兜底 `MemoryHigh=6.5G`、`MemoryMax=6.5G`、`MemorySwapMax=512M`、`OOMPolicy=continue`（两层 `High` 均等于 `Max`：`memory.high<max` 的软节流带会在不可回收 anon 上拖死整个 cgroup，2026-12-26 修订，经过见 ADR 0037；超限时内核按 OOM badness 在该 cgroup 内杀一个进程，Host 被杀下次进入 `/` 或 `/portal/enter` 由 `HostManager` 拉起，OOM 杀子进程不会停门户）。阈值由 unit 的 `MOSS_HOST_CGROUP_ROOT`、`MOSS_HOST_MEMORY_HIGH`、`MOSS_HOST_MEMORY_MAX`、`MOSS_HOST_MEMORY_SWAP_MAX` 控制（`portal.env` 中的同名变量优先于 unit `Environment=`；`host-check.sh` 按生效值校验）：`MOSS_HOST_CGROUP_ROOT` 为空时关闭并忽略其余三个（本地开发/staging）；设置后三个限额都必填，取值是带可选 `K`/`M`/`G` 后缀的正整数（1024 进制），HIGH 不得大于 MAX，生产预设要求 HIGH 等于 MAX（`host-check.sh` 校验相等）。配置非法在门户启动即失败；目录/权限/写入失败在 Host 启动时 fail-closed，不降级为无限额。每个进程退出（或启动失败）只清理自己的 lease：写 `cgroup.kill`（内核 ≥ 5.14；更老内核回退为按 `cgroup.procs` 发 SIGKILL）清遗留后代，等成员退出（最多 500ms）后尽力删除空目录，同一 UID 最后一个 lease 释放后再尽力删除父目录；删除失败只记日志，下次启动复用并重写限额。清理时若仍有成员或失败，journal 会有 `host cgroup still has processes path=... pids=...`（INFO）或 `host cgroup cleanup failed path=...`（WARN）。`ProtectControlGroups=false` 放开的是整个 `/sys/fs/cgroup` 的只读挂载；普通 `moss` DAC 可写的只有委派给它的子树（其余仍属 root），但 portal 自身持有 `CAP_DAC_OVERRIDE`，不把这当作门户失陷后的隔离边界；Principal 子进程没有 caps 且对 cgroup 无写权限。

T5 手工验证（用 T4 的两个真实账号，不依赖 harness）：

```bash
# 1. portal 形态（moss + ambient）下切 UID，且子进程 caps 全空
sudo systemd-run --uid=moss --gid=moss --wait --pipe \
  --property=AmbientCapabilities="CAP_SETUID CAP_SETGID CAP_CHOWN CAP_FOWNER CAP_DAC_OVERRIDE CAP_KILL" \
  --property=CapabilityBoundingSet="CAP_SETUID CAP_SETGID CAP_CHOWN CAP_FOWNER CAP_DAC_OVERRIDE CAP_KILL" \
  sh -c 'setpriv --reuid=31001 --regid=31001 --clear-groups --inh-caps=-all --ambient-caps=-all -- sh -c "id -u; grep CapEff /proc/self/status"'
# 期望：31001，CapEff 全 0

# 2. 账号 A/B 各自进入工作台后，看两个 dsh 进程的 UID（不同且 >= 30000）
ps -eo pid,user,args | grep '[d]sh '

# 3. 目录属主与跨 UID 读
stat -c '%U %a' /srv/moss/prod/storage/tenants/<tenant>/principals/<principal>
sudo -u '#<uid2>' cat /srv/moss/prod/storage/tenants/<tenant>/principals/<principal1>/.dsh-home/...
```

`IsolationProbe` 仍可作为独立探针（必须以 root 运行，自带 `p_a`/`p_b`），但它不替代两个真实账号的 T5。

## 运行时排障

- `sudo /usr/local/sbin/moss-online.sh status`：current、unit、端口、健康码。
- `journalctl -u moss-portal -n 200`：portal 日志；Host 子进程的 stdout/stderr 也在这里（token 已脱敏）。
- `systemctl cat moss-portal`、`ls -l /srv/moss/prod /srv/moss/prod/releases`。
- `/etc/moss/prod/portal.env` 为 600 root；不要直接 `cat` 到日志。
- 部署失败：脚本在切换后失败会自动恢复上一 release、env 并重启；切换前失败则旧门户不受影响。共享 profile 按新 release 刷新，回滚不会回退插件文件（ADR 0011 的已知后果）。**回滚到 ADR 0012 修订前的 SHA 前**：回到已实现 overlay 的旧 SHA 时，先删除已迁移 Principal 的 `.dsh-home/profiles/<name>`（或恢复 `cordis.patch.yml` 符号链接并删除 `.moss-cordis-patch.base.yml`）；回到更早的整目录符号链接实现时，删除整个 `.dsh-home/profiles` 或恢复整目录符号链接。否则旧 portal 会拒绝这些 Principal 启动 Host（ADR 0012 的已知后果）。
- 0.23：`docker ps --format '{{.Names}} {{.Status}}' | grep 023`；它的 8643 与本门户的 80/443 互不影响。
