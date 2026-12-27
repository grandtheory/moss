# v4 文件隔离 · 测试方案

- 状态：已执行（2026-11-30）

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 目录与权限 | T1、T2 |
| A2 跨 Principal 拒绝 | T3 |
| A3 Runtime 身份 | T4 |
| A4 私有运行环境 | T5 |
| A5 fail-closed | T6 |
| A6 路径逃逸 | T7 |
| A7 UID 稳定 | T8 |
| A8 隔离开关 | T9 |
| A9 依赖方向与回归 | T10 |
| A10 用户 `.env` 与平台密钥 | T11 |

## 用例

### T1 · provision 布局、mode 与幂等

- 前置：Linux、root 或具备 `CAP_CHOWN`；临时 `storage.root`；一个 Principal `os_uid=31001`、一个 Workspace。
- 步骤：调用 `WorkspaceFiles.provision(location)`；对 `principals/`、Principal 根、`workspace/ sessions/ storages/ tmp/ .dsh-home/ home/` 执行 `stat`；再调用一次 provision，重复 `stat`。
- 期望：`principals/` 为 `711`（owner 为网关进程；2026-12-13 hotfix 后现行实现与 v12 T5 为 `0755`，见 v12 technical-design 注记）；Principal 根及子树为 `700`、owner 为 `31001`；第二次结果与第一次逐项相同，不报错。

### T2 · v3 遗留目录修正

- 前置：手工创建与 v3 相同的目录树，owner 为网关 UID、mode `755`；`sessions/` 下放一个 JSONL 文件。
- 步骤：以 root 调用 provision；`stat` 目录与 JSONL；再启动一次。
- 期望：目录 owner 改为 `31001`、mode 改为 `700`；JSONL 不再属于网关 UID；第二次 provision 不改变结果。

### T3 · 跨 Principal 读写拒绝

- 前置：T1 已为 A（`31001`）和 B（`31002`）各 provision 一套；准备一个以指定 UID 运行的小探针（读、列目录、写文件）。
- 步骤：以 `31001` 运行探针对 B 的 `workspace/`、`sessions/`、`.dsh-home/` 做读、列、写；再对 A 自己的目录做同样操作。
- 期望：对 B 的读/列/写返回 `EACCES`；对 A 自己的操作成功；`principals/` 在 711 验收时可穿越不可列（2026-12-13 hotfix 后为 0755，可列目录名，Principal 根仍 0700 不可读列）。

### T4 · Runtime 以 Principal UID 启动

- 前置：Linux root + `setpriv`；脚本化 DSH 命令（`id -u` 后退出）作为 `--dsh-command`；`--file-isolation=required`。
- 步骤：启动 Runtime；读取子进程输出。
- 期望：输出为 `31001`，不是网关 UID、不是 `0`；用 `ps -o uid` 复核。

### T5 · 私有运行环境

- 前置：T4 环境；脚本化 DSH 打印 `HOME`、`TMPDIR`、`DSH_HOME`、`npm_config_cache` 与 `ls -ld`。
- 步骤：启动 Runtime，捕获环境；检查 `.dsh-home/profiles` 链接目标与权限；尝试从另一个 Principal 写该目录。（后续由 [ADR 0012](../../decisions/0012-principal-profile-overlay-and-home.md) 修订为每 Principal overlay，验收以 ADR 0012 与 v12 T5 为准。）
- 期望（历史，ADR 0012 前）：四个变量都位于 `p_A` 之下且为 `700`；`profiles` 指向共享只读目录、不可写；跨 Principal 写失败；没有共享可写缓存。
- 现行期望（ADR 0012 后，验收以 v12 T5 为准）：四个变量都位于 `p_A` 之下且为 `700`；`.dsh-home/profiles` 是真实目录，overlay 条目逐项符号链接，`cordis.yml`/`cordis.patch.yml`/基线为 0600 可写副本；跨 Principal 写失败；没有共享可写缓存。

### T6 · 隔离失败时 fail-closed

- 前置：Linux 非 root（或 `setpriv` 不在 PATH）；`--file-isolation=required`。
- 步骤：启动 Runtime；分别模拟 chown 失败、UID 无效、`setpriv` 缺失、Principal UID 与网关 UID 相同。
- 期望：每次启动都失败；chown 失败与 `setpriv` 无法启动的错误包含“无法建立文件隔离”；`setpriv` 目标 UID 不可切换或参数错误导致子进程立即非零退出时，表现为启动失败（RPC 连接关闭/写入失败），不承诺固定文案；Principal UID 与网关 UID 相同在 `SetprivLauncher.start` 内拒绝，不产生子进程。

### T7 · 路径逃逸拒绝

