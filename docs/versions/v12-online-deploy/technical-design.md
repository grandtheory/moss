# v12 生产流水线 · 技术设计

## 1. 目标与约束

- 在 `main` 上产出 Online Build，人工审批后部署到 `moss-prod`（`106.15.67.224` / `172.16.1.220`）。
- 生产按 Principal UID 隔离：每个 Principal 的 DSH host 以数字 UID 运行，文件边界由 UID + POSIX 决定（[ADR 0001](../../decisions/0001-security-boundary.md)）。
- 生产门户只对 `moss.grandtheory.cn` 提供服务；Grand Theory 生产增加 `moss-web` client。
- 与 Hermes 0.23 共存：80/443 归新门户，8643 归 0.23；本单元不动 0.23。
- 单机、无 HA；容量按 2c4G 上线，0.23 继续占用约 1.4G。

## 2. 现状与缺口

| 能力 | 现状 | 缺口 |
|---|---|---|
| 每 Principal UID | `SetprivLauncher`（`setpriv --reuid/--regid`）、`PosixWorkspaceFiles`（0700 目录、profile overlay、`chown -R`）、`DshRuntime` 已按 UID 启动 headless runtime | **portal 的 `DshHostLauncher`/`DshWebHost` 仍用同 UID 的 `ProcessBuilder`**，`MossRuntimeConfig` 在 `file-isolation=required` 时直接抛异常（“生产隔离由部署单元补齐”） |
| 每 Principal DSH_HOME | `PosixWorkspaceFiles` 建 `.dsh-home`，并按 Principal 建 profile overlay（可写 `cordis.yml`/`cordis.patch.yml` 与基线、`.plugin-manager/` + 其余共享条目符号链接） | `DshWebHost.startProcess` 仍把 `DSH_HOME` 设为 portal 的共享 home，没有用 Principal 的 `.dsh-home` |
| 生产发布 | v11 只有 staging build/deploy | 没有 Online Build/Online Deploy、没有 `production` Environment、主机无 nginx/TLS |
| 生产配置 | staging 有 `moss-web` client、`moss_staging` 库 | GT 生产无 `moss-web` client；无生产库/白名单/域名/证书 |
| 登录准入 | 单个 `allowed-sub` 相等判断，未配置就拒绝启动 | 生产要开放给 GT 授权的多 Principal；首次登录要自动建档 |

## 3. 决策

### D1 · Portal 以 `moss` + AmbientCapabilities 运行

portal systemd unit：

```
User=moss
Group=moss
AmbientCapabilities=CAP_SETUID CAP_SETGID CAP_CHOWN CAP_FOWNER CAP_DAC_OVERRIDE CAP_KILL
CapabilityBoundingSet=CAP_SETUID CAP_SETGID CAP_CHOWN CAP_FOWNER CAP_DAC_OVERRIDE CAP_KILL
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true
ReadWritePaths=/srv/moss/prod/storage /var/lib/moss/prod /var/log/moss
```

- `setpriv` 切 UID 需要 `CAP_SETUID`/`CAP_SETGID`；`chown -R` 需要 `CAP_CHOWN`；跨 UID 目录校验需要 `CAP_DAC_OVERRIDE`/`CAP_FOWNER`；停 host 进程需要 `CAP_KILL`。
- **非 0 → 非 0 的 UID 切换不会清 capabilities**，ambient caps 会被 `exec` 继承。`SetprivLauncher` 必须显式带 `--inh-caps=-all --ambient-caps=-all`；否则 Principal 的 DSH 子进程保留 `CAP_DAC_OVERRIDE/CHOWN/KILL`，文件隔离失效。预发实测：未清理时 `CapEff=0xeb`，清理后 `CapEff=0`。
- 在 `/srv/moss/prod` 下 `ReadWritePaths` 只给 `storage`，另加 `/var/lib/moss/prod`、`/var/log/moss`；releases、`current`、incoming 对 portal 只读，降低爆炸半径。
- 若验收发现 AmbientCapabilities 下 `setpriv` 不可用，**回退方案**是 `User=root` + 同样的文件系统硬化；由测试方案中的阻断项判定，不允许静默退回同 UID。

### D2 · Principal 目录布局

