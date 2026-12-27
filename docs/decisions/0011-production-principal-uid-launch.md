# 0011 · 生产按 Principal UID 启动 DSH Host

- 状态：已接受（2026-12-05）；决策 2、3 由 [ADR 0012](0012-principal-profile-overlay-and-home.md) 修订
- 相关：[v12 生产流水线](../versions/v12-online-deploy/technical-design.md)、[ADR 0001 安全边界](0001-security-boundary.md)、[v4 文件隔离](../versions/v4-isolation/prd.md)

## 背景

v4 已经实现了按 Principal 的 POSIX 边界：`PosixWorkspaceFiles` 建 0700 目录、复用共享 profile、`chown -R <osUid>`；`SetprivLauncher` 用 `setpriv --reuid/--regid` 启动 DSH；`DshRuntime`（headless）已按 UID 启动。v10 的 portal（M1）只走同 UID 的 `DshWebHost` 路径，`MossRuntimeConfig` 在 `file-isolation=required` 时直接拒绝启动，注释写明“生产隔离由部署单元补齐”。

v12 要把门户部署到生产，红线段 3 要求文件隔离靠每 Principal UID + POSIX，而不是 Tool Guard。因此必须把 portal 的 Host 启动接到已有的 UID 模型上。

## 决策

1. **portal 以 `moss` 用户运行，持有最小 AmbientCapabilities**：`CAP_SETUID`、`CAP_SETGID`、`CAP_CHOWN`、`CAP_FOWNER`、`CAP_DAC_OVERRIDE`、`CAP_KILL`；`NoNewPrivileges=true`，文件系统硬化。若预发验证发现 ambient caps 下 `setpriv` 不可用，回退 `User=root` + 同样的硬化；不允许静默退回同 UID。
2. **每个 Principal 的 DSH host 以数字 UID 启动**：portal 先 `PosixWorkspaceFiles.provision`（0700 目录、profile overlay、`chown -R`），再以 `setpriv --reuid=<osUid> --regid=<osUid> --clear-groups --inh-caps=-all --ambient-caps=-all -- dsh ...` 启动 `dsh web`；`DSH_HOME` 指向该 Principal 的 `.dsh-home`，不是 portal 的共享 home。**非 0 → 非 0 的 UID 切换不会清 capabilities**，不显式清 inheritable/ambient 会让子进程保留 portal 的 `CAP_DAC_OVERRIDE/CHOWN/KILL`，文件隔离失效（预发实测 `CapEff=0xeb` → 清后 `0`）。
3. **共享 profile 只读**：`/opt/moss/prod/dsh-home/profiles/moss-web` root 所有、不可 group/other 写。Principal 的 `.dsh-home/profiles/<name>` 是每 Principal 的 overlay（可写 `cordis.yml`、`cordis.patch.yml` 与基线文件、真实 `.plugin-manager/` + 其余共享条目符号链接），见 [ADR 0012](0012-principal-profile-overlay-and-home.md)。
4. **fail-closed**：`setpriv`/`chown` 缺失、共享 profile 不可读/不可遍历、`package.json` 与 `.moss-deps` 不一致、UID < 30000 在 portal 启动时拒绝；Principal UID 与 portal UID 相同、目录越界或含符号链接组件在首次启动 Host 时拒绝。任一条满足都不降级。
5. **准入按 Grand Theory 授权开放**：portal 不再要求 `allowed-sub` 单值。任何通过 GT 校验（`aud=moss`、human、`roles` 含 `moss`）的账号都可登录，首次登录自动建 Principal 并分配 UID；`allowed-sub` 保留为可选应急收窄。GT 的 `access_grant` 是唯一授权来源。

## 后果

- portal 不再是“同 UID 的 M1 预览”，生产可以在同一台机器上安全承载多个 Principal 的 agent 进程；跨 Principal 读写由内核权限拒绝，而不是应用层检查。多个成员可以同时登录，各自首次建档并获得独立 UID。
- `MossRuntimeConfig` 去掉 `required` 的抛异常分支，委托 `MossIsolation` 做启动前校验；`DshWebHost` 增加 `DshProcessLauncher` 与 `RuntimeLocation`（携带 osUid/dshHome/workspaceRoot）；`MossAssembly.provisionWorkspace` 返回 `RuntimeLocation`。这些改动落在 `core/portal` 与 `core/harness` 共享面，需要同步架构测试与 v4 隔离验收。
- portal 进程拥有 `CAP_SETUID`/`CAP_CHOWN` 等能力，爆炸半径高于普通 `moss` 进程；用 systemd 的 caps 白名单、`ProtectSystem`、`PrivateTmp`、只读 `/opt` 与 `ReadWritePaths` 收窄。
- 共享只读 profile 若被 DSH 的插件管理器写入而失败，需要另开“每 Principal 可写 profile 层”单元；已由 [ADR 0012](0012-principal-profile-overlay-and-home.md) 的 overlay 方案落地。
- Portal 重启会停止所有 host；M1 接受，滚动/HA 不在本单元。
- 0.23 的容器与 8643 不受影响；两套 Moss 共用主机资源，主机容量与升级另议。
