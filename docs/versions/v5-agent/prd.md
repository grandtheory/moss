# v5 Agent 配置 · 需求

- 状态：已确认（所有者确认，2026-11-30）
- 上级：[架构总览](../../architecture/overview.md)、[代码地图](../../architecture/code-map.md)
- 安全边界：[ADR 0001](../../decisions/0001-security-boundary.md)
- 上一单元：[v4 文件隔离](../v4-isolation/prd.md)

## 用户与场景

Moss 的所有者/运维者要在同一套内核里跑不同的 Agent：一个用 MiMo 做日常助理，一个用更便宜的模型做巡检；一个带“直接高效”的 persona，一个用正式对外口吻。用户在一个长会话里还想像 Claude Code 一样换模型：当前轮继续用完，下一轮换到另一个 provider/model，历史和上下文不丢。

现在 `Agent` 只有 `main@<principal>` 的身份行，模型/provider/persona 全在 `MossHarness` 的全局参数里；换一个 Agent 就要改进程参数，两个 Principal 无法用不同配置同时运行。Provider 也只有小米一条硬编码路由，未来接千问、DeepSeek 时要改 Agent/运行时。Skills 和记忆也没有明确的“谁能配”的边界。

本单元把 Agent 从“身份占位”变成“可配置的执行主体”，把 Provider 抽象成可扩展的通用定义，并让 Session 能在下一轮切换到另一个模型；同时写清 Persona、记忆、skills、工作区指令的配置归属。

## 范围

### 做

1. **通用 ModelProvider 定义**：新增 provider 描述（provider id、显示名、API 协议、baseURL、密钥环境变量名、模型清单、可选 reasoning effort）；本单元只提供 Xiaomi 一个内置实例，不接千问/DeepSeek，也不在自动化测试/CI 中发真实请求（真实 DSH 验证按 A9 人工/预发执行，可记未执行）。新增 provider 只需加描述与目录装配，不改 Agent/运行时代码。
2. **Agent 定义**：每个 Agent 持久化默认 `providerId`、`modelId`、可选 `reasoningEffort`、`personaPrefix`、`personaSuffix`（可为空）。**不新增 `skillsRoots`**：skills 使用 DSH 原生根目录（见下）。
3. **按 Agent 解析默认运行时**：DSH 启动时按该 Agent 的定义生成 patch：provider/model 选择、persona；provider 配置由构建期内置 ModelProvider 目录生成，patch 写全目录并覆盖 profile 中已有的 Xiaomi 描述。
4. **Session 级模型选择**：在会话中切换 provider/model/effort，**当前轮不受影响，下一轮生效**。第一期实现方式：`select` 只记录用户意图并递增 Runtime generation；当前轮继续用旧 Runtime，下一次**能够开始**的 prompt 关闭旧进程，用新的 initialize 路由启动并 `session/resume` 同一 session（在途期间提交的并发 prompt 按 busy 拒绝）。Moss 持久化用户意图并在每次新 Runtime 启动时按它重新 initialize；DSH session 记录只是执行事实，不依赖 DSH 恢复模型选择。选择按 Session 持久化，重启后仍生效。
5. **配置归属矩阵**：明确全局统一配、Agent 级可配、Session/Workspace 用户可配、不可配置四类；本单元只实现 Agent 默认配置、Provider 目录和 Session 模型选择，记忆存储后置。
6. **默认与兼容**：已有 `main` Agent 没有定义时，使用当前全局参数的默认值；`xiaomi` 路径的 v1–v4 CLI、PG、文件隔离和测试行为不变；默认命令下非 `xiaomi` 的 `--provider` 在 K1 fail-closed（已知 breaking change，见依赖）。
7. **应用服务**：提供 AgentDefinition/ProviderCatalog/SessionModel 的应用服务供 harness 和后续运行入口调用；**本单元不新增 CLI 或 HTTP 管理面**，MossHarness 不新增参数；默认命令下 `--provider` 只接受 `xiaomi`（`--dsh-command` 注入不受限）。
8. **校验与隔离**：配置按 `(tenantId, principalId, agentId/sessionId)` 归属；越权读写拒绝；非法 provider/model/effort、超长/控制字符 persona、越界配置在启动前 fail-closed，不落半套配置。
9. **存储**：PostgreSQL 持久化 AgentDefinition 与 Session 模型选择，内存 store 同步实现同一契约；重复执行 Flyway migrate 不重复应用。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| CLI/HTTP/桌面管理面 | 本单元先定内核契约；管理面属于运行入口单元 | K5 |
| 会话中**原地**换模型（不重启进程） | DSH SDK stdio 没有 `selectModel`；插件市场没有可直接用于 Moss SDK 会话的现成插件。原地切换要绑 alpha 插件 API | 有成熟插件或运行入口换成 DSH Host 时 |
| 千问、DeepSeek 等真实 Provider 接入 | 本单元只定义通用 Provider 与小米实例，不发真实请求 | Provider 接入单元 |
| 个人记忆的存储、注入、提取 | DSH 没有内置长期记忆包；先用矩阵定归属，存储另立单元 | 记忆单元 |
| 工具白名单、审批、审计账本 | 属于工具治理 | K3 |
| 空闲回收、显式 stop、lease/fencing | 属于生命周期；本单元只做“换模型时关/重启” | K4 |
| 飞书/其他渠道 | 内核稳定前不做渠道 | 渠道单元 |
| 多 Agent/SubAgent 定义与调度 | 本单元只做每个 Principal 的主 Agent 配置 | 多 Agent 单元 |
| 每 Agent 独立密钥/baseURL | Provider 的 baseURL/密钥属于全局部署配置，Agent 只能选 provider/model | 需要租户自带密钥时 |
| Agent 级 skills 根目录/开关 | DSH 已有原生 roots 与 agent preset；本单元不造第二套 | skills 管理单元 |
| skills 的编写、市场、同步 | 本单元只消费 DSH 原生目录 | skills 管理单元 |
| Runtime 中途热更新 Agent 默认配置 | 一轮运行中换 persona 会破坏可解释性；模型切换是显式的 Session 操作 | 有明确需求时 |
| 按 Agent 选择 DSH profile/bundle | 工具面固定在 K2；本单元共用现有 profile | K2/K3 |
| 最终用户自助改 Agent 默认配置 | 本单元只给应用服务；Session 模型选择可由会话所有者调用 | 管理 UI 单元 |

