# 0010 · 预发是共享主机上的隔离 Preview 实例

- 状态：已接受（2026-12-05）
- 相关：[v11 staging 流水线](../versions/v11-staging-pipeline/technical-design.md)、[`.dev-sop/release.md`](../../.dev-sop/release.md)

## 背景

v10 的 T9 需要真实 Grand Theory/飞书登录 + 真实 DSH 才能判定，但仓库只有 CI：没有 `staging` 分支、没有候选产物、没有预发部署路径。团队已有一台共享预发 ECS（SkillMaster 也在用），主机拉不到 Docker Hub，DSH Host 需要 Node 与 `dsh` 运行时。

## 决策

1. **`staging` 是受保护的候选分支**：只接受 PR 合入；push 只触发构建，不部署。
2. **构建与部署分离**：`Staging Build` 在 push `staging` 时产出 portal jar 与 `web/src` 资产并绑定 SHA；`Staging Deploy` 手动、经 GitHub Environment `staging` 审批，只下载该 SHA 已成功的构建产物，不重新构建。
3. **部署是隔离 Preview 实例**：每个实例有独立目录、端口（18500–18599）、DSH home、storage、tenant（默认 `t_staging_<id>`）、nginx include 与瞬态 systemd 单元；每一代有自己的 jar、web 资产与 env，同一 id 重部署用新一代先健康、再切 nginx、最后停旧代并清理旧代文件。默认上限 4 个（`MOSS_PREVIEW_MAX` 可调）；`destroy` 精确移除，`cleanup` 只清理未运行的超期实例。
4. **用主机进程，不用容器**：portal 要拉起 Node 的 DSH 子进程，容器镜像必须同时带 Java 25、Node 与 dsh，而主机无法从 Docker Hub 拉取；隔离改由专用用户 `moss` + cgroup（`MemoryMax`）+ 每实例目录与 nginx include 提供。实例目录与父目录 root 所有，只有 `dsh-home`、`storage`、`work`、`web-<gen>/web/` 与 jar 归 `moss`，防止 moss 用 symlink 把 root 写操作引到 `/etc` 等位置。
5. **不共用 SkillMaster 的目录、域名或 secret**：只共用 ECS 与 nginx；Moss 使用 `/opt/moss`、`/etc/moss`、`/srv/moss`、`moss-preview-*` 单元与 `STAGING_*` 配置。数据库用 Moss 自己的 RDS（PG17）上的 `moss_staging`，每个实例再按 tenant 分开。
6. **域名与端口是变量**：默认 `443` + 通配证书；若备案拦截，改 `STAGING_HTTPS_PORT=8443`，流水线不变。
7. **不改业务代码**：健康探测用现有 `GET /portal.css`；本单元只新增 workflow、`deploy/staging/**` 与文档。

## 后果

- 没有“稳定的 staging URL”；每次部署是一个具名实例，验证完销毁。需要长期地址时再开“稳定 staging”单元。
- 所有实例共用 `moss_staging` 数据库；deploy 用全局锁串行启动，避免并发迁移；实例间靠独立 tenant 分开 Principal/Workspace/Session 与审计。`destroy` 只清主机文件，不删数据库里该 tenant 的行；同一个 id 重建会复用旧 tenant 的数据。
- 多实例依赖通配 DNS/证书 `*.staging.skillmasterai.com`（2026-12-12 域名切换后；原为 `*.staging.grandtheory.cn`）（Q4）；Q4 不满足时 T5/T6 标记 blocked，退化为单实例固定主机名。Grand Theory 的 `moss-web` client 要支持通配 redirect 或逐实例登记（Q7）；Q7 不满足时 T5 只用本地 fake OIDC 验证 host 链路（部分执行），真实登录不执行，T6 的多实例部分不受影响。
- 每实例复制约 107 MB 的 DSH 模板 home；模板首次安装的下载/缓存可临时到约 1.4G。4 个实例约 428 MB，主机磁盘与内存需实测。
- 预发机是大陆节点；未备案时 443 可能被拦，8443 是回退，不是豁免。
- SkillMaster 的预发与 Moss 实例共享主机资源；Moss 侧以 `MemoryMax` 与实例上限约束，不影响对方服务。

## 备选

- **固定单实例 staging**：更简单，但一次验证会覆盖上一个候选，人员并行时会互相踩。
- **容器镜像**：隔离更彻底，但需要一次性载入含 Java+Node+dsh 的大镜像，且每次 DSH 依赖更新都要重建，成本高于收益。
- **只做 Staging Build**：v10 T9 仍然跑不了，不能判定 v10 的真实链路。