```
/srv/moss/prod/
  releases/<sha>/                  root:root 0755（jar + web-src 解包）
  current -> releases/<sha>        root:root
  incoming/<sha>/                  root:root 0700（上传暂存）
  storage/                         moss:moss 0755（storage.root；v12 原 0711，2026-12-13 改）
    tenants/<tenant>/              moss 所有（createDirectories 默认）
      principals/<principal>/      uid:uid 0700
        .dsh-home/                 uid:uid 0700；profiles/<name> 是每 Principal 的 overlay
        workspace/ sessions/ tmp/ home/ storages/
```

`storage.root` 用 `storage` 这个名字，实际布局由 `Workspace.relativePathFor` 展开为 `tenants/<tenant>/principals/<principal>`，避免与布局里的 `principals` 叠成两层。`PosixWorkspaceFiles.provision` 建立目录并把 **Principal 根子树** `chown -R <osUid>:<osUid>`；中间的 `tenants/`、`<tenant>/` 属主仍是 `moss`。代码校验容忍 `storage.root` 属于 `moss` 或 root；生产布局（bootstrap/host-check）要求 `moss:moss 0755`，祖先不可被 group/other 写（已有校验保留）。

> 2026-12-13 hotfix：`storage/` 与 `principals/` 从 0711 改为 0755。DSH 附件库持久化时会对 Principal home 的每一级祖先做 `open(O_RDONLY)` + fsync；0711 让 Principal UID 在 `open(principals)` 处 EACCES，图片/文件上传全部失败。0755 只暴露 tenant/principal 目录名，Principal 根仍是 0700。

### D3 · 共享 profile 与每 Principal overlay

- `/opt/moss/prod/dsh-home/profiles/moss-web` 预热一次（node_modules，约 111M）。`profiles` 顶层 0755；profile 子树 0555/0444（owner 也无写位，部署以 root 刷新），other 可读可进入。
- **DSH 0.2.3 每次启动都重写 profile 的 `cordis.yml`**，整目录只读符号链接会让 Host 以 `EROFS` 启动失败（生产首启实测）；DSH 设置页保存还会把 `cordis.patch.yml` 整体重写并原子替换为新文件。因此每个 Principal 的 `.dsh-home/profiles/<name>` 是真实目录（overlay，0700，Principal UID 所有）：`cordis.yml`、`cordis.patch.yml` 与基线 `.moss-cordis-patch.base.yml` 是 0600 普通文件，`.plugin-manager/` 是真实目录，其余条目符号链接到共享 profile（`node_modules`、`plugins`、`package.json`、`pnpm-lock.yaml`、`pnpm-workspace.yaml`、`.moss-deps`、`.moss-prewarmed`）。
- `PosixWorkspaceFiles.linkSharedProfiles` 建 overlay 并幂等校验：旧版本留下的整目录符号链接会被替换，旧布局的 `cordis.patch.yml` 符号链接会迁移为可写副本；与共享 profile 同名的 overlay 条目必须是预期的符号链接、普通 `cordis.yml`、普通 `cordis.patch.yml` 或真实 `.plugin-manager/` 目录，否则 fail-closed 并提示删除该 overlay 重建。`cordis.patch.yml` 按条目三方合并（基线 `.moss-cordis-patch.base.yml`），详见 [ADR 0012](../../decisions/0012-principal-profile-overlay-and-home.md)。共享 profile 仍是只读，Principal 之间不共享任何可写状态。
- 见 [ADR 0012](../../decisions/0012-principal-profile-overlay-and-home.md)。

### D4 · Host 启动 seam

