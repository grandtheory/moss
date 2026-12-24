# Staging 预发运行手册

预发是共享主机上的**隔离 Preview 实例**，不是稳定单实例。决策见 [ADR 0010](../../docs/decisions/0010-staging-is-an-isolated-preview-instance.md)，契约见 [v11 技术设计](../../docs/versions/v11-staging-pipeline/technical-design.md)。

## 一次性主机准备（所有者）

主机：SkillMaster staging ECS `106.15.158.236`（内网 `172.16.1.223`），与 SkillMaster 共用。**不要动**它的 `/opt/skillmaster`、`/etc/skillmaster`、`/srv/skillmaster`。

1. 安装运行时：Java 25、Node 24、`dsh`（按 DSH 文档安装，确保 `dsh` 在 `/usr/local/bin` 等系统 PATH 下）、nginx、`curl`、`rsync`（≥ 3.1，上传用 `--chown`）、`flock`、`ss`（iproute2）、`runuser`、`tar`。
2. 证书：为 `*.staging.skillmasterai.com` 用 DNS-01 签发，放到 `/etc/moss/tls/fullchain.pem` 与 `/etc/moss/tls/privkey.pem`（`chmod 700 /etc/moss/tls`）。
3. 运行布局脚本（脚本在仓库里没有可执行位时用 `bash`）：

   ```bash
   sudo bash deploy/staging/bootstrap.sh
   ```

   bootstrap 还会按 `deploy/skmr.env` 安装钉住的 SkillMaster CLI 到 `/usr/local/bin/skmr`（root 属主、0755），并安装 `/usr/local/sbin/skmr` wrapper（从 `DSH_SKILLMASTER_HOME` 读取 Principal key）；每次 deploy 会用发布产物刷新并校验 SHA-256。Host 侧强制 `SKILLMASTER_AUTO_UPDATE=0`，升级只改 `deploy/skmr.env` 并重跑 bootstrap/部署。

4. 模板 DSH home（每个实例从这里复制，预热后约 107 MB；首次安装下载/缓存可临时到约 1.4G）：

   ```bash
   # 把仓库的 web/src 放到主机临时目录，然后预热一次
   sudo -u moss install -d -m 700 /opt/moss/staging/template/dsh-home
   sudo -u moss env PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
     node /tmp/moss-web-src/install-profile.mjs \
     --home /opt/moss/staging/template/dsh-home \
     --profile moss-web \
     --source /tmp/moss-web-src \
     --dsh-command-json '["dsh"]'
   # 跑一次 dsh，等它把 profile 依赖装完；能打印入口 URL 后停止
   sudo -u moss env DSH_HOME=/opt/moss/staging/template/dsh-home \
     dsh --profile moss-web --no-open --host 127.0.0.1 --port 0
   ```

   模板里应有 `profiles/moss-web/node_modules`；`host-check.sh` 会检查。`STAGING_DSH_PROFILE` 必须与这里的 profile 同名（默认 `moss-web`）。

5. 检查主机：

   ```bash
   sudo bash deploy/staging/host-check.sh
   ```

6. 数据库：在 Moss RDS（PG17）建 `moss_staging` 库与角色，白名单加 `172.16.1.223/32`；角色权限与生产同形（迁移角色 + 应用角色）。`STAGING_DB_URL` 必须是 JDBC URL，例如 `jdbc:postgresql://<host>:5432/moss_staging?sslmode=require`，不能用 `postgresql://` 形式。

## GitHub 配置

Environment `staging` 的变量/密钥见技术设计 §3.3。用 `gh variable set` / `gh secret set` 填入，**不要把值写进仓库或命令历史**。建议同时设置 `STAGING_KNOWN_HOSTS`（主机公钥），缺省时 SSH 使用 `accept-new`。

TWA（v23）另需可选的 `STAGING_ANDROID_PACKAGE_NAME`、`STAGING_ANDROID_SHA256_FINGERPRINTS`；配置后 `/.well-known/assetlinks.json` 才返回 200。TWA 的 host 不能带端口，只能用于 443 的实例；`:8443` 回退只适合浏览器/curl 验证。

v40 起部署渲染要求同时提供 `STAGING_MODEL_API_KEY`（Xiaomi MiMo，渲染为 `XIAOMI_API_KEY`）与 `STAGING_DEEPSEEK_API_KEY`（DeepSeek，渲染为 `DEEPSEEK_API_KEY`）；`STAGING_PROVIDER`/`STAGING_MODEL` 可选，留空默认 `moss`/`auto`（推荐显式设置或留空；设 `deepseek` 时 model 可留空推导 `deepseek-flash`）；`MOSS_API_KEY_ENV` 不再写死，由 portal 按 provider 推导。默认 `moss/auto` 在非高峰使用 DeepSeek。

v29 另需可选的 secret `STAGING_SKILLMASTER_KEYS`（Principal displayName → `skm_…` 的 JSON 对象）与 variable `STAGING_SKILLMASTER_CONSOLE_URL`（不设置时用生产控制台）。它们会渲染进实例的 `instance.env`；实例首次启动时 portal 会跑 `install-profile`（继承该环境），把 key 注入 Host、把 console URL 写进面板副本。**模板 `dsh-home` 不要放 `.moss-prewarmed` 标记**，否则启动时会跳过 `install-profile`，`STAGING_SKILLMASTER_CONSOLE_URL` 会静默失效。

