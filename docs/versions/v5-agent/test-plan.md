# v5 Agent 配置 · 测试方案

- 状态：已执行（T2 PG、T7 待 CI；T9 未执行）（2026-11-30）
- 需求：[prd.md](prd.md)
- 技术设计：[technical-design.md](technical-design.md)

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 Provider 抽象 | T1 |
| A2 AgentDefinition 持久化与隔离 | T2 |
| A3 两个 Principal 的默认配置 | T3 |
| A4 Session 换模型 | T4 |
| A5 默认兼容与无新入口 | T5 |
| A6 校验与越权 | T6 |
| A7 PG 迁移与内存/PG 契约 | T7 |
| A8 架构边界 | T8 |
| A9 真实 DSH | T9 |

## 用例

### T1 · 新增 Provider 描述即可选中

- 前置：测试 `ModelProviderCatalog` 含 Xiaomi 与一个测试 Provider（如 `test-provider`，`api=openai-completions`，一个模型）。
- 步骤：构造选中 `test-provider` 的 `AgentDefinition`；调用 `DshSessionPatch.render`；再用 `DshRuntimeFactory` 启动一次（脚本化 DSH 或 recording launcher）。
- 期望：patch 的 `llm-pi-ai.providers` 含两个 provider；`agent-default-model` 为测试 provider/model；未改 `AgentDefinition`/`SessionKernelRegistry`/`DshRuntime` 的代码分支。

### T2 · AgentDefinition 存储契约与越权

- 前置：内存与 PG 两套 `AgentDefinitionCatalog`；两个租户/两个 Principal 的 Agent。
- 步骤：保存、读回、覆盖更新；用错误 tenant/principal 查询；用不存在的 agent 保存。
- 期望：读回字段一致；跨租户/跨 Principal 查询为空；不存在的 agent 保存失败（PG FK / 内存拒绝）；无半套写入。

### T3 · 两个 Principal 的默认配置互不串

- 前置：Principal A/B 各一个 `main` Agent；A 默认 Xiaomi/mimo，persona “直接”；B 默认测试 provider/model，persona “正式”；同一 `DshRuntimeFactory`，脚本化 DSH。
- 步骤：分别启动 A/B 的会话，读取两次 patch 与 initialize 参数。
- 期望：两次 `agent-default-model`、`system-prompt`、provider 选择各自正确；A 的 persona/model 不出现在 B 的 patch。文件隔离由 v4 既有测试（`PosixWorkspaceFilesTest`/CI 探针）覆盖，本用例关闭隔离以聚焦路由。

### T4 · Session 换模型（重启 + resume）

- 前置：A 的会话已用模型 A 跑完一轮；脚本化 DSH 记录每次 `initialize` 的 provider/model/reasoningEffort 与 `session/resume` 的 sessionId；`SessionModelService`、`SessionKernelRegistry`、`DshRuntimeFactory` 已装配。
- 步骤：
  1. 第一轮用默认模型 A；
  2. 调用 `SessionModelService.select(context, B)`；
  3. 第二轮再 prompt；
  4. 用同一 PG/内存 stores 新建一套装配，检查选择仍在并再跑一轮；
  5. 用不可用 model / 不存在的 provider / 非法 effort 调用 select。
- 期望：第一轮 initialize=A；select 返回 B 且不关闭在途 Runtime；第二轮 initialize=B 且 `session/resume` 同一 session；重启后的下一轮仍为 B；非法选择抛错且不改变已存选择。
- 补充（阻塞）：用 `recordSlow` 场景模拟“select 发生在第一轮运行中”——断言第一轮仍以 A 完成、select 不关闭在途 Runtime、第二条并发 prompt 按 busy 失败、下一轮才以 B 启动并 resume 同一 session。

### T5 · 默认与兼容

- 前置：已有 v1–v4 测试与 CLI；没有 `agent_definitions` 行的 `main` Agent。
- 步骤：跑 `mvn -B -f core/pom.xml verify`；用 `MossHarness` 现有参数（含 `--provider/--model` 与 `record` 场景）跑一轮脚本化 DSH，读 initialize 记录与 patch；检查 `MossHarness` 参数列表没有新增管理命令。
- 期望：全量测试通过；没有定义行时使用 `--provider/--model` 默认值、空 persona；`xiaomi` 路径的 CLI 退出码与输出不变；默认命令下非 `xiaomi --provider` 启动前拒绝（已知 breaking change）；没有新增 CLI/HTTP 入口。

