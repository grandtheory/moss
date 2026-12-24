# v40 模型 Provider 切换 · 技术设计

> 状态：技术设计已定稿（2026-12-24，第 3 关；所有者确认；开放问题已定：沿用 DeepSeek 默认 thinking、默认 moss/auto 且部署同步、周末默认非高峰且 2026/2027 节假日写死不动态维护、轮外辅助调用按时刻路由）。
>
> 第 6 关循环审计修订（2026-12-24）：补齐 `LlmAdapter` 默认方法、日志时机、live 文案、跨目标 replay 剥离、provider 默认推导、部署 secret/出口与测试清单；切换语义按 DSH stock 修正。
>
> 关联：[`prd.md`](prd.md) · [`interface.md`](interface.md) · [`test-plan.md`](test-plan.md) · [ADR 0040](../../decisions/0040-model-provider-switch-and-auto-routing.md) · [ADR 0019](../../decisions/0019-mimo-anthropic-messages-endpoint.md)

## 1. 架构

### 1.1 目标与边界

- 新增第二个真实 provider `deepseek`，并新增由 Moss 自有的「自动」路由 provider（`moss/auto`）；不 fork `@deepseek-ai/*` 与 pi-ai。
- 「自动」在每个用户轮次开始时解析一次 DeepSeek 峰谷；只要该轮仍选中「自动」，整轮固定目标 provider。手动切换沿用 DSH stock：下一个模型请求/step 生效。
- 两处投影（Web profile 与 Java 内置目录）同步；密钥只在私有部署环境，Host 环境白名单只多放行 `DEEPSEEK_API_KEY`。
- 不改数据库 schema、不改 DSH 会话格式、不改提示词与工具面。

### 1.2 组件与数据流

```text
浏览器（DSH stock 模型菜单）
        │ 选择 moss/auto | deepseek/deepseek-flash | xiaomi/mimo-v2.6-flash
        ▼
DSH Web Host（profile moss-web；plugin: moss-model-router）
        │  session/event: turn/start → resolveAutoTarget(now) → 记录 sessionId → target（不打印日志）
        │  agent loop 选 moss/auto → LlmRuntime → moss-model-router adapter
        │      ├─ 目标 xiaomi   → ctx.llm.prepareCall({xiaomi, mimo-v2.6-flash}) → llm-pi-ai
        │      └─ 目标 deepseek → ctx.llm.prepareCall({deepseek, deepseek-flash}) → llm-pi-ai
        │  首次 streamAuto 命中该轮时打印 auto 日志
        │  llm/stream wrapper: 手动 provider 的 MISSING_CREDENTIAL 替换为定稿文案
        ▼
pi-ai（Anthropic Messages）→ api.xiaomimimo.com / api.deepseek.com
```

SDK/CLI 路径（`moss serve` / `MossServer` + `DshRuntimeFactory`）走同一份 `moss-model-router.mjs` 源码：`DshModelRouterPlugin` 把它安装到共享 `plugins/` 并用 `DshSessionPatch` 插入到会话 patch；`DshSessionPatch` 仍渲染 `llm-pi-ai` 的 `xiaomi` / `deepseek` provider，但跳过自动 provider（它不是 pi-ai 路由）。

### 1.3 文件与符号