1. `MossAssembly.provisionWorkspace` 改为返回 `RuntimeLocation`（含 osUid、dshHome、workspaceRoot），portal 的 `DshHostLauncher` 接收它。
2. `DshWebHost.start` 增加 `DshProcessLauncher` 与 `RuntimeLocation`（携带 osUid/dshHome/workspaceRoot）：
   - `installProfile` 仍安装到**共享** baseHome；存在 `.moss-prewarmed` 标记时跳过（部署负责预热/刷新），否则按首次安装处理；
   - `startProcess` 在隔离模式设 `DSH_HOME=<principal>/.dsh-home`、`HOME=<principal>/workspace`、`TMPDIR=<principal>/tmp`、`MOSS_WORKSPACE_PATH=<principal>/workspace`，XDG 配置/缓存/数据/状态与 `DSH_AGENTS_HOME` 留在 Principal 的 `home/`，cwd 用 workspace，用 `SetprivLauncher` 启动 `dsh web`；`file-isolation=off` 时用 `SameUserLauncher`，`DSH_HOME` 回到共享 baseHome、继承 `HOME/TMPDIR`、cwd 用 `settings.cwd`（保持 staging 行为）。
   - `HOME` 指向 workspace 让 DSH 文件工具展开的 `~/x` 与 shell cwd 下的 `x` 是同一路径（[ADR 0012](../../decisions/0012-principal-profile-overlay-and-home.md)）。`moss-tool-guard.mjs` 只在 `HOME == MOSS_WORKSPACE_PATH` 时把 `~/` 归一化为 workspace 相对路径（裸 `~` 按无路径上报），再交给 Java 的 `WorkspacePathPolicy.resolveWithin`；off 模式继承 `HOME`，`~` 按无路径上报（需要路径的工具 fail-closed）。headless `DshRuntime` 设置同一组变量。
3. `MossRuntimeConfig` 删除 `enforceIsolation` 的抛异常分支，委托 `MossIsolation.requireReady`：`required` 时校验 `setpriv`/`chown` 可用、当前 UID < 30000、共享 profile 与预热标记存在且 other 可遍历、`package.json` 与 `.moss-deps` 的 sha256 一致，否则 fail-closed。
4. `DshHostLauncher` 传入 `guardEnabled` 与 Principal 身份不变；`DshCookieJar`/WebSocket 代理路径不变。

### D5 · 生产发布模型

- **Online Build**（`online-build.yml`）：`push main` 触发（手动 dispatch 也只允许 main）；先等同 SHA 的 `CI` 成功，再 `mvn -B -ntp -f core/pom.xml -pl portal -am clean package -DskipTests`，打包 `web/src` 为 `web-src.tar.gz`，上传 `moss-online-jar`、`moss-online-web`。
- **Online Deploy**（`online-deploy.yml`）：`workflow_dispatch`，只接受 `refs/heads/main`；输入 `sha`（默认 main HEAD）与 `notes`；`environment: production`；只部署**已有 Online Build、CI 绿且是 main 祖先**的 SHA。
- 部署步骤：校验 ref/SHA/门禁 → 下载 artifact → 渲染 `portal.env` → 主机脚本 sha256 比对 → `moss-online-host-check.sh` → 上传到 `/srv/moss/prod/incoming/<sha>` → `moss-online.sh deploy <sha>`；`deploy/online/bootstrap.sh` 只在首次准备或布局/依赖变更后由人工重跑，不在每次部署里。
  1. 解包 `web-src` 到 `releases/<sha>/web`；
  2. 刷新共享 profile 插件文件（依赖集变化则拒绝，要求先跑 bootstrap）；
  3. 写 `/etc/moss/prod/portal.env`（0600 root）；
  4. 切换 `current`，重启 `moss-portal.service`；
  5. 健康探测 `http://127.0.0.1:<port>/portal.css` 与 `/portal` 302；
  6. 失败：切回上一 release 并重启；首次部署失败则停止 unit 并移除 `current`。
  7. 保留 `current` + 最近 5 个非 current release。