- 前置：`storage.root` 与一个 Principal；在路径组件中放符号链接指向 root 外；另准备 storage.root 本身为符号链接、祖先 group/other 可写且无 sticky、以及 storage.root group/other 可写的用例。`Workspace` 含 `..` 由 domain 构造器直接拒绝（`TenancyRulesTest`），不会进入 locator。
- 步骤：调用 provision/启动（做 IO 前校验）；locator 只校验 storage.root 越界。
- 期望：provision/启动拒绝；不创建 root 外的文件；错误信息指出越界路径或不可信祖先；storage.root 为符号链接、storage.root 或任一祖先对 group/other 可写且无 sticky 时也拒绝。locator 不跟随符号链接，符号链接由 provision 拒绝。

### T8 · UID 与 owner 跨重启稳定

- 前置：PG 模式（v3）与同一 `storage.root`；T1 的 Principal。
- 步骤：provision、关闭、重新打开数据库与进程、再次 provision/启动；比较 `os_uid` 与 `stat`。
- 期望：`os_uid` 不变；目录 owner 不变；不重新分配 UID。

### T9 · 隔离开关

- 前置：无 root 的 macOS/Linux；脚本化 DSH。
- 步骤：默认参数启动一次；再加 `--file-isolation=off` 启动一次。
- 期望：默认拒绝启动并报“无法建立文件隔离”；`off` 启动成功并输出 `WARN 文件隔离已关闭`；两次都不宣称隔离。

### T10 · 回归与依赖方向

- 前置：仓库根。
- 步骤：`python3 scripts/check_docs.py`；`mvn -B -f core/pom.xml verify`。
- 期望：链接检查退出 0；全量测试全绿；`ArchitectureTest` 通过，`application` 不依赖 filesystem/DSH 适配器。

### T11 · 用户 `.env` 与平台密钥分离

- 前置：T1 的 Principal A；`workspace/.env` 写入 `MY_USER_KEY=user-value`、`HOME=/tmp/escape`、`XIAOMI_API_KEY=user-key`；平台环境注入 `XIAOMI_API_KEY=platform-key`。
- 步骤：用 `DshRuntime.environment` 构造子进程环境，比较用户键、模型键与 `HOME`；把 `.env` mode 改为 `644`，再 provision 一次；Linux 探针额外检查 `.env` owner/mode。
- 期望：`MY_USER_KEY=user-value`；`XIAOMI_API_KEY` 为用户值（覆盖平台值）；`HOME` 仍是私有 home；`.env` 被修回 600；Moss 启动路径不写平台密钥到 workspace/DSH_HOME；`.env` 中长度 ≥4 的值不进入 DEBUG 日志（更短值无法安全替换，不保证）。真实 DSH 自身是否落盘不在本用例保证。

## 环境与数据

- **权威环境**：Linux + root（或 `sudo`）+ util-linux `setpriv` + `chown`；CI 的 Linux runner 或 Linux 容器。测试 UID `31001`、`31002` 不与系统用户冲突。
- 权威探针：先用普通用户执行
  `mvn -B -q -f core/pom.xml -pl harness -am package dependency:copy-dependencies -DoutputDirectory=target/probe-libs -DskipTests`，
  再执行 `sudo env "PATH=$PATH" bash scripts/verify-file-isolation.sh`；非 Linux/非 root 返回 77（未执行，不算通过）。
- **macOS 本机**：只能跑 `--file-isolation=off`、路径/记录/命令拼装单测与 `check_docs`；同 UID 结果不计入 A2/A3。
- 临时根：`mktemp -d /tmp/moss-isolation.XXXXXX`，用例结束 `trap` 清理；不写入仓库。
- CI：Linux 步骤用 `sudo` 运行隔离探针；探针只操作临时根；缺少依赖目录时会用 Maven 生成 `core/harness/target/probe-libs`（构建产物，不进入提交）。
- 自动化隔离验收不启动真实 DSH。Linux 探针用 `MossHarness --file-isolation=required` 启动一个脚本化命令（只写 `id -u` 后退出），验证生产装配选中 `SetprivLauncher`、子进程 UID 与 workspace owner；不验证 JSON-RPC 轮次，也不证明 T5 的子进程环境。T5 的环境形状由 `DshEnvironmentTest` 覆盖；真实 DSH 的 profile 兼容性在本地/预发人工确认。

## 结果

2026-11-30：

