# v40 模型 Provider 切换 · 测试方案

> 状态：测试方案已定稿（2026-12-24，第 4 关；所有者确认）。
>
> 第 6 关循环审计修订（2026-12-24）：补齐自动化覆盖与映射、明确 T17 门禁与 T18 证据口径（T18 已于 2026-12-25 本地真实 Host 走查通过，见 evidence）。
>
> 2026-12-25：预发固定 preview 实例复核通过（提交 `6afdb2b`，Staging Build `51628594661` / Deploy `51628827728`，见 [staging evidence](evidence/staging-walkthrough-2026-12-25.txt)）。
>
> 关联：[`prd.md`](prd.md) · [`interface.md`](interface.md) · [`technical-design.md`](technical-design.md)

## 验收映射

| 验收 | 用例 |
|---|---|
| A1 | T5、T9、T10、T18 |
| A2 | T6、T18 |
| A3 | T6、T18 |
| A4 | T1、T4、T6、T18 |
| A5 | T1、T3、T6、T18 |
| A6 | T1、T2 |
| A7 | T4、T18 |
| A8 | T4、T16、T18 |
| A9 | T15、T16、T18 |
| A10 | T7、T14、T18 |
| A11 | T13、T14 |
| A12 | T10、T11、T15 |
| A13 | T7、T8、T18 |
| A14 | T1、T3 |
| A15 | T10 |

> T17 是必跑门禁（文档检查 + Java verify + Web 测试 + 工作树检查），不对应单项验收；T18 是真实 Host/网关证据，若环境不可用则记「未执行」，对应 A1/A2/A3/A4/A5/A7/A8/A9/A10/A13 的「真实网关/界面」部分不能仅凭 mock 单测签收。

## 用例

### T1 · 峰谷判定表

- 前置：调用 `web/src/moss-model-router.mjs` 导出的 `isDeepSeekPeak(instant)` / `resolveAutoTarget(instant)`；使用固定 `Instant` 与固定日期，不依赖当前时间。
- 步骤：对周一至周五（2026-12-21..25）分别遍历 08:59、09:00、11:59、12:00、13:59、14:00、17:59、18:00、18:01；周六/周日同点各一组；`CN_HOLIDAYS` 中若干工作日（含 2027 端午/中秋）同点一组；分别断言 `isDeepSeekPeak` 与 `resolveAutoTarget` 返回的目标 provider/model。
- 期望：工作日 `[09:00,12:00)`、`[14:00,18:00)` 为高峰 → `xiaomi/mimo-v2.6-flash`；`08:59`/`12:00`/`13:59`/`18:00`/`18:01` 及周末、节假日为非高峰 → `deepseek/deepseek-flash`。

### T2 · 时区独立

- 前置：同一组固定 `Instant`；分别以 `TZ=UTC`、`TZ=America/Los_Angeles`、`TZ=Asia/Shanghai` 运行 Node 进程（或临时覆盖进程时区后加载模块）。
- 步骤：对同一 `Instant` 调用 `resolveAutoTarget`，比较三次结果。
- 期望：三次目标完全一致，证明按 `Asia/Shanghai` 解析而非进程本地时区。

### T3 · 节假日表与未知日期

- 前置：`CN_HOLIDAYS` 为 `web/src/moss-model-router.mjs` 单一常量（写死 2026、2027，不动态维护）。
- 步骤：取表内一个工作日的 10:00 与 15:00；取表外普通工作日 10:00；取周末但不在表内的日期 10:00；取表外日期但落在 12:30。
- 期望：表内工作日任意时段 → 非高峰；表外工作日窗口内 → 高峰；表外周末 → 非高峰；表外工作日窗口外 → 非高峰；日期键严格 `YYYY-MM-DD`（北京时间日期）。

### T4 · 每轮冻结与切换时机

- 前置：加载 `apply(ctx)`，构造记录 `session/event` 与适配器调用的假 `ctx`（`llm.registerAdapter`、`llm.prepareCall`、`on`）；使用 `t.mock.timers` 可注入时钟。
- 步骤：模拟同一 session `turn/start`（高峰）→ 多次模型调用（含一个跨过 12:00 的时钟）→ `turn/end`；另一 session 在低谷开始；`turn/end` 后调用按 live 解析；再模拟下一轮 `turn/start`（高峰）→ 调用。
- 期望：第一轮所有调用（含跨边界后的多次调用）都委托 `xiaomi/mimo-v2.6-flash`；另一 session 委托 `deepseek/deepseek-flash`；`turn/end` 清理后同刻调用按 live 解析为非高峰 DeepSeek；下一轮重新判定为 MiMo。手动切换的 stock 语义（下一个模型请求/step 生效）不在此插件单测内，由 T18（真实 Host）与 DSH stock 行为证明；T16 仅覆盖 CLI/SDK 内置 `SessionModelService` 路径。