| 位置 | 改动 |
|---|---|
| `web/src/cordis.patch.yml` | `llm-pi-ai.config.providers.xiaomi` 增加 `displayName: Xiaomi MiMo`；新增 `deepseek`（`displayName: DeepSeek`、Anthropic Messages、`DEEPSEEK_API_KEY`、`compat.allowEmptySignature: true`、模型 `deepseek-flash` 名称 `DeepSeek V4.1 Flash`、`contextWindow: 1000000`）；`agent-default-model` 改为 `moss/auto`；`insert` 增加 `moss-model-router` 行；stock `llm-deepseek`/`llm-deepseek-account` 保持禁用 |
| `web/src/moss-model-router.mjs`（新增） | 自动路由插件（见 §3 接口）：导出 `CN_HOLIDAYS`、`isDeepSeekPeak(instant)`、`resolveAutoTarget(instant)`、`name = 'moss-model-router'`、`inject = ['llm']`、`apply(ctx)`；adapter 补齐 `imageRequestPricing`/`imageRequestTarget` 默认行为 |
| `web/src/install-profile.mjs` | 插件列表加 `moss-model-router`；头部注释同步；`COMPACTION_TARGETS = [moss/auto, deepseek/deepseek-flash, xiaomi/mimo-v2.6-flash]`，`compaction-basic` 的 `modelPolicies` 覆盖三项并保留 `retainTokens = 86016` / `maxTokens = 16384`；缺源/缺行/已有 config 仍 fail-closed |
| `core/domain/src/main/java/io/github/grandtheory/moss/domain/ModelProvider.java` | 新增常量 `MOSS_AUTO_ROUTE = "moss-auto"`；不改 record 字段/端口签名 |
| `core/adapters/dsh/pom.xml` | `<resources>` 追加从 `${project.basedir}/../../../web/src` 复制 `moss-model-router.mjs` 到 targetPath `dsh`，保持插件源码单一来源 |
| `core/adapters/dsh/src/main/java/io/github/grandtheory/moss/adapter/dsh/DshModelRouterPlugin.java`（新增） | 复用 `DshToolGuardPlugin` 安装策略，把 classpath `/dsh/moss-model-router.mjs` 装到 `baseHome/plugins/moss-model-router.mjs`（0444，目录 0755，幂等） |
| `core/adapters/dsh/src/main/java/io/github/grandtheory/moss/adapter/dsh/DshSessionPatch.java` | `render(...)` 新增 router 插件参数（保留 3/4 参重载）；`AUTO_API = ModelProvider.MOSS_AUTO_ROUTE`；跳过该 api 的 provider 不渲染进 `llm-pi-ai`；`insert` 同时容纳 tool guard 与 router |
| `core/adapters/dsh/src/main/java/io/github/grandtheory/moss/adapter/dsh/DshRuntimeFactory.java` | `start` 安装 router 插件并传给 `DshSessionPatch.render` |
| `core/adapters/dsh/src/main/java/io/github/grandtheory/moss/adapter/dsh/DshRuntime.java` | 构造函数/secrets/环境解析支持多 key 名：自动 provider 注入 `XIAOMI_API_KEY` + `DEEPSEEK_API_KEY`（存在则注入，不因缺单个 key 拒绝启动）；单 provider 只注入自己的 `apiKeyEnv` 并保留缺 key 启动预检 |
| `core/harness/src/main/java/io/github/grandtheory/moss/harness/StaticModelProviderCatalog.java` | 新增 `DEEPSEEK_PROVIDER_ID`、`AUTO_PROVIDER_ID`、`AUTO_MODEL_ID`、`AUTO_API = ModelProvider.MOSS_AUTO_ROUTE` 与 `deepseek(...)`、`mossAuto(...)`；`xiaomi(...)` 签名不变，默认模型 `mimo-v2.6-flash` 的显示名映射为 `MiMo V2.6 Flash` |
| `core/harness/src/main/java/io/github/grandtheory/moss/harness/MossAssembly.java` | `providerCatalog(DshSettings)` 返回内置 `xiaomi`、`deepseek`、`moss/auto` 三段；默认命令拒绝未知 provider；`moss` 只接受 `model=auto`；自定义 `--dsh-command` + 未知 provider 保留旧单路由；xiaomi/deepseek 选中时沿用其 `model`/`apiKeyEnv` |
| `core/harness/src/main/java/io/github/grandtheory/moss/harness/MossConfig.java` | `parse` 默认 `--provider` 改为 `moss`；`--model` 未传时按 provider 推导（xiaomi→`mimo-v2.6-flash`、deepseek→`deepseek-flash`、其他→`auto`）；`--api-key-env` 未传时 deepseek→`DEEPSEEK_API_KEY`，其他→`XIAOMI_API_KEY`；`--dsh-version` 默认保持 `0.2.3-alpha.2` |
| `core/harness/src/main/java/io/github/grandtheory/moss/harness/HostEnvironment.java` | `scrub` 放行 `XIAOMI_API_KEY` 与 `DEEPSEEK_API_KEY`；其余规则不变 |
| `core/portal/src/main/java/io/github/grandtheory/moss/portal/config/MossPortalProperties.java`、`core/portal/src/main/resources/application.yml` | `provider` 默认 `moss`；`model` 与 `api-key-env` 在 yml 中默认空串，由 `Dsh` 构造器按 provider 推导（deepseek→`deepseek-flash`/`DEEPSEEK_API_KEY`，xiaomi→`mimo-v2.6-flash`/`XIAOMI_API_KEY`，moss→`auto`/`XIAOMI_API_KEY` 兼容默认）；直接构造 record 同样推导 |
| `.github/workflows/online-deploy.yml`、`staging-deploy.yml`、`deploy/online/README.md`、`deploy/staging/README.md` | 新增必需 secret `PROD_DEEPSEEK_API_KEY` / `STAGING_DEEPSEEK_API_KEY`；missing 校验失败退出；渲染 `DEEPSEEK_API_KEY` 到 `portal.env` / `instance.env`；`PROD_MODEL_API_KEY` / `STAGING_MODEL_API_KEY` 继续渲染为 `XIAOMI_API_KEY`；`PROVIDER`/`MODEL` 可选（非空才写 `MOSS_PROVIDER`/`MOSS_MODEL`，否则由 portal 默认推导）；不再写 `MOSS_API_KEY_ENV`，由 portal 按 provider 推导 |
| `deploy/egress/render.sh`、`smoke.sh`、`test-render.sh`、`deploy/online/README.md` | 直连规则增加 `DOMAIN-SUFFIX,deepseek.com,DIRECT`；`NO_PROXY` 增加 `api.deepseek.com`；smoke 增加 `https://api.deepseek.com` 直连检查；render 测试断言规则与 NO_PROXY |
| 测试 | `web/test/moss-model-router.test.mjs`（新增）、`web/test/install-profile.test.mjs`、`StaticModelProviderCatalogTest`、`DshSessionPatchTest`、`DshModelRouterPluginTest`（新增）、`DshRuntimeFactoryTest`、`DshEnvironmentTest`、`DshRuntimeSecretTest`（新增）、`DshWebHostEnvironmentTest`、`MossConfigTest`、`ModelProviderCatalogAssemblyTest`、`BuiltInModelSelectionTest`（新增）、`MossPortalPropertiesTest` |
| 文档 | 本目录四份（`prd`/`interface`/`technical-design`/`test-plan`）+ `docs/decisions/0040-*.md`；`docs/architecture/overview.md`、`code-map.md` 同步 |