### T6 · 校验与越权

- 前置：合法 Agent/Session；测试 Provider 目录。
- 步骤：分别提交空/未知 provider、未知 model、非法 effort、33 KiB persona、含 NUL 的 persona、跨租户 AgentDefinition、跨 Principal Session 选择。
- 期望：每个用例在 Runtime 启动前失败；recording launcher 启动次数为 0；已存配置不被部分覆盖；错误信息指出字段。失效的 Agent 默认值只在它是生效选择时失败；存在合法 Session override 时不阻断启动。

### T7 · PG 迁移与内存/PG 契约

- 前置：Docker 可用的 PostgreSQL 16；V1 已迁移。
- 步骤：执行 V2；在同一库上重复跑 Flyway migrate；写入/读回 AgentDefinition 与 Session 选择；跑同一套 store 契约（内存 vs PG）。
- 期望：重复 migrate 不重复应用；FK/长度约束生效；内存与 PG 行为一致（非法写入都抛 RuntimeException）。V2 只新增表、不改写 `sessions`；“旧 sessions 行不被破坏”由 V1 回归与 additive 迁移性质覆盖，不另造前置数据。

### T8 · 架构边界

- 前置：仓库根。
- 步骤：`mvn -B -f core/pom.xml verify`；检查 `ArchitectureTest`。
- 期望：`domain` 不依赖 DSH/JDBC；`application` 不依赖 patch/ProcessBuilder；端口在 application，实现在 adapters；测试全绿。

### T9 · 真实 DSH（人工/预发）

- 前置：Linux/macOS 上可运行的 DSH `0.2.3-alpha.2`、至少两个可用模型/密钥（或同一 provider 两个模型）；`moss-poc` profile。
- 步骤：用 Agent 默认模型 A 跑一轮；调用 select 到 B；再跑一轮；重启进程后再跑一轮；检查回答与 DSH session 记录。
- 期望：第一轮 A、第二轮 B、重启后 B；`session/resume` 保留历史；若只有单模型/单密钥，记录为“部分/未执行”，不冒充通过。

## 环境与数据

- **本机**：JDK 25 + Maven 3.9+；`mvn -B -f core/pom.xml verify`；脚本化 DSH `FakeDshMain`（新增记录 initialize/resume 的场景）。
- **PG**：Docker 29+ + Testcontainers PostgreSQL 16；T7 用 `PostgresTestSupport` 共享容器；本机 Docker 不可用时记未执行，以 CI 为准。
- **真实 DSH**：需要 `XIAOMI_API_KEY`、profile `~/.config/moss/dsh-poc/profiles/moss-poc`、可用的第二模型/密钥；T9 单独执行，不并入 CI。
- **数据**：租户 `t_default`，Principal A/B，`main@<principal>`，临时 `storage.root`；每个用例结束删除临时目录/容器。
- **清理**：不写 `target/` 以外的仓库文件；PG 容器由 Testcontainers 管理。

## 结果

