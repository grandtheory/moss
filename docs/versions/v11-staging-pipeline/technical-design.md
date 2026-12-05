# v11 staging 流水线 · 技术设计

- 状态：v1.1（2026-12-05），第 3 关已过
- 需求：[prd.md](prd.md)
- 决策：[ADR 0010](../../decisions/0010-staging-is-an-isolated-preview-instance.md)
- 参考：SkillMaster 仓的 `deploy/staging/preview.sh`、`bootstrap.sh` 与 staging workflow 形态

## 1. 架构

```text
push staging
   │
   ▼
Staging Build（GitHub runner）
   ├─ mvn -pl portal -am clean package
   ├─ 断言 core/portal/target/moss-portal-*.jar 存在
   ├─ 打包 web/src → web-src.tar.gz
   └─ 上传 artifact：moss-portal-jar、moss-web-src（绑定该 SHA）

手动 Staging Deploy（GitHub Environment: staging）
   ├─ 找到该 SHA 的 Staging Build，下载两个 artifact
   ├─ 渲染 instance.env（STAGING_* → MOSS_*，0600）
   ├─ rsync 到预发机实例目录
   └─ 调 /usr/local/sbin/moss-preview.sh deploy <id> <sha> <domain> <port> <cert> <key>
         ├─ 解压 web-<gen>/web/src、从模板复制 dsh-home（107 MB）
         ├─ systemd-run 拉起 moss jar（uid=moss，cgroup 限额，新一代 unit）
         ├─ 探测 /portal.css 200
         └─ 写 nginx include、reload、停旧代

浏览器 → nginx(<https-port>) → 127.0.0.1:<port> → portal → DSH Host(回环)
```

- **不做容器**。SkillMaster 的 preview 是“固定运行时镜像 + 挂载 jar”，因为它是单 jar 服务；Moss 的 portal 要拉起 Node 的 DSH 子进程，容器镜像必须同时带 Java 25、Node 与 dsh，而预发机拉不到 Docker Hub，一次性载入这样的镜像既大又难更新。这里沿用 preview 的生命周期形状（实例编号、目录、端口、nginx include、上限、清理），隔离改用 `systemd-run` 的 cgroup + 专用用户 + 每实例目录。
- **共享主机上的边界**：专用系统用户 `moss`；目录 `/srv/moss/staging/**`、`/etc/moss/**`、`/opt/moss/**`；nginx include 只写 `/etc/nginx/conf.d/moss-previews/`；端口只取 `18500–18599`。不写 SkillMaster 的 `/opt/skillmaster`、`/etc/skillmaster`、`/srv/skillmaster`。
- **symlink 边界**：`/srv/moss/staging/instances` 与每个 `<id>/` 由 root 所有（0755），只有 `dsh-home/`、`storage/`、`work/`、`web-<gen>/web/` 与 jar 归 `moss`。这样 moss 进程不能把实例目录或元数据文件换成 symlink，避免 root 的 `install`/`cp`/`chown`/重定向跟随到 `/etc` 等位置造成 moss→root 提权。
- **实例身份**：`<id>` 默认是候选 SHA 前 7 位，也允许手动输入合法 slug；同一 id 重部署=替换该实例（新一代 unit 先健康，再切 nginx，最后停旧代），不同 id 并存。域名 `moss-<id>.<STAGING_BASE_DOMAIN>`。
- **实例隔离**：每实例独立的 `MOSS_DSH_HOME`、`MOSS_PORTAL_STORAGE_ROOT` 与 `MOSS_TENANT_ID`（默认 `t_staging_<id>`）；共用 `moss_staging` 库，但 Principal/Workspace/Session/审计行按 tenant 分开，不会互相复用会话。
- **不碰业务代码**：只新增 workflow、`deploy/staging/**` 与文档；健康探测用现有 `GET /portal.css`（`PortalAssetsController`，permitAll）；回环绑定用 Spring 的 `SERVER_ADDRESS` 环境变量。

## 2. 数据模型

没有新的数据库表；实例状态分两处：主机上的实例元数据（目录、unit、env），以及共享 `moss_staging` 库中按 tenant 保留的 Principal/Workspace/Session/审计行：

