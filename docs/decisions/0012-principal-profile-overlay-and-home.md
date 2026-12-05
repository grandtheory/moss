# 0012 · 每 Principal profile overlay 与 `~` = workspace

- 状态：已接受（2026-12-06）
- 相关：[v12 生产流水线](../versions/v12-online-deploy/technical-design.md)、[ADR 0011 生产按 Principal UID 启动](0011-production-principal-uid-launch.md)、[ADR 0001 安全边界](0001-security-boundary.md)、[v4 文件隔离](../versions/v4-isolation/technical-design.md)

## 背景

ADR 0011 的共享 profile 方案假定 Principal 只读访问 `/opt/moss/prod/dsh-home/profiles/moss-web`，用整目录符号链接复用 `node_modules`。生产首启实测推翻了这个假定：DSH 0.2.3 每次启动都重写 profile 的 `cordis.yml`，只读符号链接让 Host 直接以 `EROFS .../profiles/moss-web/cordis.yml` 失败；手工把 `profiles` 换成可写目录后工作台才能启动。DSH 还会在 profile 下维护 `.plugin-manager`。

同一轮上线还暴露了两个相关问题：

- bootstrap 只启动了一次 dsh 做预热，没有安装 profile 依赖；`node_modules` 缺失导致部署被门禁拒绝，且 pnpm 12 会因 protobufjs 的 postinstall 在非交互安装中直接失败。
- Principal 的 `HOME` 指向私有 home 时，DSH 文件工具把 `~/x` 展开到 `home/x`，而 shell 的 cwd 是 `workspace/`；模型写 `~/x` 与读相对路径 `x` 落在不同位置，Tool Guard 的 workspace 路径策略也对不上。

## 决策

1. **每 Principal 一份 profile overlay，共享 profile 保持只读。** `PosixWorkspaceFiles.linkSharedProfiles` 在 `<principal>/.dsh-home/profiles/<name>` 建真实目录（0700，Principal UID 所有）：
   - `cordis.yml` 是普通文件（0600，首次从共享 profile 复制），DSH 可重写；
   - `.plugin-manager/` 是真实目录；
   - 其余条目（`node_modules`、`plugins`、`package.json`、`cordis.patch.yml`、`pnpm-lock.yaml`、`pnpm-workspace.yaml`、`.moss-deps`、`.moss-prewarmed` 等）逐项符号链接到共享 profile。
   - 迁移：旧的整目录 `profiles` 符号链接被替换成真实目录；与共享 profile 同名的 overlay 条目必须是预期的符号链接或普通 `cordis.yml`，否则 fail-closed（错误信息提示删除该 overlay 后由 provision 重建）。Principal 之间仍不共享任何可写状态。
2. **隔离模式下 `HOME` = Principal 的 workspace。** `DshWebHost` 启动 `dsh web` 时设 `HOME=<principal>/workspace`，`TMPDIR=<principal>/tmp`，XDG 配置/缓存/数据/状态目录和 `DSH_AGENTS_HOME` 留在 `<principal>/home` 下，`DSH_HOME` 仍是 `<principal>/.dsh-home`。于是 DSH 文件工具展开的 `~/x` 与 shell 的 `x` 都落在同一个 workspace；DSH 的用户级 agents 目录不会和 workspace 里的项目级 `.agents` 混在一起。headless `DshRuntime` 也采用同一组变量。
3. **Tool Guard 在授权前归一化 `~/`。** 仅当 DSH 进程的 `HOME` 等于 `MOSS_WORKSPACE_PATH`（隔离模式）时，`moss-tool-guard.mjs` 对 `file_path`、`path`、`office_*`/`document_*` 的 `input` 把 `~/x` 转成 `x`，再交给 Java 的 `WorkspacePathPolicy.resolveWithin`；裸 `~`/`~/` 表示 workspace 根，按“没有可检查的路径”上报（根本身仍被策略拒绝）。staging 的 `off` 模式继承 `HOME`，`~` 路径按“没有可检查的路径”上报，需要路径的工具 fail-closed。授权检查的路径与实际写入的路径因此一致；`bash` 仍由 UID/POSIX 兜底（ADR 0001）。
4. **共享 profile 依赖由 bootstrap 显式安装。** `bootstrap.sh` 用 `dsh plugin --profile <name> install`（pnpm，以 `moss` 运行、stdin 关闭）安装 `node_modules`，成功后才写 `.moss-deps`。`pnpm-workspace.yaml` 需要 `strictDepBuilds: false`（pnpm 11+ 默认把未批准的构建脚本当失败）；bootstrap 会在 `install-profile.mjs` 之后补上该键，因此回滚到旧 SHA 也能安装。安装期间临时把共享 profile 改成 `moss` 可写，任何退出路径都由 trap 恢复 root 属主与只读位。`host-check.sh` 与部署门禁要求 `pnpm` 在 PATH。

## 后果

- 共享 profile 不再需要 Principal 可写，也不再把“DSH 是否写 profile”留给验收判定；每个 Principal 多出约一个 `cordis.yml` 与空 `.plugin-manager` 的磁盘开销。
- `.dsh-home` 内的 overlay 属于 Principal UID；portal 建目录后 `chown -R`，共享条目是符号链接，`chown -R` 不会跟随。
- `~` 现在是每个 Principal 自己的 workspace，不再是操作系统账号的 home。`~user` 形式不做展开（保持字面路径，Tool Guard 会按相对路径拒绝或交给 DSH 处理）；Principal 的私有 home 仍可通过 `$HOME/..` 之外的绝对路径访问，但受 UID/POSIX 限制。
- `file-isolation=off`（staging 预览）保持同 UID、继承 `HOME/TMPDIR`、cwd 用 `settings.cwd`，不启用 overlay 语义。
- overlay 的父目录（`.dsh-home/profiles`、`profiles/<name>`）由 Principal UID 所有；portal 在写入前会把真实路径复检为仍在 `.dsh-home` 下，但 Java 没有 openat 级的一体化封装，检查与写入之间的替换窗口不能完全消除（与 storage.root 的祖先校验同一性质）。残余风险只落在 Principal 自己的目录内。
- 迁移只覆盖由 `PosixWorkspaceFiles` 管理的 Principal 目录。手工修复过的 overlay 必须与代码生成的形状一致；若 `node_modules` 等条目是复制出来的真实目录而不是指向共享 profile 的符号链接，provision 会 fail-closed 并提示删除该 overlay，由下一次 provision 重建。
- ADR 0011 决策 3 中“整目录符号链接”的表述由本 ADR 取代；其余决策不变。
