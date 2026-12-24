# v40 模型 Provider 切换 · 需求

> 状态：需求已锁定（2026-12-24，第 1 关；所有者确认范围与验收；默认「自动」、每轮开始判定、缺 key 显式失败不回退）。
>
> 第 6 关循环审计修订（2026-12-24）：按 DSH stock 实际行为统一会话切换/默认值语义，补齐缺 Xiaomi key、压缩策略与双投影契约；范围不变。
>
> 前置：v37 已合并 `main`（`9c0e3ef`）；此前生产默认模型为 Xiaomi `mimo-v2.6-flash`。
>
> 关联：[ADR 0019](../../decisions/0019-mimo-anthropic-messages-endpoint.md)（MiMo 走 Anthropic Messages 端点、双投影同步）、[ADR 0040](../../decisions/0040-model-provider-switch-and-auto-routing.md)、[v5 技术设计](../v5-agent/technical-design.md)（模型选择与 Agent 默认配置）。

## 背景

- **图片问题**：MiMo V2.6 Flash 在对话中累计 ≥5 张图片后会返回更早图片的内容（上游确定性缺陷，网关无关，无官方修复）。田贴图问 Moss 时 AI 答非所问，根因已确认在 MiMo 侧。
- **费用问题**：DeepSeek V4.1 Flash 非高峰单价是高峰的 50%（输出价为 MiMo 的 2 倍、高峰为 4 倍）；MiMo 没有峰谷价。DeepSeek 原生支持图片输入。
- **现状**：平台只配置了 MiMo 一个 provider，用户无法在会话里切换；要换模型只能改部署配置并重启 Host。

## 用户与场景

**工作台里的普通用户（如田）**：在会话里上传截图、照片让 AI 分析。现在只能使用 MiMo，图片一多就出现答非所问；希望能在不离开会话的情况下切到看得懂图的模型。

**平台所有者**：希望默认在 DeepSeek 非高峰时段用更便宜的 DeepSeek，在 DeepSeek 高峰时段回到 MiMo；同时允许用户按会话手动固定任意一家。现在只能二选一配置一个 provider，无法按时段自动取价。

**维护者**：需要两处模型投影（Web/Host profile 的 `cordis.patch.yml` 与 Java 运行时内置 Provider 目录）继续一致，密钥仍只来自私有部署环境，不进入公仓或 Host 的无关环境变量。

## 范围

### 做

1. **三个可选择的模型模式**：在现有模型选择菜单中提供且只新增这三个模式：
   - **自动**：按 DeepSeek 峰谷时段自动选择 provider。
   - **DeepSeek V4.1 Flash**：固定使用 DeepSeek（`deepseek-flash`）。
   - **MiMo V2.6 Flash**：固定使用 Xiaomi MiMo（`mimo-v2.6-flash`）。
2. **Provider 接入**：新增内置 DeepSeek provider，走 Anthropic Messages 端点（`https://api.deepseek.com/anthropic`、模型 `deepseek-flash`、密钥环境变量 `DEEPSEEK_API_KEY`）；保留现有 Xiaomi provider（`https://api.xiaomimimo.com/anthropic`、`mimo-v2.6-flash`、`XIAOMI_API_KEY`）。
3. **自动模式判定规则**：
   - 以北京时间（UTC+8）为准。
   - **高峰**：周一至周五的 `[09:00, 12:00)` 与 `[14:00, 18:00)`，且当天不是中国法定节假日。
   - **非高峰**：其余所有时间，包括工作日窗口外、周六周日、中国法定节假日。
   - 高峰走 MiMo，非高峰走 DeepSeek。
   - 中国法定节假日表按国务院办公厅公告写死为仓库内单一配置来源（2026、2027），不做动态维护；未列入的日期按上述星期/时段规则处理（周末始终非高峰）。
4. **切换时机与粒度**：
   - 每个用户轮次开始时解析一次自动目标；在该轮仍选中「自动」时，该轮内所有后续模型调用（含多次工具循环）都使用同一目标，不因中途跨过高峰边界而切换；下一用户轮重新判定。
   - 用户手动切换模式沿用 DSH stock 语义：会话选择立即持久化，DSH 在下一个模型请求/step 读取新选择；因此不承诺在途轮次完全不受影响（自动目标只在仍选「自动」时按轮冻结），下一轮一定使用新选择。
   - 默认值与选择语义按路径区分：初始默认是「自动」；在 **DSH Web** 会话内显式选择按 stock `selectModel` 行为即时持久化会话选择并在后台更新默认，之后的新会话使用该默认；CLI/SDK 路径的内置 `SessionModelService.select` 只持久化本会话选择，不更新部署默认/`AgentDefaults`，新会话仍用部署默认（未显式覆盖时为 `moss/auto`；覆盖时以部署配置值为准）。已存在的其他会话始终保留各自选择，不被默认值覆盖。
   - 自动模式每轮在 Host 日志记录实际解析到的 provider/model（不含密钥），便于核对。