### 1.4 自动路由与 replay 处理

- **目标表**：`xiaomi → { provider: 'xiaomi', model: 'mimo-v2.6-flash', env: 'XIAOMI_API_KEY' }`，`deepseek → { provider: 'deepseek', model: 'deepseek-flash', env: 'DEEPSEEK_API_KEY' }`。两目标的 profile/catalog 均不自定义 `reasoningEfforts`，DSH 继承 pi-ai 内置推理元数据：MiMo 为 `off`/`high`，DeepSeek 为 `off`/`low`/`high`/`max`（Web stock 推理等级 UI 与触发器 `· Default` 因此出现；自动 adapter 本身无推理元数据）；Moss Java 目录的 `ProviderModel.reasoningEfforts` 保持空列表，CLI/SDK 只接受默认 effort。模型能力元数据由路由适配器返回 `inputModalities: ['text', 'image']`、`context: { contextWindow: 1_000_000 }`。
- **每轮冻结**：`session/event` 的 `turn/start` 时调用 `resolveAutoTarget(new Date())`，存入 `turnTargets: Map<sessionId, { turn, target, reason, logged }>`；不在此处打印日志，避免手动模式轮次误报。`turn/end` 同 turn 删除。`streamAuto` 按 `options.sessionId` 取目标；第一次实际进入自动流时打印一行日志（每轮一次）；没有记录（如轮外的辅助调用、Host 重启后续跑）则按调用时刻解析并标 `live`。若用户在轮内把选择切到手动，后续 step 不再进入自动适配器，冻结记录仅用于该轮残留的自动请求，按 DSH stock 语义处理。
- **委托**：路由适配器在自己的 `stream(options)` 内调用 `ctx.llm.prepareCall({ provider, model, ...pickControls }, options.signal)`（`pickControls` 取 `reasoningEffort`/`temperature`/`maxTokens`/`stop`），用 `prepared.config` 覆盖再 `prepared.stream(mapped)`；`prepareCall` 抛 `MISSING_CREDENTIAL` 时返回定稿文案，其他失败返回通用配置错误文案（不暴露内部 provider id），均不尝试另一家。
- **历史消息 replay**：
  - **自动历史**（`source.provider === 'moss'`）：`source.replayState.response.provider/model` 与当前目标**相同**时，把 `source.provider/model` 规范为 `response.provider/model` 并保留 `replayState`（同一自动目标连续轮次保留完整 replay，pi-ai `replayedAssistant` 校验通过）；与当前目标**不同**时剥离 `replayState` 并把 `source` 改写为当前目标。
  - **手动历史**（`source.provider !== 'moss'`）：生产路径下 DSH `LlmRuntime.forAdapter` 因 adapter 不同已先剥离 replayState；直接调用 adapter 的边界上也剥离任何残留 replayState，保留原 `source.provider/model`。
  - 没有 `replayState` 且 `source.provider === 'moss'` 的历史 assistant，`source` 记为当前目标；其余无 replayState 的消息不变。
  - 剥离后的历史由 pi-ai `toPiAssistant` 走 `foreignAssistant`：reasoning 转为无签名 thinking、tool-call id 保留；两端 `allowEmptySignature` 允许空签名 thinking 回传。手动 ↔ 自动跨 adapter 时 `forAdapter` 与插件剥离规则一致。
