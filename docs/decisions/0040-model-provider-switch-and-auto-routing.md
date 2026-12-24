# 0040 · 模型 Provider 双路由与「自动」错峰路由

- 状态：已接受（2026-12-24；第 6 关审计修订同日）
- 日期：2026-12-24
- 相关：[ADR 0019](0019-mimo-anthropic-messages-endpoint.md)（MiMo Anthropic 端点与双投影同步）、[ADR 0001](0001-security-boundary.md)（安全边界）

## 背景

Moss 目前只内置 Xiaomi MiMo 一个 provider（`mimo-v2.6-flash`）。两个问题叠加：

1. MiMo V2.6 Flash 在对话累计 ≥5 张图片后会返回更早图片的内容（上游缺陷，无官方修复）；DeepSeek V4.1 Flash 原生支持图片输入，且智力评价更高。
2. DeepSeek V4.1 Flash 有峰谷价：北京时间周一至周五 09:00–12:00、14:00–18:00（不含中国法定节假日）为高峰，单价是 MiMo 的 2 倍输出；非高峰为高峰 50%。MiMo 无峰谷价。

需要让用户可以在会话里选择「自动 / DeepSeek V4.1 Flash / MiMo V2.6 Flash」，并让「自动」按 DeepSeek 峰谷时段在 MiMo 与 DeepSeek 间路由。

候选方案：

- A. 只在 Host 启动时按当前时段解析默认 provider：无法在同一会话跨时段切换，也无法让用户看到「自动」这个稳定选项。
- B. 每次模型调用按当前时间路由：长轮次跨过 12:00/18:00 会在轮内切换 provider，影响前缀缓存与思考块回放。
- C. 在本地起 Anthropic 兼容代理，由代理按时段转发：多一个进程与密钥注入点，且无法感知 DSH 的「轮」边界。
- D. 在 DSH 的 LLM seam 注册一个 Moss 自有的「自动」provider（`moss/auto`），由它在**每轮开始时**解析目标 provider，并在该轮内固定；真实 provider 仍是两个标准的 pi-ai 路由（`xiaomi`、`deepseek`）。

## 决定

采用 **D**，并把 DeepSeek 作为第二个内置 provider：

- 两个真实 provider：`xiaomi`（`mimo-v2.6-flash`）与 `deepseek`（`deepseek-flash`），都走 Anthropic Messages 端点；DeepSeek 端点为 `https://api.deepseek.com/anthropic`，密钥环境变量 `DEEPSEEK_API_KEY`，并开启 pi-ai 的 `compat.allowEmptySignature: true`（DeepSeek 要求回传 thinking 块且不校验空签名）。
- 「自动」是第三个可选模式：provider id `moss`，model id `auto`，显示名「Moss / 自动」。它由 Moss Host 插件 `moss-model-router` 在 DSH `llm` seam 以正常 `LlmAdapter` 注册，不写进 `llm-pi-ai` 的 providers（避免与其路由冲突），也不 fork DSH / pi-ai。适配器补齐 DSH `LlmAdapter` 的 `imageRequestPricing`（返回 `undefined`）与 `imageRequestTarget`（保持归一化图片尺寸与字节预算），因为 `LlmRuntime` 直接调用这两个方法且无空值保护。
- 路由规则：北京时间（UTC+8）；高峰 = 周一至周五 `[09:00, 12:00)`、`[14:00, 18:00)` 且非中国法定节假日，走 MiMo；其余时间（工作日窗口外、周末、法定节假日）走 DeepSeek。`CN_HOLIDAYS` 在插件内单一维护，写死 2026、2027 国务院办公厅公告日期，**不动态维护**、不在线拉取；周末固定非高峰，未列入日期按工作日时段规则处理（以后漏补年份仍可正常判定）。
- 判定粒度：监听 DSH `session/event` 的 `turn/start`，在每轮开始时解析一次目标并写入按 sessionId 索引的内存表（默认不打印日志）；第一次实际进入自动流时打印一行解析结果；`turn/end` 清理。只要该轮仍选中「自动」，跨 12:00/18:00 不切换；下一用户轮重新判定。手动切换沿用 DSH stock `selectModel` 语义：会话选择立即持久化，DSH 在每个模型 step 读取新选择，故不承诺在途轮次完全不受影响。
- 默认模式与选择语义沿用 DSH stock：初始默认 `moss/auto`；DSH Web 显式选择后会话选择持久化，并在后台更新默认供后续新会话使用；Moss CLI/SDK 内置 `SessionModelService.select` 只保存会话选择、不更新部署默认；已有其他会话保留各自选择。
- 缺目标 provider 密钥时显式失败（`MISSING_CREDENTIAL`）并把文案替换为界面定稿的中文提示（自动非高峰 DeepSeek、自动高峰 Xiaomi、手动 DeepSeek、手动 Xiaomi），不静默回退另一家；缺 key 由运行时插件报错，不在 Host 启动时因缺单把 key 拒绝启动。
- 两处投影同步：真实 provider 的 `displayName`/`api`/`baseURL`/`apiKeyEnv`/兼容声明/模型 id/名称/上下文窗口在 `web/src/cordis.patch.yml` 与 `core/harness/.../StaticModelProviderCatalog` 一致，且都不自定义 `reasoningEfforts`（DSH 继承 pi-ai 内置推理元数据，Web stock 菜单显示推理等级行；Moss Java 目录 `reasoningEfforts` 为空，CLI/SDK 仅用默认 effort）；自动模式履行同一投影契约（Web 默认 `moss/auto` + 插件行；Java 目录含 `mossAuto`、`DshSessionPatch` 跳过 `llm-pi-ai` 但插入 `moss-model-router`）。`install-profile.mjs` 安装同一份插件源码（Maven 构建把它复制进 adapter 资源，保持单一来源），并为 `compaction-basic` 写入覆盖 `moss/auto`、`deepseek/deepseek-flash`、`xiaomi/mimo-v2.6-flash` 三项的压缩策略，保留既有预算。
- `HostEnvironment.scrub` 允许 `XIAOMI_API_KEY` 与 `DEEPSEEK_API_KEY` 通过；其它 `*_API_KEY`/`SECRET`/`TOKEN` 继续剥离。生产/预发部署 workflow 新增必需 secret `PROD_DEEPSEEK_API_KEY` / `STAGING_DEEPSEEK_API_KEY` 并渲染 `DEEPSEEK_API_KEY`；`PROVIDER`/`MODEL` 可选（留空由 portal 默认 `moss`/`auto` 推导），不再写死 `MOSS_API_KEY_ENV`；生产出口把 `deepseek.com` / `api.deepseek.com` 纳入直连。