| 路径 | 内容 | 权限 |
|---|---|---|
| `/srv/moss/staging/instances/<id>/` | 实例根目录；root 所有，moss 进程不能在此创建或替换条目 | `root:root` 0755 |
| `/srv/moss/staging/instances/<id>/app-<gen>.jar` | 每代候选 jar（只读运行）；旧代在停掉前保留自己的 jar | `moss:moss` 0600 |
| `/srv/moss/staging/instances/<id>/web-src.tar.gz` | 最近一次上传的 web 资产包（解压后保留，下次部署覆盖） | root 0644 |
| `/srv/moss/staging/instances/<id>/web-<gen>/web/src/` | 每代重新解压的 `web-src.tar.gz`，保持 `web/src` 布局（安装脚本 + 两个插件 + `cordis.patch.yml`） | `moss:moss` 0700 |
| `/srv/moss/staging/instances/<id>/dsh-home/` | 每实例 `MOSS_DSH_HOME`，首次从 `/opt/moss/staging/template/dsh-home` 复制（约 107 MB），重部署保留 | `moss:moss` 0700 |
| `/srv/moss/staging/instances/<id>/storage/` | `MOSS_PORTAL_STORAGE_ROOT`（workspace/会话状态），重部署保留 | `moss:moss` 0700 |
| `/srv/moss/staging/instances/<id>/work/` | `MOSS_PORTAL_HOST_CWD/ROOT` 与 systemd `WorkingDirectory`，DSH 进程可写的空工作目录 | `moss:moss` 0700 |
| `/srv/moss/staging/instances/<id>/port`、`created-at`、`sha`、`url` | 端口、创建时间、候选 SHA 与公开 URL | root 0600 |
| `/etc/moss/staging/previews/<id>-<gen>.env` | 每代渲染的环境文件；systemd 以 root 读取，`moss` 进程不直接读文件；旧代在停掉前保留自己的文件 | root 0600 |
| `/etc/nginx/conf.d/moss-previews/<id>.conf` | nginx include；nginx master 以 root 读取 | root 0600 |
| systemd 瞬态单元 `moss-preview-<id>-<gen>.service` | 进程与 cgroup；`gen` 是 UTC epoch 秒 | 由 root 创建 |

- staging 数据库 `moss_staging` 由所有实例共用；应用启动时 Flyway 迁移（`core/adapters/postgres/src/main/resources/db/migration/V1–V6`）。**同一时刻最多一个实例启动迁移**：deploy 脚本持有全局 `flock`，串行创建；并发 `systemd-run` 由锁包住。
- 实例间不共享 `dsh-home` 与 `storage`；`MOSS_TENANT_ID` 每实例不同，因此 Principal/Workspace/Session 与 `portal_events` 等按 tenant 分开。共享的只有数据库实例本身；`destroy`/`cleanup` 只清主机文件，不删该 tenant 的数据库行，同一个 id 重建会复用旧 tenant 的数据。
- 模板 `dsh-home` 由所有者按 runbook 预热一次（`node web/src/install-profile.mjs --home <template> --profile moss-web --source <模板 web/src>`，再跑一次 `dsh` 装依赖），模板约 107 MB；首次安装的下载/缓存可临时到约 1.4G。部署时 `cp -a` 到实例目录，portal 再执行一次幂等的 profile 安装。

## 3. 接口

### 3.1 Staging Build（`.github/workflows/staging-build.yml`）

- 触发：`push` 到 `staging`；`workflow_dispatch` 允许手动重跑同一 commit。
- 输入：无（commit 即输入）。
- 步骤与失败条件：
  1. `mvn -B -f core/pom.xml -pl portal -am clean package -DskipTests`；
  2. 断言 `core/portal/target/moss-portal-*.jar` 存在（用 `ls ... | head -1` 判空，避免通配多匹配），否则失败（“no portal jar at this commit”）；
  3. `tar -czf web-src.tar.gz -C web src`；
  4. 上传 artifact `moss-portal-jar`（`core/portal/target/moss-portal-*.jar`）与 `moss-web-src`（`web-src.tar.gz`），`if-no-files-found: error`、`overwrite: true`。
- 不声明 `environment`，不持任何 secret，不接触主机。

### 3.2 Staging Deploy（`.github/workflows/staging-deploy.yml`）