- **缺 key 文案**：插件同时挂 `llm/stream` waterfall，对 `options.provider/model` **精确匹配** `xiaomi/mimo-v2.6-flash` 或 `deepseek/deepseek-flash` 的 `finish.reason.kind === 'error' && failure.code === 'MISSING_CREDENTIAL'` 替换为 interface.md 对应手动文案；路由适配器对自动目标的内层 `MISSING_CREDENTIAL` 替换：目标 xiaomi → Xiaomi 文案；目标 deepseek（含 `live` 非高峰）→ 自动非高峰文案。保留 `code = MISSING_CREDENTIAL`，不更改其它错误。

### 1.5 峰谷判定

- 用 `Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai', year, month, day, hour, minute, hourCycle: 'h23' })` 的 `formatToParts` 取北京时间的 `YYYY-MM-DD` 与分钟数，不依赖进程时区。
- 星期由 `new Date(Date.UTC(year, month - 1, day)).getUTCDay()` 计算（0=周日，6=周六），不依赖 `Intl` 的 weekday 文本。
- 周末（Sat/Sun）或 `CN_HOLIDAYS.has('YYYY-MM-DD')` → 非高峰。
- 工作日分钟数 `m = hour * 60 + minute`：`(540 <= m && m < 720) || (840 <= m && m < 1080)` 为高峰；`09:00`/`14:00` 属于高峰，`12:00`/`18:00` 属于非高峰。
- `CN_HOLIDAYS` 写死 2026、2027 国务院办公厅法定节假日日期在 `web/src/moss-model-router.mjs` 单一常量，不做动态维护；周末固定非高峰，未列入日期按工作日时段规则处理；测试固定已知节假日与边界日期（2027 端午 6/9、中秋 9/15 各 1 天）。

## 2. 数据模型

无数据库表、迁移或 DSH 会话格式变化。

- 会话级模型选择沿用 DSH 既有 `model/selection` 事件与 Moss `session_model_selections`；自动选择持久化为 `provider = "moss", model = "auto"`。DSH Web `selectModel` 会立即更新会话选择并在后台保存默认值（`agentDefaultModel.saveSelection`，失败只告警、不回滚会话选择）；Moss 内置 `SessionModelService.select` 只写会话选择，不更新 `AgentDefaults`，因此 CLI/SDK 新会话仍用部署默认（未显式覆盖时为 `moss/auto`；覆盖时以部署配置值为准）。
- 运行期路由状态只在 Host/进程内存：`turnTargets`（sessionId → 当前 turn 解析结果）与 `CN_HOLIDAYS` 配置。Host 重启后按调用时刻重新解析。
- Provider 元数据仍为构建期只读目录（`web/src/cordis.patch.yml` 与 `StaticModelProviderCatalog` 两处投影）。