- `mvn -B -ntp -f core/pom.xml verify`：domain 14 + harness 110 = **124 个用例**。本机 surefire 中 14 个 PG 用例因 Testcontainers 未识别 Colima socket 而 skipped，其余 110 个全绿；**本机没有 PG 执行证据**。CI 的 PG 门禁会执行这 14 个并要求 `skipped=0`。
- 本机 macOS（非 root）：`PosixWorkspaceFilesTest` 7 个、`DshEnvironmentTest` 4 个、`MossHarnessTest` 6 个、`DshRuntimeFactoryTest` 9 个、`SetprivLauncherTest` 3 个全过；其中 T6 的 chown 失败路径返回“无法建立文件隔离”，T9 的 off 警告被捕获，T4 的 `osUid` 传递/provision 顺序/patch 644 被 recording 测试钉住，required/off 的 launcher 选择被单测钉住。storage.root 符号链接/可写有单测；**祖先可写/属主的拒绝路径没有单独负例**，只在 provision happy path 中执行。
- Linux 隔离探针（Docker `eclipse-temurin:25-jre`，root）：
  `docker run --rm -v "$PWD":/w -w /w eclipse-temurin:25-jre bash scripts/verify-file-isolation.sh`
  同一 storage 连跑两个 JVM，每次输出 `OK: owner/mode/uid/eacces` 与 `OK: harness-required`；负例输出 `OK: fail-closed`、`OK: setpriv-missing`。覆盖 T1/T2/T3/T8 与 T4：探针通过 `MossHarness --file-isolation=required` 的生产装配启动脚本化命令，断言子进程 `id -u` ≥30000、非网关 UID、workspace owner 一致；同一次探针验证 `storages/` 在内全部子目录 mode/owner、两次 provision 逐项不变、跨 Principal 读写 `.dsh-home`/共享 profiles 拒绝、共享 profiles 属于 Principal UID 时拒绝。脚本化命令不是 DSH 协议实现，JSON-RPC 轮次必然失败，不构成真实 DSH 验收。
- T5 的子进程环境形状由 `DshEnvironmentTest` 覆盖；`DshRuntimeFactoryTest`（recording launcher）只验证 `osUid` 传递与 provision 顺序，`SetprivLauncherTest` 只验证命令形状与 UID 校验，都不检查 environment。Linux 探针没有捕获脚本子进程的完整环境。
- T8 的 UID 跨重启稳定性由 `PostgresUidTest` 覆盖；探针验证了 provision 幂等与 owner 不变。
- T7 路径逃逸、T11 `.env` 加载/受保护变量/600 规则由本机单测覆盖并通过；Linux 探针检查 `.env` owner/mode，但没有搜索平台密钥落盘。
- T9 默认 required 在本机无权限时拒绝启动；`off` 路径由 `MossHarnessTest` 通过并捕获到“文件隔离已关闭”警告。
- T10 `check_docs.py` 退出 0；`ArchitectureTest` 通过。
- 未执行：真实 DSH 在私有 DSH_HOME + 只读 profile 链接下的完整一轮、平台密钥是否被 DSH 落盘（需要有效 API key 与 Linux 主机）；列入下节。

## 已知问题

- macOS 本机同 UID 无法证明 UID 隔离；本机结果不能替代 T3/T4/T5/T8 的 Linux 证据。
- **已实测（2026-12-06）**：DSH 0.2.3 每次启动重写 `cordis.yml`，只读 profile 链接会 `EROFS`；改为每 Principal overlay，见 [ADR 0012](../../decisions/0012-principal-profile-overlay-and-home.md)。
- `setpriv` 依赖 util-linux；不含该工具的主机只能显式 `off`，不能宣称隔离。
- 用户 `.env` 可以覆盖模型 key；长度 ≥4 的值会从 DSH stderr 日志中脱敏，更短的值无法安全替换、不保证。Moss 不写平台密钥，DSH 自身是否把注入的 key 落盘尚未用真实 DSH 验证。
- 共享 profile 目录必须对 Principal UID 可读，且 owner 必须是网关或 root；当前 `--dsh-home` 指向网关用户目录，生产需放到可穿越路径或调整权限。
- storage.root 的祖先校验与 Principal 根的真实路径复检缩小了替换窗口，但没有消除“检查后、使用前”的 TOCTOU；彻底消除需要 openat 系列 API，本单元未做。
- storage.root 祖先可写/属主的拒绝路径没有单独负例；Linux 探针在 sticky `/tmp` 与 711 临时根下运行，不会触发该分支。
- 本机 Colima 下 Testcontainers 未识别 Docker socket（Docker CLI 正常），14 个 PG 用例 skipped；本机不宣称 PG 通过，以 CI 门禁为准。
- `session-root.patch.yml` 首次由网关写入 644；第二次及以后的 required 启动中，`chown -R` 会把它改成 Principal UID 属主。该文件只影响本 Principal，网关/root 仍可覆盖。