- 触发：`workflow_dispatch`，只允许 `ref=staging`；非 staging ref 显式失败，不静默跳过。
- 输入：
  - `action`：`deploy`（默认）| `destroy` | `list` | `cleanup`；未知值失败；
  - `instance`：slug，默认该 SHA 前 7 位；
  - `sha`：可选 40 位 commit；默认 `github.sha`。用于回滚或负向测试一个已有/没有 Build 的 SHA；
  - `cleanup_days`：仅 `cleanup`，默认 3；
  - `open_admission`：仅 `deploy`，默认 `false`。为 `true` 时不写 `MOSS_PORTAL_ALLOWED_SUB`，预览按 Grand Theory 的 `moss` 角色开放；仍需该角色的账号登录。
- `environment: staging`（审批 + `STAGING_*`）。
- `deploy` 步骤：
  1. 校验 ref、action、SHA、instance；解析 `STAGING_DEPLOY_HOST/USER/KEY`，缺值按名字失败，不连接主机；
  2. 在 `staging-build.yml` 的 runs 里找 `head_sha=<SHA>` 且 `Build` job `success` 的 run（查 job conclusion，不用滞后的 `status=success`；再核对 run 的 `head_sha`）；无 Build 时不连接主机；
  3. 下载 `moss-portal-jar`、`moss-web-src`；
  4. 渲染 `instance.env`（见 §3.3），校验业务 required 项，缺值按名字失败（仍未连接主机），`chmod 600`；
  5. 只读 SSH 比对主机 `/usr/local/sbin/moss-preview.sh`、`moss-host-check.sh` 与 dispatch ref 的 sha256；不一致失败并提示重跑 bootstrap，避免执行旧布局脚本；
  6. SSH 调主机上的 `moss-host-check.sh`（每次部署前；同时校验 `/srv/moss/staging` 与 `instances` 为 root:root 0755）；
  7. rsync jar、web-src、env 到实例目录（`--chown=root:root`，避免保留 runner uid）；
  8. `moss-preview.sh deploy <id> <sha> <domain> <https-port> <cert> <key>`：解压 `web-<gen>/web/src` → 复制模板 dsh-home → 选端口 → 启动前备份旧 include → `systemd-run` → 健康探测 → 写新 include → `nginx -t` / reload → 暂存并重命名元数据 → 停旧代；失败按 §3.4 回滚；
  9. 输出实例 URL（`https://moss-<id>.<base-domain>`；非 443 才带 `:<port>`）。
- sha256 基准是 dispatch ref（通常是 staging HEAD）的 `deploy/staging/*.sh`，与 `sha` 输入无关；回滚一个旧 SHA 不需要旧脚本。
- `destroy` / `list` / `cleanup` 只调脚本，不下载 artifact；它们同样先做上面的 sha256 校验；`destroy` 的 instance 同样先过正则校验。
- 主机脚本由 bootstrap 安装；workflow 不直接执行 checkout 里的脚本，实际执行的是主机安装副本。dispatch 只能从 `staging` 发起，所以脚本改动必须**先合入 staging，在 staging HEAD 上重跑 bootstrap，再 dispatch**；合入后到 dispatch 前这两个脚本不能再变。**改了 `preview.sh` 或 `host-check.sh` 要重跑 bootstrap**（runbook 已写）。

### 3.3 环境契约（GitHub Environment `staging`）

变量/密钥全部 `STAGING_` 前缀；required 项缺一在碰主机前失败，optional 有默认值。

