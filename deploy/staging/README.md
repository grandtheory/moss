# Staging 预发运行手册

预发主机上有两类部署：

- **隔离 Preview 实例**（Portal）：不是稳定单实例。决策见 [ADR 0010](../../docs/decisions/0010-staging-is-an-isolated-preview-instance.md)，契约见 [v11 技术设计](../../docs/versions/v11-staging-pipeline/technical-design.md)。
- **共享预发服务**（v44 Project Agent + Agent Network）：固定端口/配置的常驻服务，不随 preview 起停，见下文「共享预发服务」。

## 一次性主机准备（所有者）

主机：SkillMaster staging ECS `106.15.158.236`（内网 `172.16.1.223`），与 SkillMaster 共用。**不要动**它的 `/opt/skillmaster`、`/etc/skillmaster`、`/srv/skillmaster`。

1. 安装运行时：Java 25、Node 24（含 `npx`）、`dsh`（按 DSH 文档安装，确保 `dsh` 在 `/usr/local/bin` 等系统 PATH 下）、nginx、`curl`、`rsync`（≥ 3.1，上传用 `--chown`）、`flock`、`ss`（iproute2）、`runuser`、`tar`。
2. 证书：为 `*.staging.skillmasterai.com` 用 DNS-01 签发，放到 `/etc/moss/tls/fullchain.pem` 与 `/etc/moss/tls/privkey.pem`（`chmod 700 /etc/moss/tls`）。
3. 运行布局脚本（脚本在仓库里没有可执行位时用 `bash`）：

   ```bash
   sudo bash deploy/staging/bootstrap.sh
   ```

   bootstrap 还会按 `deploy/skmr.env` 安装钉住的 SkillMaster CLI 到 `/usr/local/bin/skmr`（root 属主、0755），并安装 `/usr/local/sbin/skmr` wrapper（从 `DSH_SKILLMASTER_HOME` 读取 Principal key）；每次 deploy 会用发布产物刷新并校验 SHA-256。Host 侧强制 `SKILLMASTER_AUTO_UPDATE=0`，升级只改 `deploy/skmr.env` 并重跑 bootstrap/部署。bootstrap 同时安装共享服务脚本、systemd unit 与 `/etc/nginx/conf.d/moss-services` include（不启动服务、不渲染密钥）。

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

   共享 Project Agent 使用 SDK/stdio profile（默认 `moss-poc`，`dsh-base + dsh-sdk-app`）。在模板上再安装一次（脚本以 moss 用户调用 `dsh plugin ... install` 安装依赖）：

   ```bash
   sudo bash deploy/staging/install-project-agent-profile.sh moss-poc 0.2.3-alpha.2
   ```

   模板里应同时有 `profiles/moss-web/node_modules` 与 `profiles/moss-poc/node_modules`；`host-check.sh` 会按 `MOSS_DSH_PROFILE` 与 `MOSS_PROJECT_AGENT_DSH_PROFILE`（默认 `moss-poc`）各检查一次。若改 `STAGING_PROJECT_AGENT_DSH_PROFILE`，用同名 profile 重跑该脚本。

5. 检查主机：

   ```bash
   sudo bash deploy/staging/host-check.sh
   ```

6. 数据库：在 Moss RDS（PG17）建 `moss_staging` 库与角色，白名单加 `172.16.1.223/32`；角色权限与生产同形（迁移角色 + 应用角色）。`STAGING_DB_URL` 必须是 JDBC URL，例如 `jdbc:postgresql://<host>:5432/moss_staging`，不能用 `postgresql://` 形式；Moss RDS 当前未启用 SSL，不要在 URL 中强行增加 `sslmode=require`。
   共享 Agent Network 另建独立库（例如 `moss_staging_agent_network`）与独立角色，白名单同上；角色需要有在目标库创建/迁移 `agent_network` schema 的权限（或由部署方先建 schema 并授权）。可用下面形态初始化（密码只从私有配置取）：

   ```sql
   CREATE ROLE moss_network_staging LOGIN PASSWORD '<private-password>';
   CREATE DATABASE moss_staging_agent_network OWNER moss_network_staging;
   \c moss_staging_agent_network
   CREATE SCHEMA IF NOT EXISTS agent_network AUTHORIZATION moss_network_staging;
   ```

   共享 Project Agent 默认复用 `STAGING_DB_*`（独立 tenant `t_staging_project_agent`），也可通过 `STAGING_PROJECT_AGENT_DB_*` 指定独立库。

