# v11 staging 流水线 · 需求

- 状态：需求 v1.1（2026-12-05），已由所有者确认
- 前置：[v10 门户](../v10-moss-portal/prd.md)已进 main；共享预发主机与 GitHub 仓库可用

## 用户与场景

- **所有者 / 维护者**：每次要把 `staging` 顶端的候选放到真实环境验证，现在只能在本机用 fake OIDC 或手动起进程。希望合入受保护的 `staging` 分支后得到一个可下载的构建产物，再按一次按钮把它变成预发机上一个隔离的实例，用真实 Grand Theory 登录、真实 DSH 跑一轮；验证完能销毁，不污染别人的环境。
- **后续测试者**：拿到一个带 `noindex` 的预发 URL，不需要 SSH，也不需要理解部署细节。
- **现在的替代**：本地 fake OIDC + 手工起 DSH；没有可复现的候选产物，也没有预发 URL。

## 范围

### 做

1. **受保护的 `staging` 分支**：只接受 PR 合入，禁止直接 push（含管理员）；承载“下一个要验证的候选”。
2. **Staging Build**：push `staging` 时构建 `moss-portal` 可执行 jar 与 `web/src` 运行时资产（插件 + 安装脚本），作为该 commit 的 artifact 上传；不接触主机，不构建镜像。
3. **Staging Deploy（手动）**：GitHub Environment `staging` 审批后，只下载该 SHA 已通过的 Build artifact，在共享预发主机上创建一个 **Preview 式隔离实例**（独立目录、端口、DSH home、storage、nginx include 与瞬态 systemd 单元），返回一个独立 URL；不重新构建。默认部署 `staging` 顶端；回滚可指定一个已有 Build 的旧 SHA，负向测试可指定一个没有成功 Build 的 SHA。
4. **实例生命周期**：`list` / `destroy` / `cleanup`；默认最多 4 个实例（主机可用 `MOSS_PREVIEW_MAX` 调整），端口 18500–18599 按空闲分配；`cleanup` 只清理**未运行**且超期的实例；失败创建不留目录、unit、env 或 nginx include。
5. **健康与回滚**：部署先在内部端口探测 `/portal.css` 200，再切 nginx；每一代有自己的 jar、web 资产与 env，同名实例重部署用新一代 unit。**切流前**失败时旧 unit、旧 include、旧 env 与旧 web 原样保留，旧实例继续服务；切流（reload 成功并写元数据）后不再回滚，旧代清理是 best-effort。
6. **主机准备与检查**：`deploy/staging/bootstrap.sh`（所有者执行一次）与 `host-check`（每次部署前）覆盖用户、目录、nginx include、Java/Node/dsh、模板 DSH home 与证书；不检查 PG 连通性，DB 问题通过实例启动失败暴露。
7. **配置**：GitHub Environment `staging`，变量/密钥全部 `STAGING_` 前缀；required 项缺值在碰主机前失败；日志与 artifact 不出现密钥。
8. **文档**：本单元 PRD、技术设计、测试方案、部署 runbook；新增 ADR 记录“预发是隔离 Preview 实例，不是稳定单实例”。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 改 `core/`、`web/` 业务代码 | 本单元只交付发布路径；健康探测用现有 `/portal.css`，不为部署加 actuator；回环绑定用 `SERVER_ADDRESS` 环境变量实现 | 需要专门健康端点或配置项时另开单元 |
| Online Build / Online Deploy / 生产发布 | 生产闸、审批与回滚是独立交付单元 | 第一个可上线的交付单元之后 |
| 每个 PR 自动 Preview | 本单元只服务 `staging` 顶端的手动部署；PR 预览需要额外标签、清理与配额 | 需要 PR 级预览时 |
| 域名申请、ICP 备案、DNS/证书自动化 | 所有者决策与线下流程；流水线只读 `STAGING_*` 变量 | 域名确定后单独做 |
| 自动建 staging 库/角色、改 RDS 白名单 | 涉及共享 RDS 权限与生产隔离 | 所有者一次性准备，流水线只校验 |
| 镜像构建与 registry 推送 | 预发机拉不到 Docker Hub；本单元用主机进程 | 需要多机/多镜像时 |
| 多 Principal、per-Principal UID、审批面 | v10 M1 的已知限制，不在发布单元内 | M2/后续单元 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `.github/workflows/staging-build.yml`、`staging-deploy.yml`（新增） | 否 | 本单元 |
| `deploy/staging/`（bootstrap、preview 脚本、host-check、runbook，新增） | 否 | 预发运维 |
| `docs/versions/v11-staging-pipeline/`（PRD、技术设计、测试方案，新增） | 否 | 本单元 |
| `docs/decisions/0010-*.md`（新增 ADR） | 是（决策事实） | 全仓 |
| 根 `README.md` 的 `deploy/staging/` 目录说明 | 是（现状文档） | 全仓 |
| `.dev-sop/release.md` 的流水线状态 | **是；只有所有者能改** | 发布流程 |

