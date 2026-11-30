# v6 运行入口与生命周期 · 测试方案

- 状态：已执行（T7c PG 待 CI；T9 未执行）（2026-11-30）
- 需求：[prd.md](prd.md)
- 技术设计：[technical-design.md](technical-design.md)
- 复用边界：[ADR 0006](../../decisions/0006-dsh-reuse-boundary.md)

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 两个 Principal 多轮 | T1 |
| A2 跨 Session 并行 / 同 Session busy | T2 |
| A3 idle 回收 | T3 |
| A4 显式 stop | T4 |
| A5 优雅停机 | T5 |
| A6 health 与日志 | T6 |
| A7 v5 三件遗留 | T7 |
| A8 CLI 回归与全量 | T8 |
| 补充：真实 DSH 生命周期 | T9（人工/预发，不作为 CI 门禁） |

## 用例

### T1 · 一个宿主连续服务两个 Principal

- 前置：`MossServer` + 内存 stores（或 PG）；脚本化 DSH `FakeDshMain` 的 `record` 场景；Principal A/B 各一个 `main` Agent，persona 不同（内置 Provider 目录只有一条模型路由，A/B 用同一 provider/model）；关闭文件隔离以聚焦路由（隔离由 v4 用例覆盖）。
- 步骤：同一 `MossServer` 依次 `enter` A/B，各提交两轮；读取各自 patch 与 reply，读 `health()`。
- 期望：A 的 patch 只含 A 的 persona，B 的只含 B 的；没有跨 Principal 的 patch/reply；四轮 turn 结束后 `health().runtimes()==2`、`inFlightTurns==0`。跨 Principal 的 provider/model 路由由 v5 的 `AgentConfigurationTest.twoPrincipalsKeepTheirOwnDefaults` 覆盖，本用例不重复冒充。
- 证据：`MossServerTest.twoPrincipalsKeepTheirOwnRuntimeAcrossTurns`；provider/model 分离：`AgentConfigurationTest.twoPrincipalsKeepTheirOwnDefaults`。

### T2 · 跨 Session 并行与会话内 busy

- 前置：两个 Session（可同 Principal 不同 Agent，或不同 Principal）；`FakeDshMain` 的 `hang` 场景（回复 `session/prompt` 后保持进程存活、不发终态，直到 stop）与 `recordSlow` 场景（turn/start 后等待 `release-turn` 文件再收口）。
- 步骤（并行与 busy）：
  1. 线程 1 提交 Session A 的 `hang` turn；
  2. 线程 2 提交 Session B 的 `hang` turn，确认两者都未完成且 `health().runtimes()==2`、`inFlightTurns==2`；
  3. 线程 3 在 A 结束前提交 A 的第二个 turn；
  4. stop A/B，两个在途 turn 以 STOPPED 收口。
- 步骤（busy 拒绝不影响首轮）：A/B 各提交一个 `recordSlow` turn，A 的第二个 turn 被 busy 拒绝后释放两个慢 turn，首轮正常完成。
- 期望：A/B 并行；A 的第二个 turn 在 `begin` 处 busy，`TurnGateway` 抛 `TurnExecutionException`，cause 为 `IllegalStateException`；A 的第一个 turn 不被关闭，最终正常完成。
- 证据：`MossServerTest.crossSessionTurnsRunInParallelAndSameSessionIsBusy`（并覆盖 A 的 busy 拒绝）、`MossServerTest.busyRejectionDoesNotCloseTheFirstTurnAndItCompletes`、`SessionKernelRegistryTest.beginFailureKeepsInFlightRuntimeOpen`。

### T3 · idle 回收

- 前置：`SessionKernelRegistry` + `IdleRuntimeReaper`；`FixedClock`；`FakeKernelRuntime` 或 `FakeDshMain` 记录 `shutdown` 与下一次 `initialize`/`resume`；短阈值（如 100ms）或直接调 `tick()`。
- 步骤：
  1. 跑完一轮，推进时钟超过阈值，`tick()`；
  2. 再提交一轮，断言新 Runtime + 同 `sessionId` 的 `session/resume`；
  3. 另一个 Session 的 turn 在途，推进时钟超过阈值，`tick()`；
  4. 断言在途 Runtime 未被关闭。