### T5 · 自动适配器目录与元数据

- 前置：假 `ctx.llm.registerAdapter` 捕获路由与适配器；不设置任何 API key 环境变量。
- 步骤：调用 `providerInfo('moss')`、`listModels('moss')`、`resolveModel('moss','auto')`、`prepareCall('moss','auto')`，尝试未知模型；直接调用 `imageRequestPricing` 与 `imageRequestTarget`。
- 期望：`providerInfo('moss')` 为 `{id:'moss', name:'Moss'}`；`listModels` 始终返回一项 `{id:'auto', name:'自动', inputModalities:['text','image']}`；`resolveModel` 返回 `contextWindow: 1000000` 与同样的模态；未知模型返回错误码 `UNKNOWN_MODEL`；`prepareCall` 返回 `model` 与 `stream`；`imageRequestPricing` 返回 `undefined`；`imageRequestTarget` 原样返回 `{width,height,maxImageBytes:bytes,imageTargetBytes:bytes}`（DSH `LlmRuntime` 无空值保护的默认契约）。

### T6 · 目标委托与历史消息 replay 规范化

- 前置：假 `ctx.llm.prepareCall` 返回记录调用参数的 `prepared`，其 `config` 含 `reasoningEffort`/`maxTokens`，`stream` 产出可识别的序列；构造历史 assistant 消息：auto 带 `replayState.response=xiaomi`、auto 无 replayState、手动 xiaomi 带 `replayState.response=xiaomi`、手动 xiaomi 无 replayState，以及 user 消息。
- 步骤：在高峰调用自动适配器 `stream`，检查传给 `prepareCall` 的 provider/model 与 `prepared.stream` 收到的 `options`（provider/model 来自 `prepared.config`、messages 重写结果）；再在低谷（目标 `deepseek/deepseek-flash`）重跑同一组历史消息。
- 期望：高峰委托 `xiaomi/mimo-v2.6-flash`，低谷委托 `deepseek/deepseek-flash`；目标匹配 xiaomi 时 auto 带 replayState 的历史保留 `replayState` 且 source 规范为 `response.provider/model`；无 replayState 的 auto 历史 source 写为当前目标；手动历史（`source.provider=xiaomi`）在直接 adapter 边界也剥离 replayState（与生产 `LlmRuntime.forAdapter` 一致），保留原 xiaomi source；目标为 deepseek 时，auto 历史的 xiaomi replayState 被剥离且 source 写为 deepseek/deepseek-flash；无 replayState 手动消息不变；流输出原样透传。本用例是 adapter 边界单测，不启动真实 `LlmRuntime`（见已知问题）。

### T7 · 缺 key 报错文案与不静默回退

- 前置：假 `ctx.llm.prepareCall` 的内层 `stream` 产出 `{type:'finish', reason:{kind:'error', failure:{code:'MISSING_CREDENTIAL', message:'pi-ai original'}}}`；另备 `RATE_LIMIT` 失败流与 `prepareCall` 直接抛错路径；文案以 interface.md 字面量断言（不从实现常量自证）。
- 步骤：分别触发（a）自动高峰目标 xiaomi → 缺 `XIAOMI_API_KEY`；（b）自动非高峰目标 deepseek → 缺 `DEEPSEEK_API_KEY`；（c）轮外 live 非高峰自动 → 缺 key；（d）手动 `deepseek/deepseek-flash`（经 `llm/stream` wrapper）→ 缺 key；（e）手动 `xiaomi/mimo-v2.6-flash` → 缺 key；（f）任意 provider 的 `RATE_LIMIT`；（g）`prepareCall` 抛 `MISSING_CREDENTIAL` 与 `NO_ADAPTER`。
- 期望：（a）（e）输出 interface.md 的 Xiaomi MiMo 文案；（b）（c）输出「自动模式当前为 DeepSeek 非高峰时段…」文案；（d）输出 DeepSeek 手动文案；失败 code 仍为 `MISSING_CREDENTIAL`；只有目标 provider 被尝试一次，不调用另一家；（f）原样透传；（g）`MISSING_CREDENTIAL` 用定稿文案，`NO_ADAPTER` 等其它失败文案不含内部 provider id；所有输出与日志不含任何 key 值。

