# moss · 开发规范

> **每条声明自带「怎么验」**。方法在 `code-dev-sop` skill 里，这里只写这个项目的值与命令。
> 改这个文件等于改「什么叫合格」——只有所有者能定；改完同步改 [`audit.md`](audit.md)。

## 声明

| # | 声明 | 值 | 怎么验 | 人/机 |
|---|---|---|---|---|
| 1 | 交付单元 | 全流程改动（新增能力、改对外契约、改架构）建 `docs/versions/vN-主题/`：`prd.md` / `technical-design.md` / `test-plan.md`；5→6 类改动（修 bug、调内部结构）不建版本目录，PR 描述即记录 | 全流程改动：三份文档齐；小改动：PR 有「改了什么 / 证据 / 没做什么 / 已知问题」 | 人 |
| 2 | 文档位置 | 架构 `docs/architecture/overview.md` 与 `code-map.md`；决策 `docs/decisions/NNNN-*.md`；交付单元 `docs/versions/`；仓库策略 `docs/repository-policy.md` | `python3 scripts/check_docs.py` 退出 0（只验相对链接） | 机 |
| 3 | 验证命令 | 见下面「命令表」 | 每条在仓库根跑得起来 | 机 |
| 4 | 环境 | JDK 25 + Maven 3.9+（以 `core/pom.xml` 与 CI 为准）；真实 DSH 需 `npx`、API key，且 profile 位于共享安装目录的 `profiles/<name>`（子进程 `DSH_HOME` 是每 Principal 私有目录），首次安装约 1.4G，需预热或复用缓存；CI 用脚本化假进程；v3 起 PG 用例需 Docker 29+ 与 Testcontainers（PostgreSQL 16，已验证；17 未验证），本机没有 Docker 时 PG 用例记为未执行，不冒充通过；v4 文件隔离验收需 Linux + root + util-linux `setpriv`，本机 macOS 同 UID 只跑 `--file-isolation=off`，不能当验收 | `java -version`、`mvn -v`、`docker info`；真实一轮另跑 `npx --version`、`test -d "$DSH_HOME/profiles/<name>"`、`test -n "$XIAOMI_API_KEY"`；PG 用例 `mvn verify` 时容器起得来；隔离先跑 `mvn -B -q -f core/pom.xml -pl harness -am package dependency:copy-dependencies -DoutputDirectory=target/probe-libs -DskipTests` 生成 class 与依赖，再跑 `sudo env "PATH=$PATH" bash scripts/verify-file-isolation.sh` | 机 |
| 5 | 编号 | ADR 四位递增（`docs/decisions/`）；Flyway `V{N}` 已引入（`core/adapters/postgres/src/main/resources/db/migration/`，v3 起为 `V1__init.sql`）；**定号前**跑 `python3 scripts/next_number.py`，`--claim NNNN` 返回 1 = 已被占用、2 = 编号格式错误（只认四位数字）；扫描含所有本地/远端分支，但其他 worktree 未提交文件、未 fetch 的分支与浅克隆看不到 | 脚本可运行、返回值符合预期 | 机 |
| 6 | 交付边界 | 开发到「CI 绿的 PR」为止；合并、打 tag、发布由所有者；部署清单、环境配置与密钥在私有仓 | PR 绿 + 关卡清单齐 | 人 |

### 命令表（第 3 条）

| 验什么 | 命令 | 在哪个目录 |
|---|---|---|
| 相对链接 | `python3 scripts/check_docs.py` | 仓库根 |
| 构建、测试、架构约束 | `mvn -B -f core/pom.xml verify` | 仓库根 |
| ADR 编号 | `python3 scripts/next_number.py` | 仓库根 |

## 补充约定

### 并行

- **一个交付单元 = 一个工作区 = 一条分支 = 一个 PR。** 不在同一个工作区里切分支。
- 删工作区之前问所有者，只用 `git worktree remove`，不用 `rm -rf`。
- 共享面：`core/domain` 与 `core/application/port` 是两个共享面。同一时刻只有一条分支能改端口签名；新增端口先有技术设计或 ADR。

### 代码边界

- `core` 是唯一内核；agents、channels 依赖 core 的端口，不 fork core。
- 依赖方向由 `ArchitectureTest` 守；改端口要同步架构测试。
- 新增代码前先回答 `docs/architecture/code-map.md` §7 的五个问题。

### 安全

- 公开仓不含密钥；`.env`、`.env.*`、凭据一律不入库（`.env.example` 除外）。
- 文件隔离靠每 Principal UID + POSIX 权限；Tool Guard 负责策略、审批、审计，**不负责文件系统**（[ADR 0001](../docs/decisions/0001-security-boundary.md)）。

### 文档

- 同一事实只有一个家；实现时发现文档不对，改文档。
- 版本目录只放该交付单元的三份文档；跨交付单元的待办写进下一次交付单元的 `prd.md`。
- 生成物是重出的，不是手改的。

### 发布

- 发布流程见 [`release.md`](release.md)；开发分支不决定发布。