- 期望：空闲 Runtime 被关闭、map 中移除；下一轮重新启动并 resume；在途 Runtime 不被回收；`desiredGenerations` 不被 idle 回收清掉（若有未生效的模型变更，下一轮仍按 desired 启动）。
- 证据：`IdleRuntimeReaperTest.tickClosesIdleRuntimeAndNextTurnStartsANewOne`、`IdleRuntimeReaperTest.zeroTimeoutDisablesReaping`、`MossServerTest.idleReapThenNextTurnResumes`、`SessionKernelRegistryTest.reapIdleClosesIdleRuntimeAndLeavesNoGenerationResidue`、`SessionKernelRegistryTest.reapIdleDoesNotCloseBusyRuntime`、`SessionKernelRegistryTest.reapIdleKeepsDesiredGenerationAndDropsRuntimeGeneration`。

### T4 · 显式 stop

- 前置：`MossServer` + `FakeDshMain`；一个已完成的 turn；一个 `hang` 在途 turn；Session 未结束。
- 步骤：
  1. 对空闲 Session 调 `stop(context)`；
  2. 对在途 Session 调 `stop(context)`（另一线程）；
  3. 断言 Session 仍 `resumable()`；
  4. 再提交一轮，断言新 `initialize` + 同 `sessionId` 的 `session/resume`；
  5. 重复 stop。
- 期望：空闲 stop 关闭 Runtime；在途 turn 收口为 `TurnResult.Status.STOPPED`（不是 FAILED/INTERRUPTED），Runtime 关闭；Session 未结束；下一轮 resume 成功；重复 stop 为 no-op。
- 证据：`MossServerTest.stopInFlightTurnReturnsStopped`、`MossServerTest.stopIdleKeepsSessionAndResumes`（含重复 stop）、`MossServerTest.endSessionInFlightStopsTurnAndRejectsOldContext`、`MossServerTest.endSessionRejectsOldContextAndStartsNewSession`、`TurnBridgeTest.stopSettlesInFlightTurnAsStoppedAndIgnoresLateEvents`、`SessionKernelRegistryTest.stopSettlesInFlightTurnAsStopped`。

### T5 · 优雅停机

- 前置：`MossServer` + `FakeDshMain` 的 `ackFirst`（close 后仍完成）与 `hang`（挂起）；宽限期可配置；进程级 `MossServe` 冒烟用临时 storage root 与内存 stores。
- 步骤（宿主级，A5 主证据）：
  1. 提交一个在 close 后仍会完成的 turn（`ackFirst`）；
  2. 另一线程 `server.close(2s)`；
  3. 断言 turn 以 FINISHED 完成、`health().runtimes()==0`、之后 `submit`/`enter`/`stop`/`endSession` 都被拒绝；
  4. 另起一个挂起的 turn（`hang`），`server.close(100ms)`，断言 turn 以 FAILED 收口、Runtime 全部关闭、无 DSH 子进程残留。
- 步骤（进程级冒烟）：
  1. 启动 `moss serve`（内存 stores，无渠道）；
  2. 发送 SIGTERM（真实信号，不是 `Process.destroy()`，避免 macOS 提前关管道丢日志）；
  3. 断言退出码按信号约定（0 或 143）、stderr 含 `moss: shutdown requested`/`complete`。logback 的 `server closing`/`server closed` 可能被它自己的 shutdown hook 抢先停掉；这两行不在测试断言范围内，宿主级用例只断言 close 的语义结果。
- 期望：宽限期内完成在途；超时后强制关闭；关闭后不再接受新 turn；进程级信号处理不跳过 hook；宿主级用例记录启动的 fake DSH PID，并在 close 后断言这些 PID 已退出。
- 证据：`MossServerTest.closeWaitsForInFlightTurnWithinGrace`、`MossServerTest.closeAfterGraceForceCloses`（含 fake DSH PID 退出与 close 时延断言）、`SessionKernelRegistryTest.closeHonorsGlobalDeadlineAndForceClosesRemainingRuntimes`、`DshTurnContractTest.shutdownHonorsOneGraceBudgetWhenRuntimeIgnoresShutdown`、`MossServeProcessTest.sigtermStopsServeCleanly`。