## 3. 接口

### 3.1 DSH LLM 适配器（`moss-model-router` 注册）

- 路由：`ctx.llm.registerAdapter(['moss'], adapter)`；`providerInfo('moss') = { id: 'moss', name: 'Moss' }`；`providerRetryPolicy() = undefined`。
- 模型列表：`listModels('moss') → [{ provider: 'moss', id: 'auto', name: '自动', inputModalities: ['text', 'image'] }]`，无论密钥是否存在都列出（保证「自动」始终可选）。
- 模型解析：`resolveModel('moss', 'auto') → { provider: 'moss', id: 'auto', name: '自动', inputModalities: ['text', 'image'], context: { contextWindow: 1000000 } }`；未知模型返回 `UNKNOWN_MODEL` 失败。
- DSH `LlmAdapter` 约定方法补齐（`LlmRuntime` 直接调用且无空值保护）：
  - `imageRequestPricing(provider, model) → undefined`（与基类默认一致，token meter 走中性估算）。
  - `imageRequestTarget(provider, model, image) → { width: image.width, height: image.height, maxImageBytes: image.bytes, imageTargetBytes: image.bytes }`（与基类默认一致，保持归一化图片尺寸/字节预算）。
- 调用：`prepareCall('moss', 'auto') → { model, stream }` / `stream(options)` 按 §1.4 委托；返回原生 `StreamChunk` 流。
- `session/event` 事件形状：`session.id` 字符串；`event.type ∈ {'turn/start', 'turn/end'}`；`event.data.turn` 为轮次号。
- 日志：每个自动轮次在第一次实际进入自动流时通过 `logAuto` 同时写 `ctx.logger.info` 与 `console.error`（Host 默认无 console exporter，stderr 才能在 Host 日志可读），输出一行 `moss-model-router: auto session=<id> turn=<n|live> -> <provider>/<model> (<peak|off-peak|live>)`；手动模式轮次不产生该日志；不含 prompt、消息内容或密钥。插件就绪依赖 Host 启动与 DSH 插件加载（本版不新增就绪文件，见 §6）。

### 3.2 Provider 配置投影

`web/src/cordis.patch.yml`（`llm-pi-ai.config.providers`）：

```yaml
xiaomi:
  displayName: Xiaomi MiMo
  apiKeyEnv: XIAOMI_API_KEY
  api: anthropic-messages
  baseURL: https://api.xiaomimimo.com/anthropic
  compat: { allowEmptySignature: true }
  models:
    - { id: mimo-v2.6-flash, name: MiMo V2.6 Flash, contextWindow: 1048576 }
deepseek:
  displayName: DeepSeek
  apiKeyEnv: DEEPSEEK_API_KEY
  api: anthropic-messages
  baseURL: https://api.deepseek.com/anthropic
  compat: { allowEmptySignature: true }
  models:
    - { id: deepseek-flash, name: DeepSeek V4.1 Flash, contextWindow: 1000000 }
```

`agent-default-model`: `provider: moss`, `model: auto`。`llm-deepseek` 与 `llm-deepseek-account` 继续 `disabled: true`。自动 provider `moss` 不写进 `llm-pi-ai.config.providers`，由 `moss-model-router` 注册。

`StaticModelProviderCatalog`：