5. **两处投影同步**：
   - 对真实 provider（`xiaomi`、`deepseek`），Web/Host profile 与 Java 运行时内置目录的 `displayName`、`api`、`baseURL`、`apiKeyEnv`、兼容声明、模型 id/名称/上下文窗口必须一致，漂移由测试拦截。两处都不自定义 `reasoningEfforts`：DSH 继承 pi-ai 内置推理能力，Web stock 菜单对 DeepSeek/MiMo 显示推理等级行与触发器后缀；Moss Java 目录的 `ProviderModel.reasoningEfforts` 保持空列表（CLI/SDK 仅用默认 effort）。
   - 对自动模式（`moss/auto`），两处投影履行同一契约：Web 侧 `agent-default-model` 为 `moss/auto` 并由 profile 安装/插入 `moss-model-router`；Java 侧目录含 `mossAuto`（`api = moss-auto`），`DshSessionPatch` 不把它写进 `llm-pi-ai` 但插入 `moss-model-router` 插件行。
6. **Host 环境与部署**：Host 子进程环境允许 `XIAOMI_API_KEY` 与 `DEEPSEEK_API_KEY` 透传，其余密钥类变量继续剥离；私有部署需同时提供两把 key（生产 `PROD_DEEPSEEK_API_KEY`、预发 `STAGING_DEEPSEEK_API_KEY`）。需要某 provider 的一轮若缺其 key（`DEEPSEEK_API_KEY` 或 `XIAOMI_API_KEY`），该轮明确报错且不静默改用另一家；错误信息不含密钥。
7. **默认模式**：初始默认「自动」；DSH Web 显式选择按 stock `selectModel` 更新默认供后续新会话使用；CLI/SDK 显式选择只影响本会话，不更新默认；已有会话保持各自选择。
8. **压缩预算覆盖**：`compaction-basic` 的模型作用域压缩策略覆盖 `moss/auto`、`deepseek/deepseek-flash`、`xiaomi/mimo-v2.6-flash` 三项，保留既有 `retainTokens = 86016` / `maxTokens = 16384` 预算，避免默认自动模型绕过压缩策略。

### 不做

| 不做 | 理由 | 什么时候可能做 |
|---|---|---|
| 按消息内容自动选模型（如检测到图片自动走 DeepSeek） | 需要可靠的内容意图判断与额外产品规则；本版先用「自动按时段」与用户手动切换解决 | 图片问题在自动模式下仍高频时再评估 |
| 用户自定义高峰时段或自定义 provider / 模型 | 峰谷边界来自 DeepSeek 公开定价；自定义会引入配置 UI 与校验面 | 接入第三家或长期折扣时再设计 |
| 接入第三家模型（豆包、Qwen、GLM、MiniMax 等） | 本版只解决 MiMo/DeepSeek 二选一与错峰省钱 | 有新需求时单独评估 |
| Provider 失败时自动回退到另一家 | 回退会掩盖故障并改变计费归属；失败应显式暴露 | 有明确 SLA 与计费口径后另行设计 |
| 费用/用量账本与成本看板 | 计费在供应商侧，本版只做路由 | 需要内部成本核算时 |
| 改提示词、工具面、会话存储格式或 fork DSH | 与模型切换无关；复用 DSH 现有模型菜单与 LLM seam | 不适用 |
| 自动迁移已有会话的显式模型选择 | 用户意图优先 | 不适用 |
| 动态维护或在线拉取节假日表 | 所有者确认：周末固定非高峰，2026/2027 写死，不动态维护；漏补年份仍按星期/时段正常判定 | 需要覆盖 2028+ 时再补一次常量 |

## 拥有面