### T6 · health 与日志

- 前置：`logback-classic` 是运行时日志后端（`logback.xml` 输出 INFO 到 stderr），测试用 `logback-test.xml` 把根级别降到 WARN，T6 临时打开 INFO 并用 `ListAppender` 捕获；`MossServer` + Session。
- 步骤：
  1. 跑一轮后读 `health()`，确认 `storesOk` 真、`runtimes`/`inFlightTurns` 准确；
  2. 启动一个慢 turn，读 `health().inFlightTurns()==1`；
  3. 捕获 `turn submitted`/`turn finished`/`runtime stopped`/`runtime reaped` 日志；
  4. `closing` 由 T5 的 `closeWaitsForInFlightTurnWithinGrace` 在 `close` 返回后断言为真；不承诺在 `close` 阻塞期间采样。
- 期望：`storesOk`/`runtimes`/`inFlightTurns` 准确；turn 日志含 sessionId/runId/status，Runtime 日志含 sessionId；日志不含 API key 与 workspace 路径。
- 证据：`MossServerTest.healthReflectsInFlightTurnsAndLogsTurnLifecycle`、`MossServerTest.closeWaitsForInFlightTurnWithinGrace`（`closing`）、`MossServeTest.healthLogCarriesStoreRuntimeTurnAndClosingState`、`IdleRuntimeReaperTest.tickLogsReapedSession`。

### T7 · v5 三件遗留

- 前置：v5 代码；Docker 可用的 PostgreSQL 16（T7c）。
- T7a generation 清理：
  - 用 `FakeKernelRuntime` 让 `begin` 抛非 busy 错误，注册表关闭该 Runtime；
  - 第二次 prompt 必须启动新 Runtime 并成功；断言工厂启动次数 2、generation 不残留。
- T7b patch YAML：
  - `DshSessionPatch.render(...)` 后用 SnakeYAML `load`，断言顶层列表、`llm-pi-ai.providers`、`agent-default-model`、`system-prompt` 字段；不只用字符串包含。
- T7c 迁移保留旧行：
  - 用 stores 建 tenant/principal/workspace/agent/session；
  - 关闭数据库，再次 `PostgresDatabase.open`（Flyway 重跑）；
  - 断言该 session 仍在，V1/V2 各只应用一次。
- 期望：三项都通过；T7c 在 CI Docker 环境执行，本机无 Docker 时记未执行。
- 证据：`SessionKernelRegistryTest.fatalBeginFailureLeavesNoGenerationResidue`、`DshSessionPatchTest.renderedPatchIsValidYaml`、`PostgresMigrationTest.existingSessionsSurviveRepeatedMigrate`。

### T8 · CLI 回归与全量

- 前置：v1–v6 现有测试；脚本化 DSH。
- 步骤：
  1. `mvn -B -f core/pom.xml verify`；
  2. 跑 `MossHarness` 现有参数（`--tenant/--account/--prompt/--provider/--model/--dsh-command` 等）一轮；
  3. 检查退出码与 stderr 形状；stdout 只含最终回答（`MossHarness.java` 只有一处 `System.out.println(result.finalText())`，退出码由 `MossHarnessTest` 覆盖；不声称测试捕获了正常路径的 stdout）；
  4. 检查没有新增 HTTP 监听/管理命令（代码里没有 `ServerSocket`，`moss serve` 只阻塞在 shutdown latch）。
- 期望：全绿；`MossHarness` 的 stdout/退出码行为不变（stderr 新增 INFO 生命周期日志）；`moss serve` 不监听端口；`ArchitectureTest` 仍守住 domain/application/adapters 依赖方向。
- 证据：`MossHarnessTest` 9 个、`ArchitectureTest` 5 个、`MossConfigTest` 6 个（时长解析/非法值/未知参数拒绝）、`MossServeProcessTest.sigtermStopsServeCleanly`（serve 进程退出与 stderr 收尾标记；孤儿进程证据在 T5 的宿主级 PID 断言）。