分支：

```bash
git branch staging main
git push origin staging

gh api -X PUT repos/grandtheory/moss/branches/staging/protection --input - <<'JSON'
{
  "required_status_checks": {"strict": true, "contexts": ["verify"]},
  "enforce_admins": true,
  "required_pull_request_reviews": {"required_approving_review_count": 1},
  "restrictions": null,
  "allow_force_pushes": false,
  "allow_deletions": false
}
JSON
```

## 构建与部署

```bash
# 合入 staging 后自动构建；产物绑定该 SHA
gh run list --workflow staging-build.yml --branch staging

# 部署 staging 顶端（默认实例名是 SHA 前 7 位）
# 默认部署到固定 preview 实例（域名与 OIDC 回调不随 SHA 变化）
gh workflow run staging-deploy.yml --ref staging -f action=deploy

# 需要并行预览时显式指定 slug
gh workflow run staging-deploy.yml --ref staging -f action=deploy -f instance=<slug>

# 回滚：指定一个已有 Build 的旧 SHA
gh workflow run staging-deploy.yml --ref staging -f action=deploy -f sha=<40hex>
# 负向测试：指定一个没有成功 Build 的 SHA（应在 Require the Build 失败）

# 生命周期
gh workflow run staging-deploy.yml --ref staging -f action=list
gh workflow run staging-deploy.yml --ref staging -f action=destroy -f instance=<id>
gh workflow run staging-deploy.yml --ref staging -f action=cleanup -f cleanup_days=3
```

实例 URL：`https://moss-<id>.staging.skillmasterai.com`；只有 `STAGING_HTTPS_PORT` 不是 443 时才带 `:<port>`（例如 `:8443`）。每个实例有独立 tenant（默认 `t_staging_<id>`），会话与审计不会互相复用。

不传 `instance` 时固定用 `preview`，即 `https://moss-preview.staging.skillmasterai.com`。同一实例重部署会替换旧 generation，但域名、端口分配与 OIDC redirect 保持不变；Grand Theory 的 `moss-web` client 只需要登记 `https://moss-preview.staging.skillmasterai.com/login/oauth2/code/grandtheory` 一次。需要并存多个候选时再显式传不同的 `instance`。

## 更新主机脚本

主机上的 `/usr/local/sbin/moss-preview.sh` 与 `moss-host-check.sh` 由 `bootstrap.sh` 安装，**部署不会自动更新它们**。改了 `deploy/staging/preview.sh` 或 `host-check.sh` 后，要先合入 `staging`，在 **staging HEAD** 上重新跑 bootstrap，再 dispatch；否则主机仍执行旧脚本，checksum 会拒绝。deploy workflow 会做只读 SSH 比对这两个脚本与 dispatch ref 的 sha256，不一致时在执行目标脚本前失败；`list` / `destroy` / `cleanup` 也受同一校验门禁。

bootstrap 遇到 symlink 或非目录的实例条目会直接失败（不会跟着链接改所有权）；按报错路径人工确认后移除，再重跑。

bootstrap 会把 `/srv/moss/staging` 与 `instances` 设为 root:root 0755，并把已有的实例目录本身改成 root（不递归，`dsh-home`/`storage`/`work` 仍归 moss）。**升级后请逐一重部署或销毁旧实例**：旧 generation 的 `MOSS_PORTAL_HOST_CWD` 是实例目录本身，新布局把它改成 root 0755 后旧进程不再能写该目录。

## 排障

- `sudo /usr/local/sbin/moss-host-check.sh`：缺什么按名字报；
- `systemctl list-units 'moss-preview-*'`、`journalctl -u moss-preview-<id>-<gen>`：实例进程；
- `sudo nginx -t`：include 语法；
- `/srv/moss/staging/instances/<id>/`：`app-<gen>.jar`、`web-<gen>/web/src/`、`dsh-home/`、`storage/`、`work/`、`web-src.tar.gz`、`port`、`sha`、`created-at`、`url`；
- 部署失败会保留旧代实例继续服务；日志里不打印 env 或密钥。

## 安全边界

- 实例的 Spring 服务用 `SERVER_ADDRESS=127.0.0.1` 只监听回环，对外只经 nginx；`X-Robots-Tag: noindex`。
- 实例目录与 `/srv/moss/staging/instances` 由 root 所有（0755）；只有 `dsh-home/`、`storage/`、`work/`、`web-<gen>/web/` 与 jar 归 `moss`。这样 moss 进程不能把目录或元数据换成 symlink，避免 root 的 `install`/`cp`/`chown` 跟随到 `/etc`。
- env 文件 root 0600，服务以 `moss` 用户运行，`MemoryMax=1200M`，默认最多 4 个实例（`MOSS_PREVIEW_MAX`）。
- 共用 `moss_staging` 库：部署串行，避免并发迁移；每个实例用独立 tenant；不要把生产库地址填进 `STAGING_*`。
- M1 同 UID：`MOSS_PORTAL_FILE_ISOLATION=off` 是预发的显式选择，不能当隔离验收。