不碰 `core/`、`web/`、`.dev-sop/` 的其他文件；`release.md` 由所有者更新，agent 只提议。

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | `staging` 分支受保护，直接 push 被拒（含管理员），只能经 PR 合入 | 在保护规则下尝试 direct push 失败；`gh api` 读出 `enforce_admins=true` 与必需检查 |
| A2 | push `staging` 产出该 SHA 的 `moss-portal-jar` 与 `moss-web-src` artifact；缺 portal jar 时 Build 失败 | 触发一次 Build，`gh run download` 检查产物与 SHA；在临时分支用 `workflow_dispatch` 模拟缺 jar |
| A3 | Deploy 只接受已有成功 Build 的 SHA；无 Build 时在碰主机前失败 | 在 `staging` 上用 `sha` 输入指定一个无成功 Build 的 commit，检查 `no successful Build` |
| A4 | Deploy 在预发机创建一个隔离实例，健康探测 200，URL 可访问 | 部署一次，`curl` 部署输出的 URL 的 `/portal.css` 与 `/portal` |
| A5 | 两个实例并存：目录、端口、URL 不冲突，销毁一个不影响另一个 | 连续部署两次，分别访问后销毁其中一个，再访问另一个 |
| A6 | 创建失败（切流前的健康不通过/启动超时）不留目录、unit、env 或 nginx include；同名旧实例与其它实例不受影响 | 用能在启动后失败的环境（坏 DB URL / 无效 profile）制造失败；用同名旧实例再失败一次，检查旧实例仍 200（切流后的失败语义只在 TD §3.4 记录，不纳入本用例） |
| A7 | `destroy` 与 `cleanup` 精确移除目标实例；`cleanup` 跳过运行中的实例；实例数不超过默认上限 4（未改 `MOSS_PREVIEW_MAX`） | 创建到上限再创建、销毁后重建、跑一次 cleanup；运行中实例不被清理；`destroy`/`cleanup` 只清主机文件，不删该 tenant 的数据库行 |
| A8 | 日志与 artifact 不含 `STAGING_*` 密钥；required 变量缺失在碰主机前按名字失败 | 检查 run 日志与 artifact；删除一个 required 变量后 dispatch |
| A9 | PR 只改 workflow / deploy / docs，不改业务代码 | `git diff --name-only origin/main...HEAD` 检查 |
| A10 | 所有者按 runbook 能在已准备的共享预发机上完成 bootstrap 并通过 host-check | 在预发机按文档执行，记录输出 |

## 依赖与前置

- 共享预发主机：SkillMaster staging ECS `106.15.158.236`（内网 `172.16.1.223`，4C8G，同 VPC），部署用 root + SSH key（GitHub secret）；可选 `STAGING_KNOWN_HOSTS` 固定 host key。
- 主机运行时：Java 25、Node、`dsh` CLI、nginx、`runuser`、`tar`、`rsync`（≥ 3.1，`--chown` 需要）；DSH 模板 home 预热后约 107 MB（首次安装的下载/缓存可临时到约 1.4G，预热完成后模板本身是 107 MB）。`STAGING_DSH_PROFILE` 必须与预热模板的 profile 同名（默认 `moss-web`）。
- staging DB：`moss_staging`（Moss RDS PG17），RDS 白名单加 `172.16.1.223/32`；角色与生产同形。
- 域名：`staging.grandtheory.cn` 待注册/备案；实例 URL `https://moss-<id>.staging.grandtheory.cn`，`STAGING_HTTPS_PORT` 默认 443，被备案拦截时改 8443。
- Grand Theory staging：`moss-web` client 与测试账号（v10 T9 需要，流水线本身不依赖）；若每个实例用独立子域，client 的 redirect URI 需支持通配或逐实例登记（见技术设计 Q7）。
- GitHub：Environment `staging` 的 `STAGING_*` 变量/密钥；`staging` 分支保护规则（`enforce_admins=true`）。