- `xiaomi("xiaomi", "mimo-v2.6-flash", "XIAOMI_API_KEY")` → `ModelProvider(displayName = "Xiaomi MiMo", api = anthropic-messages, baseUrl = https://api.xiaomimimo.com/anthropic, compat = UNSIGNED_THINKING, ProviderModel("mimo-v2.6-flash", "MiMo V2.6 Flash", 1_048_576, []))`。
- `deepseek("deepseek", "deepseek-flash", "DEEPSEEK_API_KEY")` → `ModelProvider(displayName = "DeepSeek", api = anthropic-messages, baseUrl = https://api.deepseek.com/anthropic, compat = UNSIGNED_THINKING, ProviderModel("deepseek-flash", "DeepSeek V4.1 Flash", 1_000_000, []))`。
- `mossAuto("moss", "auto")` → `ModelProvider(displayName = "Moss", api = "moss-auto", baseUrl = "http://127.0.0.1/auto"（占位，不被拨号）, apiKeyEnv = null, ProviderModel("auto", "自动", 1_000_000, []), STRICT)`。

`DshSessionPatch.render` 渲染时跳过 `api = "moss-auto"` 的 provider，不写入 `llm-pi-ai`；`agent-default-model` 仍按选择写入 `moss/auto`；`insert` 写入 `moss-model-router` 插件行（与 tool guard 同级）。

### 3.3 环境变量与部署

| 名称 | 用途 | 说明 |
|---|---|---|
| `XIAOMI_API_KEY` | xiaomi provider 密钥 | 已有；Host 白名单放行；生产/预发由 `PROD_MODEL_API_KEY` / `STAGING_MODEL_API_KEY` 渲染 |
| `DEEPSEEK_API_KEY` | deepseek provider 密钥 | 新增；Host 白名单放行；生产 `PROD_DEEPSEEK_API_KEY` / 预发 `STAGING_DEEPSEEK_API_KEY`，部署 workflow 必填校验并渲染 |
| `MOSS_PROVIDER` / `MOSS_MODEL` / `MOSS_API_KEY_ENV` | 默认选择 | 默认 `moss` / `auto`；`MOSS_MODEL`/`MOSS_API_KEY_ENV` 留空时按 provider 推导；部署 workflow 仅在 `PROVIDER`/`MODEL` 非空时写入对应行且不再写 `MOSS_API_KEY_ENV`；私有部署可显式设 `moss`/`auto` 或留空 |

- `HostEnvironment.scrub` 白名单精确为 `XIAOMI_API_KEY`、`DEEPSEEK_API_KEY`；`DshRuntime.resolveEnvironment` 对 `moss-auto` 注入两把（存在则注入），对单 provider 只注入其 `apiKeyEnv`；`DshRuntime.start` 的缺 key 预检仅针对显式 `apiKeyEnv`（自动模式不因缺单把 key 拒绝启动，由运行时返回定稿报错）。
- 部署 workflow 的 `PROVIDER`/`MODEL` 不再必填：留空时不写 `MOSS_PROVIDER`/`MOSS_MODEL`，由 portal 默认/推导接管；只设 `PROVIDER=deepseek` 时推导 `deepseek-flash` 与 `DEEPSEEK_API_KEY`。
- 生产 egress：`deepseek.com` 直连规则 + `NO_PROXY=api.deepseek.com`；`deploy/egress/smoke.sh` 验证 DeepSeek 直连。
- `.dev-sop/profile.md` 的环境检查仍只列 `XIAOMI_API_KEY`；建议所有者补充 `DEEPSEEK_API_KEY`（本版不修改所有者文件）。

### 3.4 错误契约

- 目标 provider 缺 key：`MISSING_CREDENTIAL` 失败码保留，`message` 替换为 interface.md「文案」表对应文案（自动/手动、DeepSeek/Xiaomi 四类场景）；不重试到另一 provider。
- `prepareCall` 失败：`MISSING_CREDENTIAL` 用定稿文案；其它错误保留失败码（或 `INVALID_CONFIG`）并使用不暴露内部 provider id 的通用文案。
- 其它错误（网络、限流、上下文超限、非法请求）原样透传。
- 日志与错误不输出密钥值。

## 4. 分期

单期交付（v40）：上述组件、测试与文档在同一个 PR；无数据库迁移与数据回填。本地真实 Host T18 已通过（见 [evidence](evidence/local-host-walkthrough-2026-12-25.txt)）；合并后在私有部署设置 `PROD_DEEPSEEK_API_KEY` / `STAGING_DEEPSEEK_API_KEY` 并在预发/生产复核部署后的菜单、自动路由日志与缺 key 文案。