| 要动的文件 / 面 | 是不是共享面 | 谁在用 |
|---|---|---|
| `web/src/cordis.patch.yml` | 是（Web profile 单一模型投影，多特性同文件） | Web/Portal Host |
| `web/src/` 新增自动路由插件 + `web/src/install-profile.mjs` | 否（新文件；安装脚本共享，需轻改） | Web/Portal Host |
| `core/domain/.../ModelProvider.java` | 是（只新增常量 `MOSS_AUTO_ROUTE`，不改端口签名） | harness / adapter |
| `core/harness/.../StaticModelProviderCatalog.java`、`MossAssembly.java`、`MossConfig.java` | 是（内置 Provider 目录，CLI 与 Portal 共用） | harness / portal / 测试 |
| `core/adapters/dsh/.../DshSessionPatch.java`、`DshModelRouterPlugin.java`、`DshRuntimeFactory.java`、`DshRuntime.java`、`pom.xml` | 否（但为 DSH 投影） | CLI `serve`/`run` 本地路径 |
| `core/harness/.../HostEnvironment.java` | 是（Host 子进程环境白名单，安全边界） | Portal Host |
| `core/portal/src/main/resources/application.yml`、`MossPortalProperties.java` | 否 | Portal 配置 |
| `.github/workflows/online-deploy.yml`、`staging-deploy.yml`、`deploy/online/README.md`、`deploy/staging/README.md` | 否（私有部署接线） | 生产 / 预发发布 |
| `deploy/egress/render.sh`、`smoke.sh`、`test-render.sh`、`deploy/online/README.md` | 否（DeepSeek 直连出口） | 生产 Host 网络 |
| 对应测试：`StaticModelProviderCatalogTest`、`DshSessionPatchTest`、`DshModelRouterPluginTest`、`DshRuntimeFactoryTest`、`DshEnvironmentTest`、`DshRuntimeSecretTest`、`DshWebHostEnvironmentTest`、`MossConfigTest`、`ModelProviderCatalogAssemblyTest`、`BuiltInModelSelectionTest`、`MossPortalPropertiesTest`、路由时钟与插件单测、`web/test/*` | 否 | CI |
| `docs/versions/v40-model-provider-switch/`、`docs/decisions/0040-*.md` | 否（新增） | 文档 |

**不改** `core/domain` 与 `core/application/port` 的端口签名；仅在 `ModelProvider` 增加 `MOSS_AUTO_ROUTE` 常量。

## 多面对应

| 操作 | 界面（Web/Portal 模型菜单） | CLI / 本地 harness |
|---|---|---|
| 看到三个模式 | 模型菜单列出「自动」「DeepSeek V4.1 Flash」「MiMo V2.6 Flash」 | 内置 Provider 目录暴露 xiaomi、deepseek 与自动模式；`--provider`/`--model` 可选 |
| 选择模式 | 菜单点选；按 DSH stock 在下一个模型请求/step 生效并更新默认 | 默认配置或会话模型选择 |
| 自动判定 | 同一套峰谷/节假日规则 | 同一套峰谷/节假日规则 |
| 密钥 | 私有部署环境变量经 Host 白名单注入 | 进程环境变量 |

## 验收与指标

| # | 验收标准 | 怎么判定 |
|---|---|---|
| A1 | 两把 key 都配置时，模型菜单恰好提供「自动」「DeepSeek V4.1 Flash」「MiMo V2.6 Flash」三项，可分别选中（缺某把 key 时该真实 provider 行按 stock 目录规则隐藏，「自动」行始终可见） | 模型目录单测 + 本地/真实 Host 走查（T18） |
| A2 | 选「DeepSeek V4.1 Flash」后，下一次模型请求/轮次发往 DeepSeek Anthropic 端点，模型为 `deepseek-flash`，不受时段影响 | 路由单测 + T18 网关/日志证据 |
| A3 | 选「MiMo V2.6 Flash」后，下一次模型请求/轮次发往 Xiaomi Anthropic 端点，模型为 `mimo-v2.6-flash`，不受时段影响 | 路由单测 + T18 网关/日志证据 |
| A4 | 自动模式在高峰（周一至周五 09:00–12:00、14:00–18:00 北京时间，非节假日）走 MiMo | 判定函数表驱动单测 |
| A5 | 自动模式在非高峰（工作日窗口外、周末、中国法定节假日）走 DeepSeek | 判定函数表驱动单测（含节假日样例） |
| A6 | 边界正确：09:00/12:00/14:00/18:00 按半开区间判定；`Asia/Shanghai` 以外的系统时区下结果不变 | 边界与异时区单测 |
| A7 | 自动模式一轮开始后跨过 12:00 或 18:00 边界，只要仍选「自动」，该轮后续模型调用仍用同一 provider；下一用户轮重新判定 | 轮次路由单测 + T18 日志证据 |
| A8 | 会话内切换模式遵循 DSH stock：会话选择持久化，刷新/重启后保留；切换从下一次模型请求/step 生效（不承诺在途轮次完全不变），下一轮使用新选择；自动目标只在仍选「自动」时按轮冻结 | 会话模型选择测试 + T18 走查 |
| A9 | 初始默认「自动」；DSH Web 显式选择按 stock 更新默认供后续新会话，CLI/SDK 显式选择只影响本会话；已有会话各自保留选择，不被默认覆盖 | 默认值与兼容测试（T15/T16）+ T18 Web 走查 |
| A10 | 缺少目标 provider 的 key（自动非高峰/手动 DeepSeek 缺 `DEEPSEEK_API_KEY`；自动高峰/手动 MiMo 缺 `XIAOMI_API_KEY`）时，该轮明确失败且不降级到另一家；错误与日志不含密钥 | 缺 key 路由单测 + T18 走查 |
| A11 | Host 子进程环境保留 `XIAOMI_API_KEY`、`DEEPSEEK_API_KEY`，继续剥离其它 `*_API_KEY`/`SECRET`/`TOKEN` 变量 | `HostEnvironment` 单测 |
| A12 | 真实 provider（xiaomi/deepseek）两处投影的 displayName/api/baseURL/apiKeyEnv/兼容声明/模型 id/名称/上下文窗口一致且都不自定义 reasoningEfforts（DSH 继承 pi-ai 内置推理能力）；自动模式两处投影契约一致（Web 默认+插件行；Java `mossAuto` 存在、跳过 `llm-pi-ai` 但插入 router） | `StaticModelProviderCatalogTest`、`ModelProviderCatalogAssemblyTest`、`DshSessionPatchTest` |
| A13 | 自动模式每轮日志可读出实际 provider/model（不含密钥）；手动轮次不产生自动路由日志 | 路由日志断言 + T18 日志证据 |
| A14 | 节假日表为单一配置来源；表中日期全天按非高峰处理；未列入日期按星期/时段规则处理 | 配置与判定单测 |
| A15 | `compaction-basic` 的 `modelPolicies` 覆盖 `moss/auto`、`deepseek/deepseek-flash`、`xiaomi/mimo-v2.6-flash` 三项并保留既有压缩预算 | `install-profile` 测试（T10） |