### T9 · 真实 DSH 生命周期（人工/预发）

- 前置：Linux/macOS 上可运行的 DSH `0.2.3-alpha.2`；`XIAOMI_API_KEY`；`moss-poc` profile；临时 storage root。
- 步骤：用 `MossServer` 跑两轮；显式 stop；再跑一轮确认 resume；等 idle 回收后再跑一轮；SIGTERM 优雅停机；检查进程表。
- 期望：两轮历史连续；stop 后下一轮 resume 成功；idle 后重新启动并 resume；SIGTERM 后无 DSH 子进程。只有单模型/单密钥不影响本用例。
- 备注：T9 不进 CI；脚本化 DSH 已覆盖生命周期语义，T9 只补真实进程/持久化证据。

## 环境与数据

- **本机**：JDK 25 + Maven 3.9+；`mvn -B -f core/pom.xml verify`；`FakeDshMain` 的 `record`/`recordSlow` 场景。
- **PG**：Docker 29+ + Testcontainers PostgreSQL 16；T7c 用 `PostgresTestSupport` 共享容器；本机 Docker 不可用时记未执行，以 CI 为准。
- **真实 DSH**：`XIAOMI_API_KEY`、profile `~/.config/moss/dsh-poc/profiles/moss-poc`；T9 单独执行。
- **数据**：租户 `t_default`，Principal A/B，`main@<principal>`；临时 `storage.root`；每个用例结束删除临时目录；PG 容器由 Testcontainers 管理。
- **依赖**：`org.yaml:snakeyaml`（test scope，版本由 Spring Boot BOM 管理）；`ch.qos.logback:logback-classic` 是运行时日志后端，测试用 `logback-test.xml` + `ListAppender`。

## 结果

- 执行日期：2026-11-30；命令 `mvn -B -ntp -f core/pom.xml verify`。
- 本机（全 reactor）：`Tests run: 184, Failures: 0, Errors: 0, Skipped: 18`（18 跳过全部是 Testcontainers PostgreSQL；本机 Docker 不可用），即 166 通过。其中 harness 模块 166 run / 18 skip / 148 通过，domain 14、dsh 适配器 4。
- CI：待推送后以 Docker 可用的 `verify` 作业为准；T7c 在 CI 执行。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 通过 | `MossServerTest.twoPrincipalsKeepTheirOwnRuntimeAcrossTurns`；provider/model 分离：`AgentConfigurationTest.twoPrincipalsKeepTheirOwnDefaults` |
| T2 | 通过 | `MossServerTest.crossSessionTurnsRunInParallelAndSameSessionIsBusy`；`MossServerTest.busyRejectionDoesNotCloseTheFirstTurnAndItCompletes`；`SessionKernelRegistryTest.beginFailureKeepsInFlightRuntimeOpen` |
| T3 | 通过 | `IdleRuntimeReaperTest.tickClosesIdleRuntimeAndNextTurnStartsANewOne`、`zeroTimeoutDisablesReaping`；`MossServerTest.idleReapThenNextTurnResumes`；`SessionKernelRegistryTest.reapIdleClosesIdleRuntimeAndLeavesNoGenerationResidue`、`reapIdleDoesNotCloseBusyRuntime`、`reapIdleKeepsDesiredGenerationAndDropsRuntimeGeneration` |
| T4 | 通过 | `MossServerTest.stopIdleKeepsSessionAndResumes`、`stopInFlightTurnReturnsStopped`、`endSessionInFlightStopsTurnAndRejectsOldContext`、`endSessionRejectsOldContextAndStartsNewSession`；`TurnBridgeTest.stopSettlesInFlightTurnAsStoppedAndIgnoresLateEvents`；`SessionKernelRegistryTest.stopSettlesInFlightTurnAsStopped` |
| T5 | 通过（宿主级 + 进程级） | `MossServerTest.closeWaitsForInFlightTurnWithinGrace`、`closeAfterGraceForceCloses`（含 PID 退出与时延）；`SessionKernelRegistryTest.closeHonorsGlobalDeadlineAndForceClosesRemainingRuntimes`；`DshTurnContractTest.shutdownHonorsOneGraceBudgetWhenRuntimeIgnoresShutdown`；`MossServeProcessTest.sigtermStopsServeCleanly` |
| T6 | 通过 | `MossServerTest.healthReflectsInFlightTurnsAndLogsTurnLifecycle`；`MossServeTest.healthLogCarriesStoreRuntimeTurnAndClosingState`；`IdleRuntimeReaperTest.tickLogsReapedSession` |
| T7 | T7a/T7b 通过；T7c 本机未执行（Docker 不可用） | `SessionKernelRegistryTest.fatalBeginFailureLeavesNoGenerationResidue`；`DshSessionPatchTest.renderedPatchIsValidYaml`；`PostgresMigrationTest.existingSessionsSurviveRepeatedMigrate` |
| T8 | 通过 | `mvn -B -f core/pom.xml verify`；`MossHarnessTest` 9 个；`MossConfigTest` 6 个；`ArchitectureTest` 5 个 |
| T9 | 未执行 | 需要真实 DSH 与 `XIAOMI_API_KEY`；脚本化 DSH 已覆盖生命周期语义 |