## GitHub 配置

Environment `staging` 的变量/密钥见技术设计 §3.3。用 `gh variable set` / `gh secret set` 填入，**不要把值写进仓库或命令历史**。建议同时设置 `STAGING_KNOWN_HOSTS`（主机公钥），缺省时 SSH 使用 `accept-new`。

TWA（v23）另需可选的 `STAGING_ANDROID_PACKAGE_NAME`、`STAGING_ANDROID_SHA256_FINGERPRINTS`；配置后 `/.well-known/assetlinks.json` 才返回 200。TWA 的 host 不能带端口，只能用于 443 的实例；`:8443` 回退只适合浏览器/curl 验证。

v40 起部署渲染要求同时提供 `STAGING_MODEL_API_KEY`（Xiaomi MiMo，渲染为 `XIAOMI_API_KEY`）与 `STAGING_DEEPSEEK_API_KEY`（DeepSeek，渲染为 `DEEPSEEK_API_KEY`）；`STAGING_PROVIDER`/`STAGING_MODEL` 可选，留空默认 `moss`/`auto`（推荐显式设置或留空；设 `deepseek` 时 model 可留空推导 `deepseek-flash`）；`MOSS_API_KEY_ENV` 不再写死，由 portal 按 provider 推导。默认 `moss/auto` 在非高峰使用 DeepSeek。

v44 共享预发服务另需以下变量/密钥（都填在 `staging` environment；密钥不要写进仓库或命令历史）：

| 名称 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `STAGING_AGENT_NETWORK_DB_URL` | variable | 是 | Agent Network 独立库 JDBC URL（如 `jdbc:postgresql://<host>:5432/moss_staging_agent_network`；与 `STAGING_DB_URL` 同风格，不要加 RDS 不支持的 `sslmode=require`） |
| `STAGING_AGENT_NETWORK_DB_USER` | variable | 是 | Agent Network 运行角色 |
| `STAGING_AGENT_NETWORK_DB_PASSWORD` | secret | 是 | Agent Network 角色密码 |
| `STAGING_AGENT_NETWORK_ADMIN_TOKEN` | secret | 是 | 管理面 `X-Admin-Token`；用来注册实例、签发/轮换凭据、查拓扑/审计 |
| `STAGING_AGENT_NETWORK_CALLER_TOKENS` | secret | 是 | JSON 对象 `{"<opaque-token>":"<sourceRef>"}`；token 限 `[A-Za-z0-9_-]{8,256}`，sourceRef 限 `[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}`；至少一项 |
| `STAGING_PROJECT_AGENT_TOKEN` | secret | 是（Project Agent） | 管理面为实例签发的凭据；首次需先只部署 Agent Network、注册实例并签发后再设置 |
| `STAGING_PROJECT_AGENT_ID` | variable | 否 | 实例 `agentId`，默认 `agent-project-staging`；须与注册记录一致 |
| `STAGING_PROJECT_AGENT_TENANT_ID` | variable | 否 | Project Agent 内核 tenant，默认 `t_staging_project_agent` |
| `STAGING_PROJECT_AGENT_ACCOUNT` | variable | 否 | 实例 Principal `externalId`，默认 `staging-project-agent` |
| `STAGING_PROJECT_AGENT_ALLOWED_SOURCE_REFS` | variable | 否 | 逗号分隔的精确 sourceRef 或 `*`；留空时取 `STAGING_AGENT_NETWORK_CALLER_TOKENS` 的全部 sourceRef |
| `STAGING_PROJECT_AGENT_DESCRIPTION` | variable | 否 | L0 描述；默认「Moss 预发项目 Agent：项目、会话与待办。」 |
| `STAGING_PROJECT_AGENT_INSTRUCTIONS` | variable | 否 | L1 说明；默认一句话身份说明；需单行 |
| `STAGING_PROJECT_AGENT_DSH_PROFILE` | variable | 否 | Project Agent 使用的 DSH profile，默认 `moss-poc` |
| `STAGING_PROJECT_AGENT_DSH_VERSION` | variable | 否 | DSH 版本，默认 `0.2.3-alpha.2`；须与模板里该 profile 的依赖版本一致 |
| `STAGING_PROJECT_AGENT_PROVIDER` | variable | 否 | provider，默认 `deepseek` |
| `STAGING_PROJECT_AGENT_MODEL` | variable | 否 | model，默认 `deepseek-flash` |
| `STAGING_PROJECT_AGENT_DB_URL` / `STAGING_PROJECT_AGENT_DB_USER` / secret `STAGING_PROJECT_AGENT_DB_PASSWORD` | variable/secret | 否 | 不设则全部回退到 `STAGING_DB_URL` / `STAGING_DB_USER` / `STAGING_DB_PASSWORD` |
| `STAGING_LOCAL_AGENT_ENABLED` | variable | 否 | v47 本地 Agent 只读集成开关，默认关闭；渲染进 `instance.env` 的 `MOSS_PORTAL_LOCAL_AGENT_ENABLED` |
| `STAGING_LATTICE_HTTP_URL` / `STAGING_LATTICE_GATEWAY_URL` | variable | 否 | v47 Lattice 控制面 HTTP/WS 地址；仅从私有配置填，占位 `https://<lattice-host>` / `wss://<lattice-host>/ws/agent-gateway`，不写进仓库 |
| `STAGING_LATTICE_CALLER_TOKEN` / `STAGING_LATTICE_ADMIN_TOKEN` | secret | 否 | v47 Portal 调 Lattice 的 caller token 与管理面 Token；仅放 `staging` Environment secret/主机 `instance.env`；启用时缺任一即 fail-closed 禁用 |

