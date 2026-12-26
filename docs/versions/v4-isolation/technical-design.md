# v4 文件隔离 · 技术设计

- 状态：已确认并实现（2026-11-30）
- 需求：[prd.md](prd.md)
- 安全决策：[ADR 0001](../../decisions/0001-security-boundary.md)；launcher 决策：[ADR 0003](../../decisions/0003-runtime-uid-launcher.md)

## 架构

```text
MossHarness
  ├─ TenancyService.enter → Principal(os_uid) / Workspace(relative_path)
  ├─ DshRuntimeFactory.start(sessionId)
  │    ├─ SessionRuntimeLocator → RuntimeLocation（含 osUid、私有 home/dshHome）
  │    ├─ WorkspaceFiles.provision(location)      ← adapters/filesystem
  │    │    ├─ 711 principals/（2026-12-13 hotfix 后为 0755，见 v12 technical-design）；700 Principal 子树
  │    │    ├─ chown -R -h os_uid:os_uid
  │    │    └─ profile overlay（共享只读条目 + 可写 cordis.yml/cordis.patch.yml 与基线）
  │    ├─ writeSessionPatch(location)
  │    └─ DshProcessLauncher.start(..., osUid)    ← setpriv 或显式同 UID
  └─ DshRuntime(process)
```

- `application` 只新增 `WorkspaceFiles` 端口，不知道 `setpriv`、POSIX 命令或 DSH 安装目录。
- `adapters/filesystem` 实现 provision；`adapters/dsh` 只负责启动身份、私有环境和 JSON-RPC。
- `harness` 是唯一装配点：选择 `REQUIRED`/`OFF`、注入 `WorkspaceFiles` 与 launcher。
- 文件层与 Tool Guard 的分工见 ADR 0001；本设计不重复。

## 数据模型

不新增表、不改 schema：

- `principals.os_uid` 是 owner UID 的唯一来源；v3 已保证唯一、跨重启稳定、从 30000 起。
- UID 与 GID 采用同一个数值（`uid_A:uid_A`）；不要求预先创建 `/etc/passwd` 条目，`chown`/`setpriv` 都接受数字 ID。
- 目录布局：`<storage.root>/tenants/<t>/principals/<p>/` 下 `workspace/`、`sessions/`、`storages/`、`tmp/`、`.dsh-home/`、`home/`。
- `sessions` 下的 DSH JSONL 与 `storages/` 一并 chown；不把正文搬到 PG（v3 边界不变）。

## 接口

### `application/port/RuntimeLocationLookup.RuntimeLocation`

增加字段（保持记录不可变）：

```java
int osUid,              // > 0
Path principalRoot,     // 700，owner osUid
Path homeRoot,          // 700，私有缓存/XDG/agents 根（HOME 指向 workspace，见 ADR 0012）
Path dshHome            // 700，私有 DSH_HOME
```

构造器校验路径绝对、各目录直接位于 `principalRoot` 之下，且 `osUid > 0`；`storage.root` 越界由 `SessionRuntimeLocator` 与 `PosixWorkspaceFiles` 校验。

### `application/port/WorkspaceFiles`

```java
void provision(RuntimeLocation location);
```

- 实现：`adapters/filesystem/PosixWorkspaceFiles(Path storageRoot, Path sharedDshHome, boolean enforceOwnership)`
  - 先校验 `storage.root`：不能是符号链接、owner 必须是网关 UID 或 root、group/other 不可写；从根到 `storage.root` 的每个祖先也必须属于网关/root，且 group/other 可写时必须带 sticky；`enforceOwnership` 时把 `storage.root` 置 711（2026-12-13 hotfix 后为 0755），防止预创建/替换攻击；
  - 创建/修正 `principals/` 711（2026-12-13 hotfix 后为 0755），Principal 根及全部子树 700；创建完成后、chown 前用 `toRealPath()` 复检 Principal 根仍落在 `storage.root` 实路径下；
  - `chown -R -h <uid>:<uid> <principalRoot>`，失败抛 `IllegalStateException`，不启动 Runtime；
  - 重复调用幂等；v3 遗留 owner/mode 在同一路径上被修正；
  - `.dsh-home/profiles/<name>` 是每 Principal 的 overlay：可写 `cordis.yml`、`cordis.patch.yml`（含基线）与 `.plugin-manager/`，其余条目符号链接到 `<sharedDshHome>/profiles/<name>`（后续修订见 [ADR 0012](../../decisions/0012-principal-profile-overlay-and-home.md)）；共享目录必须是普通目录、owner 为网关或 root、group/other 不可写；`npm-cache` 放在私有 `.dsh-home`，不再共享可写缓存；
  - 拒绝路径组件中的符号链接逃逸与 `..`。
  - 祖先校验与实路径复检缩小但不能消除检查与使用之间的 TOCTOU；彻底消除需要 openat 系列 API，本单元不做。
- `OFF` 模式：仍创建 700 目录，但 owner 为当前进程 UID，跳过 chown；由 CLI 打印警告，不宣称隔离。

### `adapters/dsh/DshProcessLauncher`

```java
Process start(List<String> command, Path cwd,
              Map<String, String> environment, int osUid) throws IOException;
```