- **回滚**：再次 dispatch 旧 SHA（必须仍有 Online Build 且在 main 上）；不做“无构建的本地回滚”。若旧 SHA 的依赖集不同，先用 **main 的 checkout** 与**该 SHA 的 `web/src`** 在主机上重跑 bootstrap（主机脚本保持与 dispatch ref 一致），再 dispatch。
- **生产主机**：`deploy/online/bootstrap.sh` 建 `moss` 用户、目录、unit、nginx site 和共享 profile（不装系统包、不渲染密钥）。共享 profile 的依赖用 `dsh plugin --profile <name> install`（pnpm，stdin 关闭）显式安装；仅启动 dsh 不会装 `node_modules`。`pnpm-workspace.yaml` 需要 `strictDepBuilds: false`（pnpm 11+ 默认把未批准的构建脚本当失败），否则 protobufjs 的 postinstall 会让非交互安装失败。bootstrap 在 `install-profile.mjs` 之后补这个键，因此回滚到旧 SHA 时也不依赖该 SHA 的脚本；安装期间临时改为 `moss` 可写的共享 profile 由 trap 在任何退出路径恢复 root 属主与只读位。`host-check.sh` 与 v11 同构，增加 `setpriv`（含清 caps 参数）可切 UID、共享 profile 权限与依赖标记、unit ambient caps、nginx 与当前 `portal.env` 的端口/域名一致性检查、`openssl` 证书域名检查（缺 `-checkhost` 时跳过）；`deploy.sh` 在切换前再用 `incoming/portal.env` 对 nginx 做一次一致性检查。
- **TLS**：`moss.grandtheory.cn` 用 acme.sh 的阿里云 DNS-01（`dns_ali`）签发，证书装到 `/etc/moss/tls/{fullchain.pem,privkey.pem}`；nginx 保留 `/.well-known/acme-challenge/`，作为 HTTP-01 的回退。
- **nginx**：新增 `/etc/nginx/conf.d/moss-prod.conf`，`server_name moss.grandtheory.cn`，反代 `127.0.0.1:<port>`，保留 WebSocket/SSE 配置；不触碰 0.23 的 8643。

### D6 · 生产配置

- **Grand Theory 生产**：`PLATFORM_OIDC_MOSS_CLIENT_ID=moss-web`、secret、`MOSS_REDIRECT_URIS=https://moss.grandtheory.cn/login/oauth2/code/grandtheory`、`MOSS_SYSTEM_KEY=moss`；GT 生产库补 `platform_system('moss')`、`platform_role('moss')`，并给需要使用 Moss 的成员授 `moss` 角色（`access_grant`）。GT 仓生产 workflow 增加 `GT_MOSS_*` 映射（与 staging 的 `STAGING_GT_MOSS_*` 同构）。
- **Moss**：`MOSS_OIDC_ISSUER=https://id.admin.skillmasterai.com`、`MOSS_OIDC_CLIENT_ID=moss-web`、`MOSS_PORTAL_AUDIENCE=moss`、`MOSS_PORTAL_REQUIRED_ROLE=moss`；`MOSS_PORTAL_ALLOWED_SUB` **留空**（按 GT 授权开放），仅应急收窄时填一个 sub；`MOSS_DB_URL` 指向 RDS 上的 `moss_prod` 库；`MOSS_PORTAL_FILE_ISOLATION=required`。
- **库**：Moss RDS 新建 `moss_prod` 库，角色 `moss_prod`（DDL + DML，供 Flyway 与运行共用），白名单 `172.16.1.220/32`；不复用 `moss_staging`，也不复用旧的 `moss` 库（线上 0.23 的 `moss`/`ledger`/`channel` schema 在里面）。
- **密钥**：GitHub `production` Environment secrets；仓库内只有变量名与示例，不含值。

### D7 · 与 0.23 共存

- 0.23 容器、compose、`.env.023`、8643 与数据不动。
- 新门户只用 80/443 与回环端口；部署脚本只写 `/srv/moss/prod`、`/opt/moss/prod`、`/etc/moss`、`/etc/nginx/conf.d/moss-prod.conf`、`/etc/systemd/system/moss-portal.service`、`/usr/local/sbin/moss-online*.sh`、`/var/lib/moss/prod`、`/var/log/moss`、`/var/www/letsencrypt` 与运行时锁 `/run/lock/moss-online.lock`；bootstrap 另外创建 `moss` 系统用户（`/etc/passwd`、`/etc/group`、`/etc/shadow`、`/home/moss`）并 enable unit。不写 `/opt/moss` 下 0.23 的目录。
- 生产验收 A8 要求 0.23 全程 healthy。

### D8 · 多 Principal 准入与容量