## 依赖与前置

- 私有部署需同时提供现有 Xiaomi key 与新增 DeepSeek key：生产 secret `PROD_MODEL_API_KEY`（渲染为 `XIAOMI_API_KEY`）+ `PROD_DEEPSEEK_API_KEY`（渲染为 `DEEPSEEK_API_KEY`）；预发 `STAGING_MODEL_API_KEY` + `STAGING_DEEPSEEK_API_KEY`。部署 workflow 缺任一 key 时失败退出；`PROD_PROVIDER`/`PROD_MODEL`（`STAGING_*`）可选，留空时 portal 用默认 `moss`/`auto`，`MOSS_API_KEY_ENV` 不再写死而按 provider 推导；本仓不存密钥。
- 生产出口代理直连 `deepseek.com` / `api.deepseek.com`（与 `xiaomimimo.com` 同规则），并在部署出口渲染测试与 smoke 中覆盖。
- DeepSeek V4.1 Flash：Anthropic Messages 端点 `https://api.deepseek.com/anthropic`，模型 `deepseek-flash`，上下文 1M。
- MiMo：沿用 [ADR 0019](../../decisions/0019-mimo-anthropic-messages-endpoint.md) 的 Anthropic Messages 端点与无签名 thinking 兼容声明。
- DSH 版本：Web/Portal profile 安装对齐 `0.2.3-alpha.3`；CLI 默认版本保持既有 `0.2.3-alpha.2`（可用 `--dsh-version` 覆盖），本版不改版本默认值；复用 stock 模型菜单与 LLM seam，不 fork。
- 峰谷规则与价格以 [DeepSeek 模型 & 价格](https://api-docs.deepseek.com/zh-cn/quick_start/pricing) 为准：北京时间周一至周五 09:00–12:00、14:00–18:00（不含中国法定节假日）为高峰。
- 中国法定节假日表写死 2026、2027 国务院办公厅公告日期，不做动态维护；以后未补表时未列入日期按工作日时段规则处理，周末固定非高峰。

## 所有者确认记录（第 1 关）

- 2026-12-24：确认新会话初始默认模式为「自动」（部署需先配好两把 key）；自动模式按每个用户轮次开始时判定并在轮内冻结；缺目标 key 时显式失败、不回退另一家；「按内容自动选模型」与「provider 失败自动回退」列为本版不做。
- 2026-12-24（第 2 关）：确认界面文案「Moss / 自动」「DeepSeek / DeepSeek V4.1 Flash」「Xiaomi MiMo / MiMo V2.6 Flash」、自动行不展示实际路由、三条缺 key 报错文案、沿用 stock 菜单不改样式。
- 2026-12-24（节假日补充）：确认周六周日固定非高峰，2026/2027 节假日写死，不做动态维护。
- 2026-12-24（第 6 关审计修订）：按 DSH stock 实际语义修正切换时机与默认值（见做 4/A8/A9）、按 stock 修正界面文档、补缺 Xiaomi key 与 compaction 策略。
- 2026-12-25（C4 确认）：接受全部 DSH stock 界面行为（推理等级行、团队行、model changed 通知、移动 icon-only、下一步生效）；保持 v40 并把 ROADMAP 原 M4 v40 改为 v41；部署 workflow 新增两把 key secret、provider/model 可选、MOSS_API_KEY_ENV 按 provider 推导、DeepSeek 直连出口；T18 本地真实 Host 走查通过后再提 PR。