### T8 · 自动路由日志

- 前置：假 `ctx.logger` 记录 `info/warn/debug` 参数；`process.env.XIAOMI_API_KEY` / `DEEPSEEK_API_KEY` 设为可识别哨兵值（测试结束清理）。
- 步骤：触发高峰、非高峰、轮外 live 三类自动调用，捕获日志行；另触发只有手动 `turn/start` 不进入自动流的会话；同一轮重复自动 `stream`；检查 `turn/start` 当下日志为空。
- 期望：`turn/start` 与手动轮次不打印自动路由日志；每个自动轮次只在第一次进入自动流时打印一行（同时写 `ctx.logger.info` 与 Host stderr，便于 Host 日志读出），含 `moss-model-router: auto session=`、`turn=`、实际 `provider/model` 与 `peak`/`off-peak`（或 `live`）；同一轮重复调用不重复打印；日志不含哨兵密钥值、prompt 或消息内容。

### T9 · Web profile 模型目录可达性

- 前置：解析 `web/src/cordis.patch.yml`（YAML）与安装后的 profile 组合（或等价的模型目录构建单测）；两把 key 均配置的宿主环境。
- 步骤：读取 `llm-pi-ai.config.providers` 的 provider/model 与 `agent-default-model`；在配齐 key 的本地 Host/目录构建中检查可路由模型集合（需要真实 Host/tooling 时归入 T18）；检查 `llm-deepseek`/`llm-deepseek-account` disabled。
- 期望：静态投影恰含 `xiaomi/mimo-v2.6-flash`、`deepseek/deepseek-flash`（`moss/auto` 由插件注册）、默认 `moss/auto`；名称分别为 `MiMo V2.6 Flash`、`DeepSeek V4.1 Flash`、`自动`；缺 key 时 stock 目录隐藏对应真实 provider 行而「自动」仍存在（该界面行为由 T18 走查确认；单测只验静态投影）。

### T10 · 双投影一致性与安装脚本

- 前置：`StaticModelProviderCatalog`、`web/src/cordis.patch.yml`、`web/src/install-profile.mjs`。
- 步骤：运行扩展后的 `StaticModelProviderCatalogTest` 与 `web/test/install-profile.test.mjs`；检查 `cordis.patch.yml` 中 `xiaomi`/`deepseek` 的 `displayName`/`api`/`baseURL`/`apiKeyEnv`/`compat.allowEmptySignature`/模型 id/name/contextWindow 与 Java 目录一致，并检查两处模型均不自定义 `reasoningEfforts`（cordis 模型对象不含该 key、Java `ProviderModel.reasoningEfforts` 为空）；检查 `moss` 不在 `llm-pi-ai.providers`；检查 `install-profile.mjs` 插件列表包含 `moss-model-router`，`compaction-basic` 的 `modelPolicies` 覆盖 `moss/auto`、`deepseek/deepseek-flash`、`xiaomi/mimo-v2.6-flash` 三项且保留 `retainTokens=86016`/`maxTokens=16384`。
- 期望：断言全过；宿主 profile 安装会把 `moss-model-router.mjs` 复制到 `plugins/moss-model-router/index.mjs`；两投影任一字段（含 reasoningEfforts 继承契约）漂移测试即失败。

### T11 · DshSessionPatch 渲染

- 前置：`DshSessionPatch.render(location, config, providers, toolGuard, router)` 与测试用 Provider 列表（含 `moss` 自动 provider）。
- 步骤：渲染含 `xiaomi`、`deepseek`、`moss` 的 patch；解析 YAML 断言 `llm-pi-ai.config.providers` 仅含 `xiaomi`/`deepseek`；`agent-default-model` 为 `moss/auto`（或配置选择）；`insert` 同时含 `moss-tool-guard`（给出时）与 `moss-model-router`。
- 期望：自动 provider 不进 `llm-pi-ai`；真实 provider 字段完整；默认模型与插件行正确；旧 3/4 参渲染测试不回归。