- **准入判定**：`MossAccessTokenValidator` 已校验 `iss`、`aud=moss`、`exp`、`principal_type=human`、`roles` 含 `moss`；在这之上，`MossOidcUserService` 不再做单 sub 相等判断。`allowed-sub` 为空即“按 GT 授权开放”，任一满足上述条件的账号都可登录；填一个 sub 时只放行该账号，作为应急收窄。GT 的 `access_grant` 是唯一授权来源，Moss 不维护账号名单。
- **首次登录建档**：`TenancyService.resolve` → `PrincipalService.resolveHuman` 按 `(tenant, "grandtheory", sub)` 查找，不存在则创建 HUMAN Principal 并分配 `osUid`；同一套装配建立 Workspace 与 MAIN Agent。第二次登录复用同一 Principal。
- **每 Principal 一个 Host**：`HostManager` 已按 principalId 建 map；两个登录会话进入不同 Host，各自 UID、`.dsh-home`、workspace。空闲 30 分钟回收（`host.idle`）。
- **容量**：Host 懒启动，`max-active` 只限制“同时运行的 Host”，不限制已建档 Principal 数。应用默认 5，生产试点设 10（`MOSS_PORTAL_HOST_MAX_ACTIVE`）；超过上限返回容量失败页，等待空闲回收。10 是上限、不预分配内存：2c4G 上还要留约 1.4G 给 0.23，真正 10 个 Host 同时活着会不够，实际能跑几个由观测决定，不在代码里写死。
- **扩展**：本单元仍是单机。Host map 与 Spring 会话在进程内存，直接加第二台需要粘性会话/共享状态，另开“多机/负载均衡”单元；本单元只记录容量与瓶颈。

## 4. 失败与安全

- `setpriv`/`chown` 缺失、共享 profile 不可读或不可遍历、`package.json` 与 `.moss-deps` 不一致、UID < 30000：portal 启动时 fail-closed；Principal UID 与 portal UID 相同、目录越界/含符号链接：首次启动 Host 时 fail-closed。均不降级为同 UID。
- `setpriv` 切换后必须清掉 inheritable/ambient caps（见 D1）；否则子进程保留 portal 的能力，文件隔离失效。
- 准入开放后，任何在 GT 获得 `moss` 角色的 human 都能首次建档并获得独立 UID 目录；撤权在 GT 侧完成，最长一个 access token 生命周期（10 分钟）后生效。
- 并发 Host 超过 `max-active` 时返回容量失败，不排队、不共享 Host；空闲回收释放槽位。
- 部署：坏 env/坏 DB/健康超时 → 回滚到上一 release；新 release 的 unit 停掉；`/etc/moss/prod/portal.env` 保持上一版。
- 日志/审计不写 launch token、Cookie、密钥；`portal.env` 0600 root。
- nginx 对外仅 443 提供应用内容；80 只做 ACME challenge 与 301；portal 端口绑定 `127.0.0.1`。

## 5. 验收映射

| 验收 | 技术落点 |
|---|---|
| A1 | `online-build.yml` 的 artifact 与 main SHA；下载核对 |
| A2 | `online-deploy.yml` 的 ref/SHA、main 祖先、Build/CI 前置检查，失败在上传前 |
| A3 | nginx + portal 健康探测 |
| A4 | GT 生产 `moss-web` client + `moss` 角色；开放准入 + 首次登录建档 |
| A5 | `SetprivLauncher` + `PosixWorkspaceFiles` + 第二个 Principal 的 uid 检查 |
| A6 | `deploy/online/deploy.sh` 的回滚 |
| A7 | env 权限 + 日志检查 |
| A8 | 0.23 健康检查（docker） |
| A9 | staging 的既有检查不受影响 |

## 6. 开放问题

1. AmbientCapabilities 下 `setpriv` 已在预发实测：切 UID 可用，且必须显式清 caps（D1）；若目标主机行为不同，改用 root（D1 回退）。
2. ~~共享只读 profile 是否满足 DSH 运行（插件管理器是否写 profile）~~：已确认 DSH 0.2.3 每次启动重写 `cordis.yml`，整目录只读符号链接导致生产首启 `EROFS`。已改为每 Principal profile overlay（D3、[ADR 0012](../../decisions/0012-principal-profile-overlay-and-home.md)），共享 profile 保持只读。
3. 生产 Portal 重启会停止所有已启动的 host；M1 接受该中断，HA/滚动重启不在本单元。
4. `production` Environment 的 required reviewers 在单账号下如何设置，由所有者决定（可为 0，依赖手动 dispatch 与 main 守卫）。
5. 生产并发容量与何时加第二台，按上线后的内存/响应观测决定；多机需要粘性会话或共享 Host/Session 状态，另开单元。
