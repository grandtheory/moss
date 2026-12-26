# v12 生产流水线 · 测试方案

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 Online Build 产出与 main SHA 绑定 | T1 |
| A2 拒绝非 main / 无 Build（main 祖先、CI 绿为 defense-in-depth） | T2 |
| A3 生产门户可访问 | T3 |
| A4 两个账号真实登录到各自 DSH；首次登录建档、二次登录复用 | T4/T11 |
| A5 两 Principal UID 隔离、跨读被拒 | T5 |
| A6 坏配置回滚 | T6 |
| A7 日志无密钥、env 权限 | T7 |
| A8 0.23 不受影响 | T8 |
| A9 staging 不受影响 | T9 |

另设 T0（静态检查）、T10（bootstrap/host-check 幂等）、T11（多账号与容量），不单独对应验收，作为前置质量门与容量证据。

## 用例

### T0 · 静态检查（本地/CI）

- 前置：仓库根；JDK 25、Maven 3.9+、`bash`、`shellcheck`、`ruby`。
- 步骤：`bash -n` 新增脚本；`shellcheck`；两份 workflow YAML 解析；`python3 scripts/check_docs.py`；`mvn -B -f core/pom.xml verify`。
- 期望：全部退出 0；`git status` 无 `target/` 等生成物。

### T1 · Online Build

- 前置：`main` 上有一个合并；CI 可用。
- 步骤：push/合并到 `main`；观察 `Online Build`；`gh run download <id> -n moss-online-jar` 与 `-n moss-online-web`；核对 `head_sha` = main 顶端；`unzip -l` jar、`tar -tzf` web。
- 期望：两个 artifact 存在；jar 含 `BOOT-INF/classes/templates/portal/entry.html`；web 含 `src/install-profile.mjs`、`src/moss-runtime-plugin.mjs`、`src/moss-tool-guard.mjs`；SHA 一致。

### T2 · 部署前置拒绝

- 前置：T1 的 Build 存在；`main` 与一个未构建的 SHA。
- 步骤：
  1. 从非 `main` ref dispatch Online Deploy；
  2. 用 `main` 上无 Online Build 的 SHA dispatch。
- 期望：两次都在上传前失败，错误信息分别指出 ref、Build；主机 `incoming/` 与 release 目录无新增。
- 防御门（正常流程不可构造，靠评审/审计）：`online-build.yml` 的非 main guard 使分支 dispatch 直接失败、不产 artifact；Build 只在同 SHA 的 CI push 成功后产出。因此 “不在 main” 与 “CI 未绿” 无法在正常流程下演示；`online-deploy.yml` 仍保留 `compare/$SHA...main` 与 CI 两道门，防止旧 artifact/异常流程绕过。

### T3 · 生产部署与健康

- 前置：T1、T2；`production` Environment 与 `moss-prod` 就绪；`moss.grandtheory.cn` DNS/证书。
- 步骤：dispatch Online Deploy（main HEAD）并审批；记录 URL；`curl -fsS https://moss.grandtheory.cn/portal.css -o /dev/null -w '%{http_code}'`；`curl -I https://moss.grandtheory.cn/portal`；ssh 检查 `moss-portal.service` active、端口只绑 `127.0.0.1`、`/srv/moss/prod/current` 指向该 SHA。
- 期望：`portal.css` 200；`/portal` 302 到 `/oauth2/authorization/grandtheory`；unit active；端口仅回环；release 与 SHA 一致。

### T4 · 两个账号真实登录到 DSH

- 前置：T3；GT 生产 `moss-web` client；两个飞书账号都已获 GT 的 `moss` 角色授权；`MOSS_PORTAL_ALLOWED_SUB` 留空。
- 步骤：账号 A 打开 `https://moss.grandtheory.cn/portal` 登录，进入工作台并发一条消息；退出/换浏览器；账号 B 用同样步骤登录并进入工作台；各自再登录一次。
- 期望：两个账号都登录成功；首次登录各自建立不同的 Principal 与 UID；工作台各自加载、消息得到回复；第二次登录复用同一 Principal，不重复建档；`journalctl -u moss-portal` 有两个 principal 的 host ready/session 记录。
- `~` 用例：在工作台让 Moss 把一行文本写到 `~/tilde-check.txt`，并在 `bash` 里执行 `pwd`；期望文件出现在该 Principal 的 `workspace/tilde-check.txt`（不是 `home/tilde-check.txt`），`pwd` 输出为 `workspace`。