- `SetprivLauncher`（默认）：`setpriv --reuid=<uid> --regid=<uid> --clear-groups -- <command...>`；`setpriv` 不存在、退出非 0、uid 无效都启动失败。
- `SameUserLauncher`：只在 `--file-isolation=off` 使用；保持当前 UID；`WARN 文件隔离已关闭` 由 CLI（`MossHarness`）打印。
- 不通过 shell 拼接路径；`ProcessBuilder` 参数逐项传入。

### `adapters/dsh/DshRuntimeFactory`

构造器改为：

```java
DshRuntimeFactory(DshSettings settings, RuntimeLocationLookup locations,
                  WorkspaceFiles workspaceFiles, DshProcessLauncher launcher)
```

`start(sessionId)` 顺序固定：locate → provision → write patch → launcher.start。任何一步失败都不留下“已启动但未隔离”的 Runtime。patch 首次由网关以 644 写入；后续 required 启动的 `chown -R` 会把它的 owner 改为 Principal UID，只影响本 Principal，网关/root 仍可覆盖。

`DshRuntime.start` 改为接收已创建的 `Process`；环境改为：

```text
HOME=<principalRoot>/workspace          # `~` = 自己的 workspace（ADR 0012）
TMPDIR=<principalRoot>/tmp
DSH_HOME=<principalRoot>/.dsh-home
npm_config_cache=<principalRoot>/.dsh-home/npm-cache
XDG_CONFIG_HOME=<principalRoot>/home/.config
XDG_CACHE_HOME=<principalRoot>/home/.cache
XDG_DATA_HOME=<principalRoot>/home/.local/share
XDG_STATE_HOME=<principalRoot>/home/.local/state
DSH_AGENTS_HOME=<principalRoot>/home/.agents
MOSS_WORKSPACE_PATH=<principalRoot>/workspace
```

API key 仍按 `DshSettings.resolvedApiKeyEnvName()` 注入；不继承网关的其他可写目录。

### 用户 `.env`

- 路径：`<workspaceRoot>/.env`；文件不存在则跳过；provision 负责把 owner 修正为 `os_uid`、mode 修正为 `600`；运行时读取前再校验 mode=600，不是 600 则启动失败。
- 格式：只接受 `KEY=VALUE` 与 `#` 注释；不做 shell 展开、不执行命令；总文件上限 64 KiB；非法 key/行 fail-closed。
- 优先级：继承环境 → 平台注入（含 API key）→ `.env` → 受保护变量回写。这样用户可以用自己的 key 覆盖平台 key。
- 受保护变量（`.env` 不可覆盖）：`HOME`、`XDG_CONFIG_HOME`、`XDG_CACHE_HOME`、`XDG_DATA_HOME`、`XDG_STATE_HOME`、`DSH_AGENTS_HOME`、`MOSS_WORKSPACE_PATH`、`TMPDIR`、`DSH_HOME`、`npm_config_cache`、`PATH`、`LD_PRELOAD`、`LD_LIBRARY_PATH`、`NODE_OPTIONS`。
- `.env` 中长度 ≥4 的值不写入 DEBUG 日志（更短的值无法安全替换，不保证）；平台密钥不写入 workspace/DSH_HOME。`PosixWorkspaceFiles.provision` 在文件已存在时只修正 owner/mode，不创建默认内容。

### CLI

- 新增 `--file-isolation=required|off`，默认 `required`。
- `required` 下若当前进程不是 root / 无法 `chown` / `setpriv` 无法启动 / Principal UID 与网关 UID 相同：启动失败；`chown` 与 setpriv 启动失败的路径会带“无法建立文件隔离”。`setpriv` 目标 UID 不可切换或参数错误导致子进程立即非零退出时，表现为启动失败（RPC 连接关闭/写入失败），不承诺固定文案。
- `off` 下打印一次性警告；内存/无数据库模式仍可运行。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | `RuntimeLocation` 扩展、`WorkspaceFiles` 端口、`PosixWorkspaceFiles`、目录/mode/chown/幂等/旧目录修正 | A1、A5、A6、A7 |
| 2 | `DshProcessLauncher`、`setpriv`、私有 HOME/TMPDIR/DSH_HOME、profile overlay、用户 `.env` 加载与受保护变量 | A3、A4、A10 |
| 3 | CLI 开关、默认 fail-closed、警告、装配与回归 | A8、A9 |
| 4 | Linux/CI 隔离验收脚本与证据 | A2、A3、A5 |

每期结束都能构建；第 1 期起 macOS 本机只跑 OFF 与路径单测，隔离结论由 Linux/CI 给出。

## 开放问题

1. **Q1（已解决）**：`profiles` 用只读符号链接复用共享安装，是否会被 DSH 写入？**已实测（2026-12-06）：DSH 0.2.3 每次启动重写 `cordis.yml`，只读符号链接会 `EROFS`；改为每 Principal overlay，见 [ADR 0012](../../decisions/0012-principal-profile-overlay-and-home.md)。**
2. **Q2**：GID 直接用 `os_uid` 数值是否足够？当前倾向：足够；不创建 OS 用户/组，`chown`/`setpriv` 都用数字 ID；若 NAS 要求真实 group，再在部署单元补映射。
3. **Q3**：`OFF` 模式是否需要把目录 owner 保持为当前进程 UID？当前倾向：是；否则本地开发无法读写，且 OFF 本来就不承诺隔离。
4. **Q4**：CI 用 `sudo -E mvn -Dtest=...` 跑 root 验收，还是用独立 shell 探针？当前倾向：独立 shell 探针调用测试代码，避免 root 污染 Maven `target/`。
