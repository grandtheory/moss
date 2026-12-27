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
   - `cordis.patch.yml` 也是普通文件（0600，首次从共享 profile 复制）。DSH 设置页保存时会把整个 `cordis.patch.yml` 原子替换成新的普通文件（而不是写穿符号链接；2026-12-26 生产实测：符号链接变为 Principal UID 的普通文件，共享文件未变）；provision 以 overlay 内的 `.moss-cordis-patch.base.yml` 为共享基线做按条目三方合并：用户改过的条目保留，其余条目跟随共享 profile 升级，旧布局的符号链接直接迁移成副本。基线缺失时以当前共享版本为基线补齐：用户副本非空且可解析时整个原样保留（其中与当前共享不同的条目被保守视为用户修改，当前共享新增而用户副本没有的条目也不会自动补入；后续共享对这些条目的升级不生效，删除该 Principal 的对应 overlay 后由 provision 重建可恢复跟随；用户副本为空/纯注释/`[]` 时回退共享）；
   - `.plugin-manager/` 是真实目录；
   - 其余条目（`node_modules`、`plugins`、`package.json`、`pnpm-lock.yaml`、`pnpm-workspace.yaml`、`.moss-deps`、`.moss-prewarmed` 等）逐项符号链接到共享 profile。
   - 迁移：旧的整目录 `profiles` 符号链接被替换成真实目录；与共享 profile 同名的 overlay 条目必须是预期的符号链接、普通 `cordis.yml`、普通 `cordis.patch.yml` 或真实 `.plugin-manager/` 目录，否则 fail-closed（条目异常时提示删除该 overlay 后由 provision 重建）。Principal 之间仍不共享任何可写状态。
2. **隔离模式下 `HOME` = Principal 的 workspace。** `DshWebHost` 启动 `dsh web` 时设 `HOME=<principal>/workspace`，`TMPDIR=<principal>/tmp`，XDG 配置/缓存/数据/状态目录和 `DSH_AGENTS_HOME` 留在 `<principal>/home` 下，`DSH_HOME` 仍是 `<principal>/.dsh-home`。于是 DSH 文件工具展开的 `~/x` 与 shell 的 `x` 都落在同一个 workspace；DSH 的用户级 agents 目录不会和 workspace 里的项目级 `.agents` 混在一起。headless `DshRuntime` 也采用同一组变量。
3. **Tool Guard 在授权前归一化 `~/`。** 仅当 DSH 进程的 `HOME` 等于 `MOSS_WORKSPACE_PATH`（隔离模式）时，`moss-tool-guard.mjs` 对 `file_path`、`path`、`office_*`/`document_*` 的 `input` 把 `~/x` 转成 `x`，再交给 Java 的 `WorkspacePathPolicy.resolveWithin`；裸 `~`/`~/` 表示 workspace 根，按“没有可检查的路径”上报（根本身仍被策略拒绝）。staging 的 `off` 模式继承 `HOME`，`~` 路径按“没有可检查的路径”上报，需要路径的工具 fail-closed。授权检查的路径与实际写入的路径因此一致；`bash` 仍由 UID/POSIX 兜底（ADR 0001）。
4. **共享 profile 依赖由 bootstrap 显式安装。** `bootstrap.sh` 用 `dsh plugin --profile <name> install`（pnpm，以 `moss` 运行、stdin 关闭）安装 `node_modules`，成功后才写 `.moss-deps`。`pnpm-workspace.yaml` 需要 `strictDepBuilds: false`（pnpm 11+ 默认把未批准的构建脚本当失败）；bootstrap 会在 `install-profile.mjs` 之后补上该键，因此回滚到旧 SHA 也能安装。安装期间临时把共享 profile 改成 `moss` 可写，任何退出路径都由 trap 恢复 root 属主与只读位。`host-check.sh` 与部署门禁要求 `pnpm` 在 PATH。

## 后果