### T5 · 按 Principal UID 隔离

- 前置：T4；`p_owner` 与 `p_second` 都是通过 portal 真实登录建档的生产 Principal（os_uid 不同）；`setpriv` 可用。
- 步骤：
  1. **caps 阻断验证**：在 `moss-prod` 用 `systemd-run --uid=moss --gid=moss --property=AmbientCapabilities="CAP_SETUID CAP_SETGID CAP_CHOWN CAP_FOWNER CAP_DAC_OVERRIDE CAP_KILL" --property=CapabilityBoundingSet="CAP_SETUID CAP_SETGID CAP_CHOWN CAP_FOWNER CAP_DAC_OVERRIDE CAP_KILL" --wait --pipe` 启动一个 `setpriv --reuid=31001 --regid=31001 --clear-groups --inh-caps=-all --ambient-caps=-all -- sh -c 'grep CapEff /proc/self/status'`；确认 `CapEff=0`。若切 UID 失败，记录并切 root 回退，重跑本用例。
  2. 账号 A 进入工作台启动 `p_owner` 的 host；账号 B 进入工作台启动 `p_second` 的 host；
  3. `ps -o pid,user,args -C node` 或 `/proc/<pid>/status` 记录两个 dsh 进程的 UID，必须不同且 ≥ 30000；同时确认两个进程的 `CapEff=0`；
  4. `stat -c '%U %a' /srv/moss/prod/storage/tenants/<tenant>/principals/<principal>` 两目录 owner 不同（中间 `tenants/<tenant>` 归 `moss`）；
  5. 以 `p_second` 的 UID 尝试读 `p_owner` 的 `.dsh-home`/workspace（`sudo -u '#<uid>' cat ...`）；
  6. 检查 `.dsh-home/profiles/<profile>` 是真实目录：`cordis.yml`、`cordis.patch.yml` 与 `.moss-cordis-patch.base.yml` 是对应 Principal UID 的 0600 普通文件，`.plugin-manager` 是真实目录，`node_modules`/`plugins`/`package.json` 是指向共享 profile 的符号链接；共享目录 root 所有、group/other 不可写、other 可读可进入；旧布局的 `cordis.patch.yml` 符号链接应被迁移为普通副本；
  7. 负例：把 `setpriv` 从 PATH 移除（或改名临时目录）后触发 host 启动；
  8. 回归：在设置页保存一次（如切换默认模型），重启 portal 后重新登录并进入工作台；确认 `cordis.patch.yml` 仍是 0600 普通文件且登录不报 `profile overlay 条目异常`（见 [ADR 0012](../../decisions/0012-principal-profile-overlay-and-home.md)）。
- 期望：2/3/4 两个 UID 不同且 ≥ 30000；子进程 `CapEff=0`；5 返回 Permission denied；6 overlay 与权限符合；7 启动失败并报“无法建立文件隔离”，**不得**同 UID 启动；8 登录正常。

### T6 · 坏配置回滚

- 前置：T3 已有一个健康 release。
- 步骤：临时把生产 `MOSS_DB_URL` 改为不可达地址；dispatch Online Deploy（同 SHA 或新 SHA）；等待健康探测失败；恢复变量；再访问生产 URL；检查 `/srv/moss/prod/current`、unit、`/etc/moss/prod/portal.env`。
- 期望：部署失败；回滚到上一 release 并恢复服务；`current` 指回旧 release；旧 env 保留；新 release 的 unit 被停掉；无残留进程。

### T7 · 密钥与权限

- 前置：T3/T6。
- 步骤：`gh run view <online-deploy-run> --log` 检查 `OIDC_CLIENT_SECRET`、`DB_PASSWORD`、`MODEL_API_KEY`、launch token 是否出现；`ls -l /etc/moss/prod/portal.env`；grep portal 日志中的 token/cookie。
- 期望：日志中只有 `***` 或变量名；`portal.env` 为 `600 root`；launch token/Cookie 不出现在日志。

### T8 · 0.23 不受影响

