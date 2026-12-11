# 生产运行手册

生产是 `moss-prod` 上的**单实例**门户：一个 `moss-portal.service`、一个 release 目录、一个稳定域名。决策见 [ADR 0011](../../docs/decisions/0011-production-principal-uid-launch.md)，契约见 [v12 技术设计](../../docs/versions/v12-online-deploy/technical-design.md)。

主机：`moss-prod` `106.15.67.224`（内网 `172.16.1.220`），2c4G。Hermes 0.23 继续在 8643 运行；**不要动**它的容器、compose、`.env.023` 与 `/opt/moss` 下 0.23 的目录。本目录的脚本只写 `/srv/moss/prod`、`/opt/moss/prod`、`/etc/moss`、`/etc/nginx/conf.d/moss-prod.conf`、`/etc/systemd/system/moss-portal.service`、`/usr/local/sbin/moss-online*.sh`、`/var/lib/moss/prod`、`/var/log/moss`、`/var/www/letsencrypt` 与运行时锁 `/run/lock/moss-online.lock`；bootstrap 还会创建 `moss` 系统用户（含 `/home/moss`）并 enable unit。不写 0.23 的目录。

## 一次性主机准备（所有者）

1. 安装运行时：Java 25、Node 24.22.3+（或 26.13.1+，DSH 0.2.3 的 `engines`）、`dsh` 与 `pnpm`（确保 `dsh`/`pnpm` 在系统 PATH）、nginx、`curl`、`rsync` ≥ 3.1、`flock`、`iproute2`（`ss`）、`runuser`、`setpriv`、`setsid`、`cmp`、`mktemp`、`tar`、`openssl`（证书域名检查；缺 `-checkhost` 时该项跳过）。
2. DNS：`moss.grandtheory.cn` A 记录指向 `106.15.67.224`。
3. 证书：用 acme.sh 的阿里云 DNS 方式签发，装到 `/etc/moss/tls/{fullchain.pem,privkey.pem}`（`/etc/moss/tls` 0700 root）：

   ```bash
   # 在主机上，使用已有的 sskm / skillmaster 阿里云凭据
   sudo mkdir -p /etc/moss/tls
   sudo acme.sh --issue --dns dns_ali -d moss.grandtheory.cn
   sudo acme.sh --install-cert -d moss.grandtheory.cn \
     --key-file /etc/moss/tls/privkey.pem \
     --fullchain-file /etc/moss/tls/fullchain.pem \
     --reloadcmd "systemctl reload nginx"
   ```

4. 运行布局脚本（在仓库 checkout 里，脚本没有可执行位时用 `bash`）：

   ```bash
   sudo bash deploy/online/bootstrap.sh
   ```

   bootstrap 幂等：建 `moss` 用户、`/srv/moss/prod`（含 `storage/`）、`/opt/moss/prod`、unit、nginx site；用 `dsh plugin install`（pnpm，stdin 关闭）安装共享 DSH profile 的依赖（安装后约 111 MB，首次下载缓存峰值可能到 GB 级），再启动一次 dsh 验证，最后写 `.moss-prewarmed` 与 `.moss-deps` 标记。bootstrap 会在 `install-profile.mjs` 之后补 `strictDepBuilds: false`，所以回滚到旧 SHA 也能安装；安装期间临时给 `moss` 写权限，任何退出路径都会恢复 root 属主与只读位。**依赖集变化**（`install-profile.mjs` 改了依赖）时必须重跑 bootstrap，部署会拒绝而不是静默使用旧 `node_modules`；只改插件文件时部署会自动刷新。安装中断后重跑会因 `.moss-deps` 缺失/不匹配而重新安装。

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
| variable | `PROD_BASE_URL`（`https://moss.grandtheory.cn`）、`PROD_PORT`（`18700`） |
| variable | `PROD_OIDC_ISSUER`（`https://id.admin.skillmasterai.com`）、`PROD_OIDC_CLIENT_ID`（`moss-web`） |
| secret | `PROD_OIDC_CLIENT_SECRET` |
| variable | `PROD_ALLOWED_SUB`（可选；留空=按 GT 授权开放，填一个 sub 仅作应急收窄）、`PROD_AUDIENCE`、`PROD_REQUIRED_ROLE` |
| variable | `PROD_DB_URL`、`PROD_DB_USER`；secret `PROD_DB_PASSWORD` |
| variable | `PROD_DSH_PROFILE`（`moss-web`）、`PROD_PROVIDER`、`PROD_MODEL`；secret `PROD_MODEL_API_KEY` |
| variable | `PROD_TOOL_GUARD_ALLOW`、`PROD_TENANT_ID`（默认 `t_prod`）、`PROD_HOST_MAX_ACTIVE`（未设置时生产默认 10）、`PROD_SESSION_*`（可选） |

用 `gh variable set` / `gh secret set --env production` 填入，不要把值写进仓库或命令历史。建议同时设置 `PROD_KNOWN_HOSTS`；缺省时 SSH 使用 `accept-new`。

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

工作流只部署同时满足“Online Build 成功 + CI 成功 + SHA 是 main 祖先”的提交。正常流程下后两道门不可构造（Build 只在 main、且同 SHA 的 CI push 成功后才产出），它们是防止旧 artifact/异常流程的防御门。主机脚本先做 sha256 比对，`moss-online.sh`、`moss-online-host-check.sh` 与 `moss-online-bootstrap.sh` 三个都必须与 **dispatch ref（`main`）** 一致；它们始终由 main 的 workflow 校验，改了它们要先合入 `main` 并在主机上重跑 bootstrap。