### T12 · DshModelRouterPlugin 资源安装

- 前置：临时 `baseHome`；Maven 构建后的 classpath `/dsh/moss-model-router.mjs` 与仓库 `web/src/moss-model-router.mjs`。
- 步骤：调用 `DshModelRouterPlugin.install(baseHome)`（测试命名可用包内助手）；读取安装文件内容与权限，再调用一次。
- 期望：安装到 `baseHome/plugins/moss-model-router.mjs`；内容与 `web/src/moss-model-router.mjs` 逐字节一致；文件权限 `r--r--r--`、目录 `rwxr-xr-x`；重复调用幂等。

### T13 · Host 环境白名单

- 前置：`HostEnvironment.scrub` / `DshWebHost.childEnvironment` 单测环境。
- 步骤：构造含 `XIAOMI_API_KEY`、`DEEPSEEK_API_KEY`、`OTHER_API_KEY`、`AWS_SECRET_ACCESS_KEY`、`GH_TOKEN`、`MOSS_OIDC_CLIENT_SECRET`、`MOSS_SKILLMASTER_KEYS`、`PATH` 的环境，调用 `scrub`/`childEnvironment`。
- 期望：仅 `XIAOMI_API_KEY`、`DEEPSEEK_API_KEY` 与原有必需项保留；其余密钥/凭据变量全部被剥离。

### T14 · DshRuntime 多 key 注入与启动（SDK/CLI 路径）

- 前置：`DshRuntime.environment(location, provider, source)`、`DshRuntime.keyEnvNames`/`secretValues`/`redact`；分别构造 `xiaomi`、`deepseek`、`moss/auto` 三个 `ModelProvider`；`DshRuntimeFactory` 使用假 DSH 命令。
- 步骤：传入含两把 key 的 `source` 调三个 provider；对 `moss/auto` 只传入 `XIAOMI_API_KEY`；启动 `moss/auto` 配置（无任一 key）确认不因缺 key 拒绝启动、patch 含 `moss-model-router` 且不写 `127.0.0.1/auto`、插件文件权限正确；用默认命令 `DshSettings` 直接调用 `requireModelKey` 验证 auto 无 key 不抛、单 provider 缺 key 抛；调用 `secretValues`/`redact` 验证两把 key 值都被脱敏。
- 期望：`xiaomi` 只注入 `XIAOMI_API_KEY`；`deepseek` 只注入 `DEEPSEEK_API_KEY`；`moss/auto` 注入两把存在的 key；默认命令下 `moss/auto` 缺 key 不阻止启动（运行时由插件报定稿缺 key 文案）、单 provider 缺 key 仍失败；两把 key 值都进入脱敏列表并被替换为 `***`。

### T15 · 默认值与 MossAssembly 目录

- 前置：`MossConfig.parse`、`MossPortalProperties`、`application.yml`、`MossAssembly.providerCatalog`。
- 步骤：用空参数/最小参数解析配置；解析只传 `--provider deepseek` / `--provider xiaomi`（不传 model/key env）；构造不同 `DshSettings`（默认、xiaomi、deepseek、`moss` 非 `auto`、未知 provider、自定义 `--dsh-command` + 未知 provider）；portal 绑定 `MOSS_PROVIDER=deepseek` 等覆盖。
- 期望：默认 `provider=moss`、`model=auto`；按 provider 推导 model 与 apiKeyEnv（deepseek→`deepseek-flash`/`DEEPSEEK_API_KEY`，xiaomi→`mimo-v2.6-flash`/`XIAOMI_API_KEY`）；`providerCatalog` 始终含 xiaomi、deepseek、moss 三段且 id/端点/密钥名/显示名正确；`moss` 非 auto 快速失败；未知 provider 默认命令快速失败，自定义命令保留旧单路由；portal 默认 `moss/auto` 且只改 provider 时同步推导 model/keyEnv。

### T16 · 会话选择与旧会话兼容