- 前置：T3。
- 步骤：部署前后 `docker ps` 检查 `moss-023`、`moss-xiaohongshu-023`；访问 0.23 的健康入口（或 `docker inspect --format '{{.State.Health.Status}}'`）；检查 `/opt/moss` 下 0.23 的目录未被修改（`find /opt/moss -newer ... -not -path '/opt/moss/prod/*'`）。
- 期望：0.23 容器全程 healthy/running；`/opt/moss` 下 0.23 的目录与 8643 无改动；部署脚本只写 `/srv/moss/prod`、`/opt/moss/prod`、`/etc/moss`、`/etc/nginx/conf.d/moss-prod.conf`、`/etc/systemd/system/moss-portal.service`、`/usr/local/sbin/moss-online*.sh`、`/var/lib/moss/prod`、`/var/log/moss`、`/var/www/letsencrypt` 与运行时锁 `/run/lock/moss-online.lock`；bootstrap 另建 `moss` 用户与 unit enable 软链。

### T9 · staging 不受影响

- 前置：staging 有 t5 或可重新部署。
- 步骤：v12 合并后，staging 的 `verify` 仍绿；对 t5 做一次部署或健康检查；对比 `/portal.css` 200、`/portal` 302。
- 期望：staging 行为不变；新增的 portal/harness 改动没有改变 `file-isolation=off` 的路径。

### T10 · bootstrap / host-check 幂等

- 前置：T3。
- 步骤：在 `moss-prod` 连续跑两次 `deploy/online/bootstrap.sh` 与 `host-check.sh`；检查 `/srv/moss/prod`、`storage` 属主、`moss` 用户、nginx include、TLS、共享 profile 权限与 `.moss-deps`、`setpriv`（含清 caps 参数）、unit 的 ambient caps、nginx 与 `portal.env` 的端口/域名一致；再用 `deploy.sh` 的 `incoming/portal.env` 检查一次（部署会做）。
- 追加（依赖路径）：在测试 release 里改一个 profile 依赖，确认 deploy 以“profile dependency set changed”失败且旧门户不受影响；在主机重跑 bootstrap，确认以 `moss` 成功安装、`.moss-deps` 与 `package.json` 一致、host-check 通过。
- 期望：两次都退出 0；第二次不产生重复用户/目录/include；host-check 在缺 `setpriv`、依赖标记不匹配或共享 profile 不可读时失败；依赖变化时 deploy 拒绝、bootstrap 能恢复。

### T11 · 多账号建档与容量观测

- 前置：T4/T5；两个账号都已登录过。
- 步骤：
  1. `ls /srv/moss/prod/storage/tenants/<tenant>/principals/` 与 `stat -c '%U'`：两个 human Principal 目录，UID 不同且 ≥ 30000；
  2. 两个账号同时保持工作台打开，`ps -eo rss,user,args | grep '[d]sh '` 记录两个 Host 的 RSS 与 UID；
  3. `free -m` 记录剩余内存；对照 `MOSS_PORTAL_HOST_MAX_ACTIVE`；
  4. 关闭一个工作台，等待 `host.idle`（默认 30 分钟）后确认该 Host 被回收（或引用 `HostManagerTest.reapsAnIdleHost` 的单测证据，生产上只记录配置）。
- 期望：两个 Principal 各自建档；同时运行的 Host 数不超过配置上限；内存有明确余量，作为是否加机器/调 `max-active` 的依据；空闲回收后槽位释放。

## 环境与数据

- **生产机**：`moss-prod` `106.15.67.224` / `172.16.1.220`；2c4G；`skillmaster-ops` 已停，0.23 继续运行。
- **域名/证书**：`moss.grandtheory.cn` → `106.15.67.224`；Let's Encrypt 证书 `/etc/moss/tls/`。
- **数据库**：Moss RDS `pgm-uf69a3f22715q642` 上的 `moss_prod` 库，角色 `moss_prod`；白名单 `172.16.1.220/32`。不复用旧的 `moss` 库（0.23 的 `moss`/`ledger`/`channel` schema 在里面）。
- **Grand Theory 生产**：`moss-web` client（redirect `https://moss.grandtheory.cn/login/oauth2/code/grandtheory`、`aud=moss`、角色 `moss`）；给两个测试账号授 `moss` 角色（`access_grant`）。准入开放时 `MOSS_PORTAL_ALLOWED_SUB` 留空；应急收窄时填一个 sub。
- **GitHub**：`production` Environment（host/user/key、DB、OIDC、模型密钥；`PROD_HOST_MAX_ACTIVE` 未设置时生产默认 10）；`main` 的 Online Build。
- **清理**：回滚/删除测试 release；撤销测试账号的 `moss` 授权；不触碰 0.23。

## 结果

（实现完成后填写：通过 / 失败 / 未执行，附证据。）

## 已知问题

（实现完成后填写。）