## 5. 开放问题

- **Q1（已定，2026-12-24；第 6 关审计修订）**：私有部署 `PROD_PROVIDER`/`PROD_MODEL` 可显式设为 `moss`/`auto`，也可留空去掉覆盖（workflow 非空才写入，portal 默认 `moss`/`auto` 并推导 `MOSS_API_KEY_ENV`）；仓库默认 `moss`/`auto`。新增必需 secret `PROD_DEEPSEEK_API_KEY` / `STAGING_DEEPSEEK_API_KEY`，由部署 workflow 渲染为 `DEEPSEEK_API_KEY`。Web profile 默认由 `cordis.patch.yml` 决定。
- **Q2（已定，2026-12-24）**：周末固定非高峰；`CN_HOLIDAYS` 写死 2026、2027 国务院办公厅法定节假日日期在 `web/src/moss-model-router.mjs`，不做动态维护、不在线拉取。以后未补表时服务仍正常：未列出的工作日按 09:00–12:00 / 14:00–18:00 高峰处理。
- **Q3（已定，2026-12-24；第 6 关审计修订）**：沿用 pi-ai 内置 reasoning 能力与 DeepSeek 默认 thinking 开启，不改 DSH / pi-ai 默认；不新增自定义推理等级 UI，但 Web stock 菜单会继承内置元数据对 DeepSeek/MiMo 显示推理等级行与触发器 `· Default`（见 interface.md）；成本需要时另调 `reasoningEfforts`。
- **Q4（已定，2026-12-24）**：轮内压缩/辅助调用在 `turn/start` 到 `turn/end` 之间命中该轮冻结目标；只有无活动轮次的轮外调用按调用时刻解析并标 `live`。`compaction-basic` 的 `modelPolicies` 覆盖自动与两个真实 provider 三项，保持既有压缩预算。

## 6. 已知问题 / 接受项

- **插件就绪标记（低风险，接受）**：`moss-model-router` 未像 `moss-tool-guard` 那样通过 ready 文件在 Host 启动期做就绪握手；若插件加载失败，自动模型请求会在运行时失败而非启动期拒绝。Host 启动路径在 `DshRuntimeFactory.start` 每次安装插件，Web profile 由 `install-profile` 安装并校验文件存在；本版接受该项，后续若需要更强 fail-closed 再补就绪文件。
- **内层 `prepared.stream` 再次经过 `llm/stream` waterfall（低风险，接受）**：DSH 公开 API 要求经 `prepared.stream` 委托真实 provider，内层调用也会经过 waterfall；本插件的 wrapper 只按精确 provider/model 替换缺 key 文案，对已委托调用无副作用；其他插件若观察 waterfall 会看到外层+内层两次调用，当前无已知消费者依赖单次假设。
- **`.dev-sop/profile.md`（所有者文件，仅提议）**：环境检查目前只验 `XIAOMI_API_KEY`；建议所有者补充 `DEEPSEEK_API_KEY` 检查。本版不修改 `.dev-sop/`。
- **真实 `LlmRuntime`/tokenMeter 集成（未执行，接受）**：单测直接调用 adapter 的 `imageRequestPricing`/`imageRequestTarget` 与 `stream`，未在 CI 内启动真实 `LlmRuntime` + `dsh-token-meter` 走集成链；真实 Host 走查 T18 覆盖实际加载与压缩路径。
- **真实 Host 走查 T18（本地通过，预发/生产待部署复核）**：2026-12-25 本地 MossWeb 内存模式 + DSH 0.2.3-alpha.3 真实走查通过（evidence/local-host-walkthrough-2026-12-25.txt）；高峰分支用 Node Date 注入，未新建第二条 UI 会话，未接 PG。私有部署发布后仍需复核部署环境菜单/日志/缺 key 文案。
- **路线图编号（已确认）**：`docs/architecture/multi-node-assignment/ROADMAP.md` 原把 v40 预留给 M4；C4 所有者确认本版保持 v40，并已把路线图该条改为 v41。