- 前置：`SessionModelService` / `SessionAgentRuntimeLookup` / `AgentDefinitionService` / `AgentDefaults` 与内存 stores；内置三项 Provider 目录；现有 `AgentConfigurationTest` 的持久化/切换测试基础。
- 步骤：新会话使用默认 `moss/auto`；显式选择 `deepseek/deepseek-flash` 后校验 lookup；另一已存在会话与选择后新建的 CLI/SDK 会话仍使用部署默认（未显式覆盖时为 `moss/auto`；内置 `SessionModelService.select` 只写会话选择）；重新装配 lookup 后显式选择保留；切换到 `xiaomi/mimo-v2.6-flash` 后再次校验；现有 `AgentConfigurationTest` 的切换、重启恢复、非法选择拒绝与在途轮次不打断测试继续运行。
- 期望：CLI/SDK 新会话使用部署默认（未覆盖时为 auto）；显式选择持久化且不回写其他会话默认；切换后 lookup 返回新选择；现有 v5 配置测试不回归。DSH Web stock `selectModel` 会在后台更新全局默认供后续新会话使用，由 T18 走查确认。

### T17 · 回归与构建门禁

- 前置：仓库根；JDK 25 + Maven 3.9+；Node（web 测试）；可选 Docker（PG 既有用例）。
- 步骤：依次运行 `python3 scripts/check_docs.py`、`mvn -B -f core/pom.xml verify`、`node --test web/test/*.test.mjs`、`bash deploy/egress/test-render.sh`、`git diff --check`、`git status --short`。
- 期望：文档链接退出 0；Maven 全绿（PG 用例按环境如实记未执行）；web 测试全绿；出口渲染测试通过；无 `target/` 等生成物入库。

### T18 · 本地真实 Host 走查（环境可用时）

- 前置：本机或测试环境配置 `XIAOMI_API_KEY` 与 `DEEPSEEK_API_KEY`；已安装 `moss-web` profile（含新插件与配置）；可启动 Host；否则记「未执行」。
- 步骤：启动 Host，打开模型菜单确认 stock 两级结构（根面板「模型」+自动时的团队行；DeepSeek/MiMo 的「推理等级 / Default」行；桌面触发器为模型名 + effort 文本两个 span、无字面 `·`，title 为 `模型 · effort`；移动壳 ≤767px 触发器 icon-only；列表面板 3 模型无搜索框；推理等级子菜单含 `Default` + `Off`/`High` 或 `Off`/`Low`/`High`/`Max`）与三项；分别选三项各发一条消息并查 Host 日志/网关请求确认目标，并记录 stock `model changed` context notice（A1/A2/A3/A9/A10/A13）；在自动模式高峰/非高峰核对 `-> xiaomi/... (peak)` 与 `-> deepseek/... (off-peak)`（A4/A5/A7/A13）；人为移除一把 key 重启后观察对应 provider 行隐藏、自动行仍在与缺 key 文案（A1/A10）；在会话内切换模式并观察下一次模型请求/轮次（A8，按 stock 语义记录在途表现）；换会话确认默认值跟随 stock 更新（A9）。
- 期望：菜单结构与三项符合 interface.md、默认 auto、路由与日志一致、缺 key 文案符合 interface.md 且不回退；记录证据（日志片段/命令输出），不打印密钥。

## 环境与数据

- 单测不依赖网络：时间函数用固定 `Instant` 与注入时钟；委托/错误用假 `ctx.llm`；不调用真实模型 API。
- Web 测试：`node --test web/test/*.test.mjs`（新增 `web/test/moss-model-router.test.mjs`）；Node 24+。
- Java 测试：`mvn -B -f core/pom.xml verify`；无新增 PG schema；Testcontainers PG 既有用例本机无 Docker 时记未执行。
- 真实走查（T18）：需要私有部署注入两把 key；本地 profile 由 `web/src/install-profile.mjs` 安装；结束后关闭 Host，清理临时 profile/工作区仅在所有者确认后进行。
- 出口渲染：`bash deploy/egress/test-render.sh` 不触网。
- 日志/证据不得包含任何密钥值。

## 结果

验证时间：2026-12-25（第 2 轮审计修订后；本机工作区 `moss-v40-model-provider-switch`，JDK 25 / Maven 3.9 / Node）。