共享服务沿用 `STAGING_BASE_DOMAIN`、`STAGING_HTTPS_PORT`（默认 443）、`STAGING_TLS_CERT` / `STAGING_TLS_KEY`，以及 `STAGING_MODEL_API_KEY`、`STAGING_DEEPSEEK_API_KEY`。共享服务不依赖 preview 的 OIDC、`STAGING_ALLOWED_SUB` 或 `STAGING_DSH_PROFILE`。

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

## 共享预发服务（v44 Project Agent + Agent Network）

共享服务固定布局，和 Preview 实例目录/端口/nginx include 完全分开：

- `Agent Network`：systemd unit `moss-staging-agent-network.service`，监听 `127.0.0.1:18600`，对外只经 nginx 暴露 `https://agent-network.<STAGING_BASE_DOMAIN>`（`/api/v1/**`、`/ws/agent-gateway`、`/actuator/health/**`）；目录 `/srv/moss/staging/services/agent-network`，env `/etc/moss/staging/services/agent-network.env`（root 0600）与 `agent-network.properties`（root:moss 0640，仅 moss 可读；目录 `/etc/moss/staging/services` 0710 root:moss）。
- `Project Agent`：unit `moss-staging-project-agent.service`，由 `/usr/local/sbin/moss-staging-project-agent-start` 启动 jar，健康端点 `127.0.0.1:18601/healthz`（不对外暴露），出站 WSS 连接 `wss://agent-network.<STAGING_BASE_DOMAIN>/ws/agent-gateway`；目录 `/srv/moss/staging/services/project-agent`（`storage/`、`dsh-home/` 归 moss），env `/etc/moss/staging/services/project-agent.env`（root 0600）。
- 两个服务在首次部署成功后 `systemctl enable`，主机重启后自动启动；部署脚本在重启前备份旧 jar/env/nginx include，新版本健康检查失败会恢复旧版本并重启。Agent Network 健康用 `/actuator/health/readiness`；Project Agent 健康要求 `status=UP` 且 `gatewayConnected=true`。

首次开通顺序（先起网络，再签发实例凭据，最后起 Project Agent）：