- 共享 profile 不再需要 Principal 可写，也不再把“DSH 是否写 profile”留给验收判定；每个 Principal 的 overlay 多出 `cordis.yml`、`cordis.patch.yml`、`.moss-cordis-patch.base.yml` 三个 0600 文件与空 `.plugin-manager/`。
- `.dsh-home` 内的 overlay 属于 Principal UID；portal 建目录后 `chown -R`，共享条目是符号链接，`chown -R` 不会跟随。
- `~` 现在是每个 Principal 自己的 workspace，不再是操作系统账号的 home。`~user` 形式不做展开（保持字面路径，Tool Guard 会按相对路径拒绝或交给 DSH 处理）；Principal 的私有 home 仍可通过 `$HOME/..` 之外的绝对路径访问，但受 UID/POSIX 限制。
- `cordis.patch.yml` 从符号链接变为 0600 普通副本，并新增 `.moss-cordis-patch.base.yml`；DSH 设置保存不会再破坏 overlay 校验，共享 profile 的 patch 升级在下次 provision 时按条目合入已有副本。已知合并限制：只支持块式 `- id:`/`- insert:` 条目与单个 insert 块，块内 flow/单行写法、根缩进写法、多个 insert 块或共享非空不可解析时 fail-closed（共享为空序列 `[]` 时输出共享空序列）；条目按整块比较（用户改过某个 id 的条目后，共享后续对该条目任意字段的升级都会被保留的用户块覆盖）；用户副本为空、纯注释或 `[]`（含 `[ ]` 与行内注释）时回退为共享版本；重复 id 用出现顺序的 `#2` 后缀区分；共享版本未变时原样保留用户副本，共享升级时输出顺序与条目外注释以共享 profile 为准（用户重排/仅注释修改不保留）；与 DSH 设置保存之间没有跨进程锁，最多 3 轮合并尝试（最多 2 次重读重试后强制写入），极端并发下仍可能用旧快照覆盖最近一次保存。需要时删除该 overlay 由 provision 重建。
- 迁移是单向的：回滚到已实现 overlay 的旧 SHA 前，先删除受影响 Principal 的 `.dsh-home/profiles/<name>`（或恢复 `cordis.patch.yml` 符号链接并删除基线），否则旧二进制的 overlay 校验会以“profile overlay 条目异常”拒绝启动 Host；回滚到更早的整目录符号链接实现（`8fd105d^` 及之前）前，则需删除整个 `.dsh-home/profiles`（或恢复整目录符号链接），否则旧二进制会因 `profiles` 不是符号链接而拒绝启动。
- `file-isolation=off`（staging 预览）保持同 UID、继承 `HOME/TMPDIR`、cwd 用 `settings.cwd`，不启用 overlay 语义。
- overlay 的父目录（`.dsh-home/profiles`、`profiles/<name>`）由 Principal UID 所有；`cordis.patch.yml` 与基线的读写从 Principal 根起用 `SecureDirectoryStream` 逐级 `NOFOLLOW` 打开目录句柄、相对句柄原子替换，读文件用 `O_NOFOLLOW` 并限制 4 MiB 上限；文件系统 provider 不支持 `SecureDirectoryStream` 时 fail-closed，不降级为按路径读写。overlay 其余路径操作（新建 `cordis.yml`、`.plugin-manager/` 的创建/权限、校验/创建符号链接）仍按路径执行并在操作前复检真实路径，与 Principal 并发替换之间存在窗口：Principal 在窗口内把 overlay 换成指向其他 Principal 目录或共享 profile 的符号链接时，portal 可能以自身 caps 在目标处产生创建/权限副作用后才 fail-closed，不能声称完全不可跨目录写入（彻底消除需要目录 fd 级创建目录/符号链接接口，本修订不做）。另外 Java NIO 的目录/文件打开不带 `O_NONBLOCK`/`O_DIRECTORY`，若 Principal 在类型检查与打开之间换成 FIFO，打开可能阻塞。残余风险的修复方向是把整个 overlay 创建也改为句柄级操作或收紧父目录属主。
- 迁移只覆盖由 `PosixWorkspaceFiles` 管理的 Principal 目录。手工修复过的 overlay 必须与代码生成的形状一致；若 `node_modules` 等条目是复制出来的真实目录而不是指向共享 profile 的符号链接，provision 会 fail-closed 并提示删除该 overlay，由下一次 provision 重建。基线文件是符号链接时按缺失处理并被原子覆盖为共享版本（不跟随链接），基线是目录等其他类型则 fail-closed。若共享 profile 没有 `cordis.patch.yml` 而 overlay 仍有旧条目或基线，同样 fail-closed 并提示删除 overlay 重建。
- ADR 0011 决策 3 中 profile overlay 的条目形态由本 ADR 修订（可写 `cordis.yml`、`cordis.patch.yml` 与基线、`.plugin-manager/`，其余共享条目符号链接）；其余决策不变。