| 名字 | 类型 | required | 渲染到 |
|---|---|---|---|
| `STAGING_DEPLOY_HOST` / `STAGING_DEPLOY_USER` | variable | 是 | SSH 目标 |
| `STAGING_DEPLOY_KEY` | secret | 是 | SSH 私钥 |
| `STAGING_KNOWN_HOSTS` | secret | 否 | 固定 host key；缺省 `accept-new` |
| `STAGING_BASE_DOMAIN` | variable | 是 | nginx `server_name` 与 URL |
| `STAGING_HTTPS_PORT` | variable | 否 | nginx `listen`，默认 `443`；被备案拦截时改 `8443` |
| `STAGING_TLS_CERT` / `STAGING_TLS_KEY` | variable | 否 | 证书路径，默认 `/etc/moss/tls/fullchain.pem` / `privkey.pem` |
| `STAGING_OIDC_ISSUER` / `STAGING_OIDC_CLIENT_ID` | variable | 是 | `MOSS_OIDC_ISSUER` / `MOSS_OIDC_CLIENT_ID` |
| `STAGING_OIDC_CLIENT_SECRET` | secret | 是 | `MOSS_OIDC_CLIENT_SECRET` |
| `STAGING_ALLOWED_SUB` | variable | 是 | `MOSS_PORTAL_ALLOWED_SUB`；dispatch 时 `open_admission=true` 可忽略它 |
| `STAGING_DB_URL` / `STAGING_DB_USER` | variable | 是 | `MOSS_DB_URL` / `MOSS_DB_USER` |
| `STAGING_DB_PASSWORD` | secret | 是 | `MOSS_DB_PASSWORD` |
| `STAGING_DSH_PROFILE` | variable | 是 | `MOSS_PORTAL_HOST_PROFILE` / `MOSS_DSH_PROFILE` |
| `STAGING_MODEL` / `STAGING_PROVIDER` | variable | 是 | `MOSS_MODEL` / `MOSS_PROVIDER` |
| `STAGING_MODEL_API_KEY` | secret | 是 | `XIAOMI_API_KEY`（`MOSS_API_KEY_ENV` 指向它） |
| `STAGING_TOOL_GUARD_ALLOW` | variable | 是 | `MOSS_PORTAL_TOOL_GUARD_ALLOW` |
| `STAGING_TENANT_ID` | variable | 否 | `MOSS_TENANT_ID`，默认 `t_staging_<id>` |
| `STAGING_AUDIENCE` / `STAGING_REQUIRED_ROLE` | variable | 否 | `MOSS_PORTAL_AUDIENCE` / `MOSS_PORTAL_REQUIRED_ROLE`（默认 `moss`） |
| `STAGING_SESSION_IDLE` / `STAGING_SESSION_ABSOLUTE` | variable | 否 | `MOSS_PORTAL_SESSION_IDLE` / `ABSOLUTE` |

`STAGING_DSH_PROFILE` 必须与主机模板 `profiles/<name>` 同名（默认 `moss-web`）；host-check 会检查该目录，名字不一致时实例启动找不到 profile。

固定渲染值：`SERVER_ADDRESS=127.0.0.1`、`MOSS_PORTAL_HOST_BIND=127.0.0.1`、`MOSS_PORTAL_HOST_PORT=0`、`MOSS_PORTAL_HOST_COMMAND=dsh`、`MOSS_PORTAL_FILE_ISOLATION=off`、`MOSS_PORTAL_COOKIE_SECURE=true`、`MOSS_PORTAL_WEB_ROOT=<实例目录>/web-<gen>`（`DshWebHost` 在其下找 `web/src/install-profile.mjs`）、`MOSS_PORTAL_HOST_CWD/ROOT=<实例目录>/work`、`MOSS_PORTAL_STORAGE_ROOT=<实例目录>/storage`、`MOSS_DSH_HOME=<实例目录>/dsh-home`、`MOSS_PORTAL_PORT=<分配端口>`、`MOSS_PORTAL_BASE_URL=https://moss-<id>.<domain>`（443 时无端口）、`MOSS_OIDC_REDIRECT_URI=<base-url>/login/oauth2/code/grandtheory`。

### 3.4 脚本契约（主机上的 `/usr/local/sbin/moss-preview.sh`）

| 命令 | 行为 | 失败 |
|---|---|---|
| `deploy <id> <sha> <domain> <https-port> <cert> <key>` | 校验参数与 symlink；把 `incoming-<sha>.jar` 落成 `app-<gen>.jar`、解压 `web-<gen>/web/`；复制 dsh-home；分配端口；启动前备份旧 include → `systemd-run --unit=moss-preview-<id>-<gen>` → `MOSS_PREVIEW_HEALTH_SECONDS`（默认 180 秒）内探测 `http://127.0.0.1:<port>/portal.css` 200 → 写新 include → `nginx -t` → reload → 暂存并重命名 `created-at`/`port`/`sha`/`url` → 停旧代并清旧代文件 | 非 0；停本次 unit、恢复旧 include、删除本代文件；首次创建才删目录，同名旧实例继续服务；元数据写完即视为提交，之后不再回滚 |
| `destroy <id>` | 停该 id 的所有 generation、删 include、reload、删目录与 env | 幂等，目标不存在也成功 |
| `list` | 输出 id、SHA、端口、运行状态、年龄、URL | — |
| `cleanup [days]` | 删除超过天数且**未运行**的实例；默认 3 天 | — |