## 配置归属

| 配置 | 归属 | 谁能改 | 本单元 |
|---|---|---|---|
| Provider 列表、API 协议、baseURL、密钥环境变量名 | 全局（构建期） | 所有者/发版 | 定义 + 小米内置；Agent 不可覆盖 baseURL/密钥 |
| Harness 身份、安全规则、工具使用说明 | 全局 | 不可配 | 保持 DSH 默认；Agent 只能追加 persona，不能 `complete` 掉身份/安全段 |
| DSH profile/bundle、工具清单 | 全局 | 所有者（后续 K2） | 不做 |
| Agent 默认 provider/model/effort | Agent 级 | 所有者/租户管理员 | 实现 |
| Persona prefix/suffix | Agent 级（有界、追加） | 所有者/租户管理员 | 实现 |
| Session 当前模型 | Session 级 | 会话所有者 | 实现；下一轮生效，持久化 |
| skills 根目录 | DSH 原生：project `.dsh/skills`、`.agents/skills`；user `$DSH_HOME/skills`；deployment custom dirs | 项目/用户目录由用户写；共享目录只读 | 不新增字段；v4 私有 `DSH_HOME` 已隔离 |
| 记忆开关/命名空间/保留策略 | Principal 级，Agent 命名空间 | 目标：本人可读可纠正，平台定边界 | 只定矩阵，不落存储 |
| `AGENTS.md` / `CLAUDE.md` 工作区指令 | Workspace/用户 | 终端用户 | DSH 原生加载；本单元不接管 |
| 工具授权/审批策略 | Principal/Agent 级 | 所有者（后续 K3） | 不做 |
| 密钥、Provider 凭据 | 全局/部署 | 运维 | 不进 AgentDefinition |
| Runtime 路径、UID、文件权限 | 全局 | 不可配 | v4 已定 |

记忆的边界（只定义，不实现）：记忆属于 Principal，不跨 Principal；Agent 只能在自己的命名空间内使用；用户可读、可纠正；平台决定存储位置、保留期与注入预算。具体存储/提取在记忆单元落地。

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `core/domain/AgentDefinition.java`、`ModelProvider.java`、`ProviderModel.java`、`ModelSelection.java`（新增） | **是**（domain） | Agent/运行时/后续工具治理 |
| `core/application/port/AgentDefinitionCatalog.java`、`ModelProviderCatalog.java`、`SessionModelSelectionStore.java`、`AgentRuntimeConfig.java`、`AgentRuntimeLookup.java`、`KernelInvalidation.java`（新增） | **是**（application/port） | harness、PG 适配器、未来入口 |
| `core/application/port/KernelRuntime.java`（新增 `isBusy()` 契约） | **是**（共享端口） | 所有 Runtime 实现 |
| `core/application/AgentDefinitionService.java`、`SessionModelService.java`、`SessionAgentRuntimeLookup.java`、`AgentDefaults.java`、`ModelSelectionValidator.java`（新增） | **是**（application） | harness、未来运行入口 |
| `core/application/SessionKernelRegistry.java`（generation/在途保护） | 是（共享行为） | TurnService、模型切换 |
| `core/adapters/dsh/DshRuntime.java`、`DshRuntimeFactory.java`、`DshSessionPatch.java`（新增 patch 生成）、`TurnBridge.java`、`DshKernelRuntime.java`（busy 实现） | 否（适配器契约变化） | Runtime、真实 DSH |
| `core/adapters/postgres/` V2 迁移与 JDBC store | 否 | PG 模式 |
| `core/harness/MossHarness.java`、`StaticModelProviderCatalog.java`、内存 store、装配与测试 | 否 | 开发/运维 |
| `docs/versions/v5-agent/`、`docs/architecture/code-map.md` | 否 | 文档 |
| ADR 0004（Agent/Provider 配置归属与模型切换边界） | **是**（决策） | 后续单元 |