回滚到**依赖集不同**的旧 SHA 时，deploy 会以“profile dependency set changed”拒绝。主机上的脚本必须留在 `main`（否则 sha256 门禁失败），依赖则要取自目标 SHA 的 `web/src`：

```bash
# 在主机上的 main checkout 里
git fetch origin && git checkout main && git pull --ff-only
git checkout <old-sha> -- web/src
sudo bash deploy/online/bootstrap.sh
git checkout HEAD -- web/src
```

bootstrap 用 main 的脚本与 unit、目标 SHA 的 `web/src` 重装共享 profile（pnpm 的 `strictDepBuilds: false` 由 bootstrap 自己补，不依赖旧 SHA 的脚本）；完成后再 dispatch 那个旧 SHA。

## 登录准入

- 默认开放：任何通过 GT 校验（`iss`、`aud=moss`、human、`roles` 含 `moss`）的账号都可登录；首次登录自动建 Principal 并分配 UID。**谁能用由 GT 的 `access_grant` 决定**，Moss 不维护名单。
- 给成员开通：在 GT 生产库给该 Principal 授予 `moss` 系统的 `moss` 角色；撤权也在 GT 做，最长一个 access token 周期（10 分钟）后生效。
- 应急收窄：给 `production` Environment 设 `PROD_ALLOWED_SUB=<sub>` 并重部署；清空即恢复开放。

## 容量

- Host 懒启动，空闲 8 小时回收（`MOSS_PORTAL_HOST_IDLE` 可覆盖）；`MOSS_PORTAL_HOST_MAX_ACTIVE`（试点 10）只限制同时运行的 Host，不限制已建档 Principal 数。
- 8 小时常驻意味着关掉页签后 Host 仍会保留约 8 小时（可能跨日），同时活着的 Host 数会比 30 分钟时更多。10 是上限，不预分配内存：2c4G 上 0.23 占约 1.4G，真正 10 个 Host 同时活着会不够。上线后按 `free -m` 和每个 dsh 进程的 RSS 观测；持续打满就调低上限或加机器。
- 本机是单实例：Host 映射与 Spring 会话在进程内存。并发持续超过单机容量时，多机 + 负载均衡需要另开单元（粘性会话/共享状态），不是直接加机器。

## 生产隔离（按 Principal UID）

- portal 以 `moss` 运行，带 `CAP_SETUID/SETGID/CHOWN/FOWNER/DAC_OVERRIDE/KILL`；`NoNewPrivileges=true`、`ProtectSystem=strict`、`PrivateTmp=true`。
- 每个 Principal 的目录在 `/srv/moss/prod/storage/tenants/<tenant>/principals/<principal>`，由 `PosixWorkspaceFiles` 建 0700 并 `chown -R <osUid>`；中间 `tenants/<tenant>` 归 `moss`。DSH Host 用 `setpriv --reuid=<osUid> --regid=<osUid> --clear-groups --inh-caps=-all --ambient-caps=-all` 启动，`DSH_HOME` 是该 Principal 的 `.dsh-home`。
- 非 0 → 非 0 的 UID 切换不会自动清 caps；必须显式清 inheritable/ambient，否则子进程保留 `CAP_DAC_OVERRIDE/CHOWN/KILL`。
- 共享 profile `/opt/moss/prod/dsh-home/profiles/moss-web` root 所有：`profiles` 顶层 0755，profile 子树 0555/0444（owner 也无写位），other 可读可进入。DSH 每次启动都会重写 `cordis.yml`，所以 Principal 的 `.dsh-home/profiles` 不是整目录符号链接，而是**每 Principal 一份 overlay**：`cordis.yml` 与 `.plugin-manager` 是 Principal UID 可写的真实文件/目录，`node_modules`、`plugins`、`package.json`、`cordis.patch.yml` 等其余条目符号链接到共享 profile。`PosixWorkspaceFiles` 负责建立与迁移（旧的整目录符号链接会被替换）；共享 profile 仍是只读。
- DSH 以 `HOME=<principal>/workspace` 启动（XDG、`DSH_AGENTS_HOME` 与 TMPDIR 仍在 Principal 的 `home/`、`tmp/`）。因此模型和用户在 DSH 里写 `~/x` 都落在该 Principal 的 workspace，与 shell 的 cwd 一致；Tool Guard 只在 `HOME == MOSS_WORKSPACE_PATH` 时把 `~/` 归一化为 workspace 相对路径，保证“授权检查的路径”与“实际写入的路径”是同一个（staging 的 `file-isolation=off` 继承 `HOME`，`~` 按无路径上报，需要路径的工具会被拒绝）。
- 启动前校验（`MossRuntimeConfig` 委托 `MossIsolation`）：`setpriv`/`chown` 在 PATH、portal UID < 30000、共享 profile 与 `.moss-prewarmed` 存在且 other 可遍历、`package.json` 与 `.moss-deps` 的 sha256 一致。任一不满足 portal 拒绝启动，不降级为同 UID。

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
- 部署失败：脚本在切换后失败会自动恢复上一 release、env 并重启；切换前失败则旧门户不受影响。共享 profile 按新 release 刷新，回滚不会回退插件文件（ADR 0011 的已知后果）。
- 0.23：`docker ps --format '{{.Names}} {{.Status}}' | grep 023`；它的 8643 与本门户的 80/443 互不影响。