```bash
# 1) 主机准备（bootstrap、模板 moss-web + moss-poc profile、DB），设置 GitHub variables/secrets

# 2) 先只部署共享 Agent Network
gh workflow run staging-deploy.yml --ref staging -f action=deploy-services -f services=agent-network

# 3) 用管理面注册实例并签发凭据（先在本机安全环境把 ADMIN_TOKEN 设为 STAGING_AGENT_NETWORK_ADMIN_TOKEN）
curl -fsS -X POST "https://agent-network.staging.skillmasterai.com/api/v1/admin/instances" \
  -H "X-Admin-Token: $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d '{"agentId":"agent-project-staging","agentType":"moss.project-agent","displayName":"Moss Staging Project Agent","description":"Moss 预发项目 Agent：项目、会话与待办。","instructions":"你是 Moss 预发项目 Agent。使用提供的项目、会话与待办操作，清晰报告结果。","listed":true}'
curl -fsS -X POST "https://agent-network.staging.skillmasterai.com/api/v1/admin/instances/agent-project-staging/credentials" \
  -H "X-Admin-Token: $ADMIN_TOKEN" -H 'Content-Type: application/json' -d '{}'
# 把响应里的 token 存为 GitHub secret（交互输入，不回显、不写入命令历史）：
gh secret set STAGING_PROJECT_AGENT_TOKEN --env staging

# 4) 部署 Project Agent（或 all 一起刷新两个服务）
gh workflow run staging-deploy.yml --ref staging -f action=deploy-services -f services=all

# 5) 查看状态 / 走查
gh workflow run staging-deploy.yml --ref staging -f action=services-status -f services=all
curl -fsS "https://agent-network.staging.skillmasterai.com/api/v1/agents?agentType=moss.project-agent" \
  -H "Authorization: Bearer $CALLER_TOKEN"
ssh "$STAGING_DEPLOY_USER@$STAGING_DEPLOY_HOST" 'curl -fsS http://127.0.0.1:18601/healthz'
```

重部署/回滚共用 `action=deploy-services -f services=all`，可带 `-f sha=<40hex>`；Project Agent 实例 `agentId` 与 `STAGING_PROJECT_AGENT_TOKEN` 必须匹配 Agent Network 中的注册记录。Agent Network 的 caller token 映射在主机上是独立 properties 文件；更新 `STAGING_AGENT_NETWORK_CALLER_TOKENS` 后重新 dispatch 即生效，并同步更新 Project Agent 的允许 sourceRef（不改 `STAGING_PROJECT_AGENT_ALLOWED_SOURCE_REFS` 时自动取映射里的全部 sourceRef）。

排障：`sudo /usr/local/sbin/moss-staging-services.sh status all`、`journalctl -u moss-staging-agent-network`、`journalctl -u moss-staging-project-agent`、`sudo nginx -t`。共享服务的环境文件/凭据只落在一个 root 属主的 `/etc/moss/staging/services/`（env 0600；调用方 token properties 0640 root:moss，moss 对目录只有 0710 遍历权限），deploy 日志不打印 env 或密钥。

## 更新主机脚本

主机上的 `/usr/local/sbin/moss-preview.sh`、`moss-host-check.sh`、`moss-staging-services.sh`、`moss-staging-project-agent-start` 与两个 shared service unit 由 `bootstrap.sh` 安装，**部署不会自动更新它们**。改了 `deploy/staging/preview.sh`、`host-check.sh`、`services.sh`、`project-agent-start.sh` 或 `deploy/staging/systemd/*.service` 后，要先合入 `staging`，在 **staging HEAD** 上重新跑 bootstrap，再 dispatch；否则主机仍执行旧脚本，checksum 会拒绝。deploy workflow 会做只读 SSH 比对以上脚本/unit 与 dispatch ref 的 sha256，不一致时在执行目标脚本前失败；`list` / `destroy` / `cleanup` 也受同一校验门禁。

升级到 v44 共享服务布局时，先在 staging HEAD 上重跑 bootstrap 并安装模板 `moss-poc` profile，再做任何 preview 或服务部署；新版 `host-check.sh` 会同时检查 `moss-web` 与 `moss-poc`。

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
- 共用 `moss_staging` 库：部署串行，避免并发迁移；每个实例用独立 tenant；不要把生产库地址填进 `STAGING_*`。共享 Agent Network 使用独立库/角色；共享 Project Agent 默认复用 `moss_staging`，但使用独立 tenant `t_staging_project_agent`。
- M1 同 UID：`MOSS_PORTAL_FILE_ISOLATION=off` 是预发的显式选择，不能当隔离验收；共享 Project Agent 以 moss 用户运行 DSH，同样显式传 `--file-isolation off`，不是生产隔离验收。共享 Project Agent 把模板 `dsh-home` 复制到服务私有目录，不写共享模板。
- 共享服务监听 127.0.0.1 固定端口（18600/18601），只有 Agent Network 经 nginx 暴露 TLS 公网入口并带 `X-Robots-Tag: noindex`；Project Agent 健康端点不对外暴露。共享服务单元 `NoNewPrivileges=true`，env 文件 root 0600；Agent Network caller-token properties 为 root:moss 0640（服务用户只读），admin/实例 token 只在 root 0600 env 文件；调用方 token / admin token / 实例 token 只在 GitHub environment 与主机 root 文件，不进仓库或日志。
