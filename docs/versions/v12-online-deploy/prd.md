# v12 生产流水线 · 需求

## 用户与场景

组织的成员在浏览器里打开生产门户，用飞书账号经 Grand Theory 登录，首次登录自动建立自己的 Principal，进入 DSH 工作台；多个 Principal 的 Agent 在这台生产服务器上调度和消费任务。现在这套新门户只在预发（`moss-t5.staging.grandtheory.cn`）可用；生产上跑的仍是 Hermes 0.23（飞书 Bot），新门户没有生产部署路径。

v11 只交付了 CI / Staging Build / Staging Deploy 三段；本单元补齐 **Online Build / Online Deploy**，并把新门户按生产要求（按 Principal UID 隔离）部署到 `moss-prod`。

## 范围

### 做

1. **Online Build**：`main` 的 push 触发构建，产出与 `main` SHA 绑定的 portal jar 与 `web-src` artifact（只在 CI 通过后）。
2. **Online Deploy**：手动 dispatch、`production` Environment 审批；只部署已有 Online Build 的 `main` SHA，不接受任意分支或未构建的提交。
3. **生产主机准备**：`moss-prod`（`106.15.67.224` / `172.16.1.220`）由所有者安装运行时（Java 25、Node 24.22.3+、`dsh`、`pnpm`、nginx、rsync、setpriv、openssl）；bootstrap 幂等建 `moss` 用户、目录、unit、nginx site 并安装共享 profile 依赖；host-check 校验运行时、TLS 与隔离前置。
4. **生产隔离**：DSH host 进程按 Principal UID 运行，文件权限由 UID + POSIX 保证（红线段 3），生产 **不允许** `FILE_ISOLATION=off`。
5. **多 Principal 准入**：门户按 Grand Theory 的授权开放——任何拿到 `aud=moss` + `moss` 角色的 human Principal 都可以登录，首次登录自动建立 Principal/UID/Workspace；不再维护 Moss 侧账号名单。`allowed-sub` 保留为可选的应急收窄。
6. **生产配置**：Grand Theory 生产 `moss-web` OIDC client（redirect、secret、system key、角色）；生产库（Moss RDS 上的 `moss_prod` 库/角色 + 白名单 `172.16.1.220/32`，不复用旧的 `moss` 库）；生产域名与 Let's Encrypt 证书；GitHub `production` Environment 的变量与密钥。
7. **与 0.23 共存**：新门户使用 80/443 与 nginx，0.23 继续占 8643；本单元不改 0.23 的容器、配置或数据。
8. **失败回滚**：部署失败时保留上一版生产 release 继续服务；新 release 的进程被停止，incoming 与临时文件被清理，失败 release 目录按保留策略回收。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 停掉/替换 Hermes 0.23 | 它还在接飞书 DM 和 cron；切换需要单独的迁移与灰度 | 新门户生产验证通过后，另开切换单元 |
| 合并 `main` 后自动部署生产 | 生产必须人工审批；自动部署会把合并动作直接变成线上变更 | 有稳定发布节奏后再评估 |
| 多机/HA/弹性扩容 | 本单元只落一台生产机；容量问题先记录 | Agent 并发超过单机容量时 |
| 从 0.23 迁移历史会话/数据 | 两套数据模型不同；新门户用独立库 | 产品确认需要承接旧会话时 |
| 桌面/移动客户端、PWA 安装 | v8 只做了 spike；manifest 当前 401 | 另行立项 |
| 改 staging 流水线行为 | 预发已验收，避免回归 | 除非实现需要抽取共享脚本 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `.github/workflows/online-build.yml`、`online-deploy.yml` | 否 | 仅生产发布 |
| `deploy/online/`（bootstrap、deploy、host-check、release 说明） | 否 | 仅生产主机 |
| `docs/versions/v12-online-deploy/`、新增 ADR | 否 | 本单元 |
| `core/portal` 的 Host 启动 seam（若 UID 隔离需要改代码） | **是**（共享面） | portal、harness、后续 agents/channels |
| `core/portal` 的登录准入（`allowed-sub` 语义） | **是**（共享面） | portal、后续多用户/角色准入单元 |
| Grand Theory 仓的生产 OIDC 配置 | 外部仓 | GT 生产 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | `main` push 经 CI 后产出 Online Build artifact，且与 `main` SHA 一致 | 下载 artifact，核对 `head_sha` 与内容 |
| A2 | Online Deploy 拒绝非 `main` ref、无 Online Build 的 SHA；另有 main 祖先与 CI 绿两道防御门 | 前两类可 dispatch 复现并在上传前失败；后两类在正常流程下不可构造（Build 只在 main 且 CI 绿后产出），由门禁代码与审计核对 |
| A3 | 生产门户可访问：`/portal.css` 200、`/portal` 302 到 Grand Theory | curl 生产 URL |
| A4 | 两个不同的生产账号都能完成飞书 → Grand Theory → 门户 → 各自 DSH 工作台 | 两个账号真实浏览器实测；各自首次登录自动建 Principal |
| A5 | 两个 Principal 的 host 进程 UID 不同，跨 Principal 文件不可读 | `ps -o user`、`stat -c %U`、跨 UID `cat` 被拒 |
| A6 | 坏配置部署失败后回滚，上一版仍 200 | 用坏 DB 重部署一次并检查 |
| A7 | 生产日志无密钥；`portal.env` 为 `600 root` | grep 部署日志、`ls -l` |
| A8 | 部署期间 Hermes 0.23 保持 healthy，飞书入口不受影响 | `docker ps`、0.23 健康检查 |
| A9 | staging 流水线行为不变 | staging 的 `verify`/部署不受影响 |

每条验收在 test-plan 中有对应用例。

## 依赖与前置

- Grand Theory 生产加 Moss 的 `moss-web` client（client id、secret、system key、角色），并给需要用 Moss 的成员授 `moss` 角色（GT 是准入的唯一来源）。
- 生产域名与 DNS（建议 `moss.grandtheory.cn`）、Let's Encrypt 证书。
- Moss RDS 生产库/角色与白名单 `172.16.1.220/32`。
- GitHub `production` Environment：主机 `106.15.67.224`、部署用户/密钥、DB、OIDC、模型密钥。
- `moss-prod` 容量：当前 2c4G，已停 `skillmaster-ops`；Hermes 0.23 占用约 1.4G。
- 0.23 的容器、compose 与数据保持原样。