| 用例 | 结果 | 证据 |
|---|---|---|
| T1 | 通过 | `web/test/moss-model-router.test.mjs`：T1 覆盖 5 个工作日 × 9 个时段、周末、2026-10-01 与 2027-06-09/09-15 节假日 |
| T2 | 通过 | 同文件 T2：`TZ=UTC` / `America/Los_Angeles` / `Asia/Shanghai` 三次子进程结果一致 |
| T3 | 通过 | 同文件 T3：2026/2027 表内日期非高峰、表外工作日/周末与调休周末规则正确 |
| T4 | 通过 | 同文件 T4：turn 内跨 12:00 不切换、另一 session 独立、turn/end 后 live、下一轮重判；共 8 tests 全部通过 |
| T5 | 通过 | 同文件 T5：`listModels`/`resolveModel`/`prepareCall`、未知模型 `UNKNOWN_MODEL`、`imageRequestPricing()===undefined`、`imageRequestTarget` 原样返回尺寸/字节预算 |
| T6 | 通过 | 同文件 T6：高峰委托 xiaomi 且保留同目标 replayState；低谷委托 deepseek 且剥离跨目标 replayState（auto 改写为 deepseek、手动保留 xiaomi source） |
| T7 | 通过 | 同文件 T7：6 类缺 key/错误路径的 interface.md 字面量断言、live 非高峰自动文案、`prepareCall` 抛错无内部 id；共 385 web tests 通过 |
| T8 | 通过 | 同文件 T8：`turn/start` 与手动轮次无自动日志、同轮只打一次、三类调用内容正确、哨兵 key 与 prompt 不泄露；T18 场景 7 在真实 Host stderr 读到 `moss-model-router: auto ... -> xiaomi/mimo-v2.6-flash (peak)` |
| T9 | 通过 | 静态投影由 `StaticModelProviderCatalogTest` 通过；T18 场景 5/6 在真实 Host 确认缺 DeepSeek/Xiaomi key 时隐藏对应真实 provider 行、「自动」始终可见、已保存选择被隐藏时触发器回退「请选择模型」 |
| T10 | 通过 | `StaticModelProviderCatalogTest`（4 tests，含 xiaomi/deepseek 全字段、两处均不自定义 `reasoningEfforts`、默认 `moss/auto`、插件行、`moss` 不进 pi-ai）；`web/test/install-profile.test.mjs` 通过（三项 compaction 策略保留 86016/16384；插件复制） |
| T11 | 通过 | `DshSessionPatchTest`（11 tests）：skip 自动 provider、xiaomi/deepseek 渲染、router+guard insert、旧 3/4 参兼容 |
| T12 | 通过 | `DshModelRouterPluginTest`（1 test）：资源与 `web/src/moss-model-router.mjs` 逐字节一致、权限 0444/0755、幂等 |
| T13 | 通过 | `DshWebHostEnvironmentTest`（3 tests）：放行两把 key，剥离其它 `*_API_KEY`/`SECRET`/`TOKEN` 变量 |
| T14 | 通过 | `DshEnvironmentTest`（7 tests）：三个 provider 注入规则、auto 单 key 可注入不要求双 key；`DshRuntimeFactoryTest`（14 tests）auto 自定义命令路径可启动、patch/插件安装；`DshRuntimeSecretTest`（2 tests）两把 key 脱敏 + 默认命令 `requireModelKey` 对 auto 放行、对缺 key 单 provider 抛错；单 provider 缺 key 启动失败测试保留 |
| T15 | 通过 | `MossConfigTest`（14 tests）默认 moss/auto、`--provider` 推导 model/key/env；`ModelProviderCatalogAssemblyTest`（4 tests）三段目录、moss 非 auto 拒绝、未知 provider 失败/自定义命令旧行为；`MossPortalPropertiesTest`（7 tests）默认与 provider-only 推导 |
| T16 | 通过 | `BuiltInModelSelectionTest`（1 test）：默认 moss/auto、显式 deepseek 持久化、其他已存在会话与选择后新建 CLI/SDK 会话仍 auto、重新装配保留、切 xiaomi；既有 `AgentConfigurationTest`（13 tests）覆盖会话切换/重启恢复/非法选择/在途轮次不打断，全部通过；T18 观察到 stock `selectModel` 会把 profile `agent-default-model` 从 moss/auto 改为 deepseek/deepseek-flash 再改回 moss/auto（未在 UI 新建第二条会话） |
| T17 | 通过 | 见下「门禁命令输出」 |
| T18 | 通过（本地真实 Host + 预发固定 preview；见 [本地 evidence](evidence/local-host-walkthrough-2026-12-25.txt)、[预发 evidence](evidence/staging-walkthrough-2026-12-25.txt)） | 2026-12-25 本地 MossWeb 内存模式 + DSH 0.2.3-alpha.3 + 两把真实 key（未打印）走查：自动非高峰路由 DeepSeek、自动高峰（注入时钟 10:00）路由 MiMo 且 Host stderr 有路由器日志；显式 MiMo/DeepSeek 成功且出现 stock `model changed` notice（轨迹可读）；stock 推理等级行/子菜单、团队行、触发器无字面 `·`、移动端 icon-only 规则与 stock 包核对；缺 DeepSeek/Xiaomi key 时隐藏对应行、自动非高峰/高峰与已保存选择分别返回定稿缺 key 文案且不回退；切换触发默认写入 profile。预发复核（`6afdb2b`，Staging Build `51628594661` / Deploy `51628827728`）：两级菜单三项无搜索框、手动 DeepSeek/MiMo 真实回复成功、自动非高峰日志 `-> deepseek/deepseek-flash (off-peak)`、类型 `model changed` 轨迹通知、结束恢复 `moss/auto` 默认。限制：本地内存 store、高峰用 Date 注入、未在 UI 新建第二条会话、未走 PG/图片/compaction；预发未重复缺 key/高峰/移动端 |