- 端口分配：`flock /run/lock/moss-preview.lock` 内从 `18500` 起找 `ss -ltn` 未占用的端口；默认最多 4 个实例（`MOSS_PREVIEW_MAX` 调整）。
- 失败清理：本代 unit 停止；旧 include 从备份恢复；首次创建失败才删实例目录与 env；重部署失败保留旧目录、旧 env 与旧代 unit。`created-at` 在切流后、旧代清理前写入，workflow 的早失败清理据此保留已服务的目录。
- 所有写操作在 root 下 `umask 077`；env、include、元数据文件均为 0600；实例目录与父目录 root 0755，避免 moss 用 symlink 把 root 写操作引到别处。
- `destroy` 在仍有 unit 存活时拒绝删除文件并返回非 0；`cleanup` 跳过运行中的实例。

### 3.5 分支保护

- 从 `main` 创建 `staging`；保护规则：`enforce_admins=true`，禁止直接 push/force push/删除，必须经 PR，要求 `verify` 检查通过，至少 1 个审批。

## 4. 分期

| 期 | 交付 | 验收 |
|---|---|---|
| P1 | `staging` 分支 + 保护；Staging Build；bootstrap / host-check / preview `deploy` 单实例 | A1、A2、A4、A8、A10 |
| P2 | 多实例（默认上限 4）、`destroy` / `list` / `cleanup`、失败清理 | A3、A5、A6、A7 |
| P3 | runbook、ADR、`release.md` 指针（所有者改）；域名/证书接入后跑一次真实登录入口 | A9，以及 PRD 依赖项就绪后的端到端 |

## 5. 开放问题

1. **Q1 域名与证书**：已选定 `grandtheory.cn`，待下单与备案；预发用其子域，实例主机名 `moss-<id>.staging.grandtheory.cn`，证书用 DNS-01 通配 `*.staging.grandtheory.cn`。默认 `STAGING_HTTPS_PORT=443`（URL 不带端口）；若 443 被备案拦截，只改该变量为 `8443`。（当前倾向：443 优先、8443 回退）
2. **Q2 staging 数据库**：已定为 Moss RDS（PG17）的 `moss_staging`；白名单加 `172.16.1.223/32`，由所有者执行。不再考虑 SkillMaster RDS。
3. **Q3 主机运行时**：预发机是否已有 Node 24 与 `dsh`？bootstrap 不安装，只由 host-check 用 `moss` 用户的 PATH 检查并报错；安装由所有者一次性完成，runbook 记录命令。
4. **Q4 实例子域**：`moss-<id>.<domain>` 需要通配 DNS 与通配证书；若域名/证书只覆盖单主机名，则 T5/T6 标记 blocked，退化为单实例固定主机名。
5. **Q5 迁移并发**：多实例共用 `moss_staging`，deploy 用全局锁串行启动；若未来需要并发创建，改为“先迁移一次，再起实例”。（当前：M1 串行）
6. **Q6 内存预算**：共享 8 GB 主机上，SkillMaster stable 已占最多 2 GB；Moss 单实例 `MemoryMax=1200M`、默认上限 4。4 × 1200M + 2G 余量很薄，P1/P2 实测后调整；`MOSS_PREVIEW_MEMORY` / `MOSS_PREVIEW_MAX` 可覆盖。
7. **Q7 OIDC redirect URI**：每个实例是 `https://moss-<id>.staging.grandtheory.cn/login/oauth2/code/grandtheory`，Grand Theory 的 `moss-web` client 必须支持通配 redirect（如 `https://moss-*.staging.grandtheory.cn/...`）或按实例逐个登记。Q7 不满足时 T5 只用本地 fake OIDC 验证 host 链路（部分执行），真实 Grand Theory 登录标记未执行；T6 的多实例部分不受影响。Q4（通配 DNS/证书）不满足才把 T5/T6 标记 blocked。