## 验收与指标

| # | 验收标准 | 怎么判定 | 用例 |
|---|---|---|---|
| A1 | 新增一个测试 Provider 描述并让 Agent 选中它，生成的 DSH patch 正确；不改 Agent/运行时代码 | 只加 provider 描述 + Agent 定义，断言 patch 的 provider/model 段 | T1 |
| A2 | Agent 默认配置按 `(tenant, principal, agent)` 持久化并读回；跨租户/跨 Principal 查询拒绝或为空 | 内存与 PG 的 store 契约测试；越权用例 | T2 |
| A3 | 两个 Principal 的 Agent 配不同默认 provider/model/persona，生成的 DSH patch 各自正确、互不串 | 脚本化 DSH 捕获 patch/启动参数；两个 Principal 对比 | T3 |
| A4 | Session 切到另一个合法 provider/model：当前轮不受影响；下一轮用新模型启动并 resume 同一 session；重启/再恢复后选择仍在；非法/未授权模型被拒绝 | 脚本化 DSH 捕获两次 initialize 路由与 resume；重启用例；拒绝用例 | T4 |
| A5 | 没有定义行的既有 `main` Agent 使用默认配置；`xiaomi` 路径的现有参数与 v1–v4 行为不变；默认命令下非 `xiaomi --provider` 启动前拒绝（已知 breaking change）；没有新增 CLI/HTTP 入口 | 回归测试 + 默认值用例 + 拒绝用例 + 入口面检查 | T5 |
| A6 | **生效的** provider/model/effort 非法、超长/控制字符 persona 在启动前失败（未使用的失效 Agent 默认值不阻断合法 Session override）；Agent 不能设置 baseURL/密钥或关闭 Harness 身份；越权 Session 选择被拒绝 | 校验用例，断言未启动 DSH、未写入半套配置 | T6 |
| A7 | 重复 Flyway migrate 不重复应用；内存与 PG 的 AgentDefinition/Session 选择契约一致 | 迁移测试 + 共享契约测试 | T7 |
| A8 | `domain`/`application` 不依赖 DSH patch/ProcessBuilder；模型切换通过端口，不在应用层做路由 | `mvn verify` + ArchUnit + 端口用例 | T8 |
| A9 | 真实 DSH 下，默认模型和切换后模型各跑通一轮；重启/恢复后仍是切换后的模型（有 key 时人工证据；无 key 或只有单模型时记为未执行/部分） | 预发/本机真实一轮记录 | T9 |

## 依赖与前置

- DSH `0.2.3-alpha.2` 已支持 `system-prompt.personaPrefix`、`agent-default-model`、`llm-pi-ai.providers` 三处 patch（本机 `moss-poc` profile 已核实）。
- K1 的 harness 只装配内置 `xiaomi` Provider；默认命令下 `--provider` 非 `xiaomi` 时启动前拒绝，避免把其它 provider 的密钥发往小米端点；`--dsh-command` 注入不受此限。v2 文档里的 `sdk`/`deepseek-official` 默认命令组合需要后续 Provider 接入单元支持。
- DSH 的 SDK stdio profile **没有** `selectModel`/`/model` 方法；`/model` 在 SDK 里是普通 prompt。Web/Desktop 有 `session.selectModel`，但 Moss 当前不走那条 Host。
- 插件市场调研（2026-11-30）：`dsh-plugin-model-dispatch`、`dsh-model-router` 是 Web/Desktop UI 插件；`dsh-rpc-agent` 是第三方 loopback HTTP 桥，能转发 `selectModel`，但会自建会话/入口，不能直接接管 Moss 的 SDK 会话。没有可直接用于 Moss SDK 的现成插件。
- 因此第一期模型切换用 **下一次能开始的 prompt 关闭旧 Runtime → 新 initialize + `session/resume`**（在途期间提交的并发 prompt 按 busy 拒绝）；Moss 持久化“用户想要的 Session 选择”，每次新 Runtime 启动都按它 initialize；DSH session 记录是执行事实。
- DSH 没有内置长期记忆包；本单元只定义记忆归属，不实现存储。
- v3 PG 与内存 stores 已就绪；v4 私有 `DSH_HOME` 与每 Principal 目录已就绪。
- Agent 配置不携带密钥；Provider 凭据仍来自进程环境/部署配置。
- 本单元不做渠道和管理入口；配置由应用服务提供，测试用 harness 装配与 store 夹具验证。