### 门禁命令输出（T17）

- `python3 scripts/check_docs.py` → `文档链接检查通过`（exit 0）
- `mvn -B -f core/pom.xml verify` → `BUILD SUCCESS`；合计 `23 + 5 + 37 + 353 + 133 = 551` tests，`0` failures/errors，`37` skipped（harness 36 PG 用例 + dsh 1 `DshToolGuardContractTest` contract skip）
- `node --test web/test/*.test.mjs` → `tests 385 / pass 385 / fail 0`
- `bash deploy/egress/test-render.sh` → `test-render: ok`（新增 DeepSeek 直连规则与 `NO_PROXY` 断言通过）
- YAML 语法：`ruby -ryaml YAML.load_file` 校验 `online-deploy.yml`、`staging-deploy.yml`、`cordis.patch.yml` 均 ok
- `git diff --check` → exit 0；`git status --short` 无 `target/` 等生成物

## 已知问题

- **T18 本地走查限制**：本地内存 store、未接 PostgreSQL；高峰场景通过 Node Date 注入（页面时间显示 10:00）；未在 UI 新建第二条会话验证默认继承（仅观察到 `agent-default-model` 被 stock 写入）；未在本地覆盖图片多模态与 compaction UI。预发固定 preview 已于 2026-12-25 复核（非高峰自动及两种手动模式均成功；缺 key/高峰/移动端未在预发重复）；生产仍应在合并后按既有流程补一次部署走查。
- **真实 LlmRuntime/tokenMeter 集成未在 CI 运行（低风险，接受）**：router 单测直接调用 adapter 的 `imageRequestPricing`/`imageRequestTarget`/`stream`；`forAdapter` 剥离行为由测试边界模拟并在 T18 真实 Host 覆盖。
- **T9 缺 key 目录行为仍依赖真实 Host**：静态投影与 T18 本地走查已覆盖；自动化 CI 不启动真实 Host（缺 key 隐藏行不进入单测断言）。
- **插件就绪标记（低风险，接受）**：未新增 ready 文件握手；插件由 Host/安装脚本保证安装，加载失败会在运行时暴露；见技术设计 §6。
- **内层 waterfall 观察（低风险，接受）**：`prepared.stream` 会再次经过 `llm/stream`，其他插件可能观察到外层+内层两次调用；当前无已知消费者依赖单次假设。
- **`.dev-sop/profile.md`（仅提议，未改）**：环境检查目前只验 `XIAOMI_API_KEY`，建议所有者补 `DEEPSEEK_API_KEY`；`.dev-sop/` 只有所有者能改。
- **部署 secret**：预发 `staging` Environment 已配置 `STAGING_DEEPSEEK_API_KEY` 与 `STAGING_PROVIDER=moss` / `STAGING_MODEL=auto`（2026-12-25）；生产 `production` Environment 仍需配置 `PROD_DEEPSEEK_API_KEY`（当前仍为 `PROD_PROVIDER=xiaomi` / `PROD_MODEL=mimo-v2.6-flash`，要启用默认自动需同步改为 `moss` / `auto`），否则生产部署 workflow 会在渲染阶段失败退出（本仓不含密钥）。