## 理由

- **A 否**：Host 启动时解析既无法覆盖长运行会话的时段变化，也没有稳定的「自动」选项可展示。
- **B 否**：「自动」的语义是省钱且可预期；轮内切换会让同一轮的工具循环突然换模型，丢失前缀缓存并可能触发思考块回放差异；每轮开始时冻结更符合用户直觉。
- **C 否**：本地代理需要额外监听端口与密钥注入路径，且没有 DSH 的 turn 概念；还要自行处理 Anthropic 协议的细节。
- **D 的代价可控**：只依赖 DSH 公开的 `llm.registerAdapter`、`llm/stream` 与 `session/event` 接缝；不是内核补丁。路由适配器在内部通过 `ctx.llm.prepareCall` 调真实 provider，并补齐 `imageRequestPricing`/`imageRequestTarget` 默认方法。历史 assistant 的 replay 处理：自动历史在同一目标（`replayState.response.provider/model` 等于当前目标）保留完整 replayState；自动历史跨目标剥离 replayState；手动历史在生产路径由 DSH `forAdapter` 先剥离、直接 adapter 边界也剥离；剥离后由 pi-ai 的 `foreignAssistant` 按 provider-neutral 历史处理（reasoning 转为无签名 thinking、tool-call id 保留），两端 `allowEmptySignature` 允许空签名 thinking 回传。
- **DeepSeek 走 Anthropic Messages**：与 [ADR 0019](0019-mimo-anthropic-messages-endpoint.md) 同一条集成路径，不需要新的协议适配；`allowEmptySignature` 是 DeepSeek 端点「不回验签名但必须回传 thinking 块」契约的直接投影。
- **缺 key 显式失败**：自动/手动选中的 provider 不可用时回退会改变计费与用户预期，也掩盖部署缺失；显式失败更可查。

## 后果

- `web/src/cordis.patch.yml` 与 Java 内置 Provider 目录仍是同一事实的两处投影，新增 provider/更改端点必须同改并过 `StaticModelProviderCatalogTest`。
- 新会话初始默认从 MiMo 变成「自动」；DSH Web 显式选择会更新后续新会话默认（stock 行为），CLI/SDK 显式选择只影响本会话；私有部署必须同时配置 `XIAOMI_API_KEY` 与 `DEEPSEEK_API_KEY`，否则需要相应 provider 的轮次按定稿文案报错。
- Web 模型菜单保留 stock 推理等级 UI：DeepSeek/MiMo 因继承 pi-ai 内置元数据会显示「推理等级 / Default」行与触发器 `· Default`，自动行无；显式切换路由时 DSH stock 会在下一步插入 `model changed` context notice（含原始 `provider/model` id），本版不改这些 stock 文案。
- 缺某把 key 时，stock `llm-pi-ai` 会从模型目录隐藏该 provider 行；「自动」行始终显示；已保存选择对应行被隐藏时，stock 触发器回退「请选择模型」。
- 自动模式的真实 provider 解析结果只进 Host 日志（不含密钥），不出现在模型菜单 UI；排障需看日志。每轮只在实际进入自动流时记录一次。
- 节假日表写死 2026/2027 且不做动态维护；周末固定非高峰；未列入日期按星期/时段规则判定，漏补新年份不导致功能失效。
- 跨 provider 切换或从手动切到自动时，旧目标的 replayState 不被复用；文本与工具调用保留，thinking 以无签名方式由 pi-ai foreign 转换或同目标空签名回传。
- 部署 workflow 缺少任一模型 key secret 会在渲染阶段失败；生产出口把 DeepSeek 域名直连，避免模型请求经境外节点绕行。
- DSH / pi-ai 升级时需复核 `llm.registerAdapter`、`llm/stream`、`session/event`、`LlmAdapter` 默认方法（`imageRequestPricing`/`imageRequestTarget`）与 `selectModel` 语义是否与插件假设一致。