## 已知问题

- SDK 没有逐会话关闭/取消，stop 仍是关闭进程；`STOPPED` 是 Moss 的终态语义，DSH 可能把该轮记录为 interrupted，下一轮 resume 修复。
- `TurnService` 会把 `KernelPort.prompt` 的 busy `IllegalStateException` 包装成 `TurnExecutionException`；用例断言 cause，不把包装当成另一种 busy。
- `moss serve` 没有渠道/控制通道；进程级 SIGTERM 由 `MossServeProcessTest.sigtermStopsServeCleanly` 覆盖（外部 `kill -TERM`，不是 `Process.destroy()`，否则 macOS 会提前关闭管道丢掉收尾日志）；在途 turn 的优雅停机由宿主级 T5 覆盖，健康日志由 `MossServeTest` 覆盖。
- 宽限期后强制关闭会打断在途 turn，结果按 FAILED 收口；不承诺“永不丢回答”。
- idle 阈值是部署级全局配置；v6 不按租户/Principal 配置。
- `moss serve` 无 DB 时回退内存，重启丢归属数据；仅用于开发/冒烟。
- `endSession` 与同一 Session 的并发 `submit` 没有跨线程闸门：顺序调用已由 T4 覆盖；渠道应在一轮结束后再 end。
- 接受（medium）：submit 线程在 `factory.start` 里冷启动超过宽限期时，`close` 扫不到尚未入表的 Runtime；`start` 返回后会看到 `closed` 并立即强杀，但若 JVM 已走完 hook，强杀可能来不及。子进程会因 stdin EOF 退出作为兜底；真实 DSH 下的表现由 T9 观察。v6 不引入可取消的启动 API。
- 接受（low）：`MossConfig` 对单横线参数与“缺值后跟下一个 `--`”仍沿用 v5 的宽松解析（单横线词会变成 prompt，serve 下被忽略）。未知 `--*` 已拒绝；显式值可用 `--opt=value`。这是继承行为，不在 v6 扩大改动面。
- 接受（low，uncertain）：若 DSH 先发终态事件、再在 `session/prompt` 应答前崩溃，注册表可能把已完成的 turn 报成提交失败。真实 DSH 的 ack 先于事件的假设未在 T9 验证；脚本化 `crashAfterStart` 仍按失败语义断言。
- `harness` 加了 logback-classic，`MossHarness` 的 stderr 会新增 INFO 生命周期日志；stdout 与退出码不变。
- T9 依赖真实 DSH 与密钥；未执行时只记录脚本化证据，不冒充真实进程通过。