- 执行日期：2026-11-30；命令 `mvn -B -ntp -f core/pom.xml verify`（本机另跑过 `test`，两者结果一致）。
- 本机：`Tests run: 150, Failures: 0, Errors: 0, Skipped: 17`（17 跳过全部是 Testcontainers PostgreSQL；本机 Docker 不可用），即 133 通过。
- CI：`verify` 作业（ubuntu-latest，Docker 可用）执行 PG 用例，并有 `Assert PostgreSQL tests executed` 步骤断言 PG 类已执行且 `skipped=0`；合并以 CI 为准。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 通过 | `DshSessionPatchTest` 3 个；`AgentConfigurationTest.selectedProviderFromCatalogReachesPatchAndInitialize` |
| T2 | 内存通过；PG 待 CI | `StoreContractTest.agentDefinitionRoundTripAndScopedLookup`（`MemoryStoreContractTest` 继承执行）；`PostgresStoreContractTest` 跑同一契约 |
| T3 | 通过 | `AgentConfigurationTest.twoPrincipalsKeepTheirOwnDefaults` |
| T4 | 通过（脚本化 DSH） | `AgentConfigurationTest.sessionSwitchRestartsResumesAndSurvivesReopen`、`selectingDuringInFlightTurnDoesNotInterruptIt`、`reselectingSameModelStillForcesRestart`、`invalidStoredSelectionCanBeRepaired`、`invalidAgentDefaultDoesNotBlockValidSessionOverride`、`invalidSelectionsFailWithoutStartingOrOverwriting`；`SessionKernelRegistryTest.busyKeptRuntimeNeverAdvancesGeneration` |
| T5 | 通过 | `AgentConfigurationTest.defaultsApplyWhenNoDefinitionExists`；`MossHarnessTest.cliProviderAndModelBecomeAgentDefaults`、`commandOverrideStillAllowsAnyProvider`、`nonXiaomiProviderFailsClosedBeforeLaunching` 等 9 个 |
| T6 | 通过 | `AgentConfigurationTest.validationAndOwnershipFailBeforeLaunching`、`invalidSelectionsFailWithoutStartingOrOverwriting`、`invalidStoredSelectionFailsBeforeLaunching`、`unknownStoredProviderFailsBeforeLaunching`、`invalidAgentDefaultWithoutOverrideFailsBeforeLaunching` |
| T7 | 本机未执行（Docker 不可用）；待 CI | `PostgresMigrationTest` 4 个、`PostgresStoreContractTest` 7 个 |
| T8 | 通过 | `ArchitectureTest` 5 个（含 application 不得依赖 ProcessBuilder/Process） |
| T9 | 未执行 | 需要真实 DSH 与第二个可用模型/密钥；脚本化覆盖只证明路由与 resume，不冒充真实模型回答变化 |

补充：

- T4 用 `FakeDshMain` 的 `record` 场景记录每次 `initialize` 的 provider/model/effort 与 `session/resume` 的 sessionId；断言第一轮 A、select 后第二轮 B、重新装配后仍 B，三次 initialize 对应三次 resume 同一 session。
- T4 的 `recordSlow` 场景在 turn/start 后等待 `release-turn` 文件，验证 select 发生在第一轮运行中时：第一轮仍以 A 完成、第二条并发 prompt 按 busy 失败、下一轮才以 B 重启并 resume。
- `SessionKernelRegistryTest.busyKeptRuntimeNeverAdvancesGeneration` 覆盖 `isBusy` 为真但 begin 前旧轮次已结束的窄窗口：本轮可能用旧模型跑完，但 generation 不推进，下一次 prompt 必定重启。
- T6 的“Agent 不能关闭 Harness 身份”由 `DshSessionPatchTest` 断言 patch 不含 `includeHarnessIdentity`/`complete:`，且 apiKeyEnv 只来自全局 Provider。

## 已知问题

- DSH SDK stdio 没有 `selectModel`/`/model`；K1 用重启+resume，换模型有一次进程重启延迟。
- 插件市场没有可直接接管 Moss SDK 会话的原地切换插件；`dsh-rpc-agent` 是自带 HTTP 入口的第三方桥，本期不引入。
- Provider 目录 K1 是构建期内置只读目录；新增 Provider 需要发版，不是运行时管理面。默认命令下 `MossHarness --provider` 非 `xiaomi` 时启动前拒绝（已知 breaking change）；`--dsh-command` 注入保持任意 provider，但 provider id 仍须符合 `[a-z][a-z0-9_-]*`（`ModelProvider` 校验）。
- 没有 Session override 时，失效的 Agent 默认模型会让该 Session 启动失败；需用 `AgentDefinitionService.update` 修复默认值。存在合法 Session override 时不受影响，启动按 override 路由。
- Agent 默认配置更新不主动重启已运行 Runtime；只影响之后启动的 Runtime；显式 Session 选择（即使与当前值相同）会强制下一次重启。
- patch 仍是每 Principal 一份（`sessions_one_open` 保证每个 scope 只有一个 open session）；多 Agent/多会话并发前要改成 per-session 路径。
- T9 需要第二个可用模型/密钥；只有单模型时只能验证“重启后仍选同一路由”，不能证明跨模型回答变化。
