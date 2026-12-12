# 0019 · MiMo 改走 Anthropic Messages 端点

- 状态：已接受（2026-12-07）
- 相关：[DSH 复用边界](0006-dsh-reuse-boundary.md)、[个人工作台运行模型](0016-personal-workbench-runtime.md)、[DSH Web 产品面](0017-dsh-web-product-surface.md)

## 背景

staging 主会话（Web Host）在 MiMo（`mimo-v2.6-flash`）上反复出现「本轮运行失败 / 正在重试模型请求」，失败码为 `INVALID_TOOL_ARGUMENTS`，参数被拼成：

```text
{"command": "python3 ...", "description": "..."}{}
```

根因在模型厂商的 OpenAI 兼容流：MiMo 把第二个工具调用也标成同一个 `tool_calls[].index`。pi-ai 的 `ensureToolCallBlock` 按 index 归并，于是把第二组 `arguments` 追加到第一个调用后面；因为“已有 id/name 不覆盖”的保护，第二个调用的身份也丢失。随后 pi-ai 解析出非法 JSON，DSH 适配器在 `llm/stream` 之前抛出 `INVALID_TOOL_ARGUMENTS`；该码在默认重试表里，所以表现为无限重试。

在 DSH 接缝（`llm/stream`）上事后修复不可行：适配器已经把两个调用合并、并已判定失败，插件拿不到第二个调用的 id/name。给 pi-ai 打补丁能治根因，但绑定具体版本，DSH 升级后要重新维护。

MiMo 官方另外提供原生 Anthropic Messages 接口，本来就是给 Claude Code 这类客户端用的：

```text
POST https://api.xiaomimimo.com/anthropic/v1/messages
```

它按 Anthropic 的 content block 下发工具调用，每个 `tool_use` 是独立块，不存在 OpenAI 流的 index 归并问题。

## 决定

Xiaomi 路由改用 `anthropic-messages` 协议和 MiMo 的 Anthropic 端点。provider id、模型 id、portal 的 `MOSS_PROVIDER` / `MOSS_MODEL` 都不变；仍通过 DSH 的 `llm-pi-ai` provider 配置，不改变 [ADR 0006](0006-dsh-reuse-boundary.md) 的集成边界。

两个运行面各有一份 provider 投影，必须同时改：

- **portal / Web Host（staging 主会话）**：安装后的 `web/src/cordis.patch.yml`。`DshWebHost` 启动 `dsh web --profile <name>`，不传 `--patch`，这份 YAML 是唯一来源。
- **SDK / CLI / `moss serve`**：`core/harness/.../StaticModelProviderCatalog.xiaomi(...)`。`DshSessionPatch` 从这份 Java 目录渲染每个 Principal 的会话 patch，再以 `--patch` 覆盖 profile 默认值。

```yaml
xiaomi:
  apiKeyEnv: XIAOMI_API_KEY
  api: anthropic-messages
  baseURL: https://api.xiaomimimo.com/anthropic
  models:
    - id: mimo-v2.6-flash
      name: MiMo V2.6 Flash
      contextWindow: 1048576
```

只改一处时的后果：只改 YAML，portal 修好、CLI 仍走 OpenAI 流；只改 Java 目录，CLI 修好、portal 与生产仍会复现本次故障。

## 理由

- **厂商官方兼容层，不是我们自建的兼容代码。** 不需要插件、代理或第三方补丁；协议解析和工具调用格式由 MiMo 自己保证。
- **协议本身没有这个失败模式。** Anthropic 流中每个工具调用有独立 content block index，参数不会跨调用拼接。
- **多轮工具调用可用，且旧会话可继续。** 实测同一轮两个工具调用、工具结果回传、`--session-id` 恢复，以及旧 OpenAI 协议会话在新配置下恢复都正常。
- **可回退。** 改回 `openai-completions` + `/v1` 并重启 Host 即可。

## 证据

实测日期 2026-12-07。直接请求的命令形如 `curl https://api.xiaomimimo.com/anthropic/v1/messages -H "x-api-key: $KEY" -d '{"model":"mimo-v2.6-flash","tools":[...],"messages":[...]}'`；DSH 侧为 `dsh --profile headless --patch <provider 配置> "<需要两次工具调用的任务>"`。

- 直接请求 Anthropic 端点（非流式）返回两个 `tool_use` 块，id 不同、`input` 各自完整。流式返回 thinking 块占 index 0，两个 `tool_use` 分别为 index 1、2，各自的 `partial_json` 都是合法 JSON。
- `dsh --profile headless` 用该 provider 配置跑一轮：同一 assistant 步内两个 `bash` 调用，callId 不同，结果分别为 `a`、`b`；第二个 step 回传两个 `tool_result` 和 thinking 后正常完成；用 `--session-id` 恢复会话再调用一次也正常。
- 同一路径在生产钉住的版本 `dsh-llm-pi-ai 0.2.3-alpha.2` + `pi-ai 1.6.0` 上复跑通过（本地另验 `0.2.3-alpha.3` + `pi-ai 1.8.0`）。
- 用旧 `openai-completions` 配置创建的会话，切换到 Anthropic 端点后 `--session-id` 恢复，仍能继续调用工具并正确引用历史结果。
- `StaticModelProviderCatalogTest` 钉住 Java 侧的 `api`/`baseURL`；新增跨投影断言读取 `web/src/cordis.patch.yml`，与目录值比对；`DshSessionPatchTest` 断言会话 patch 渲染出的协议与端点。

## 影响范围与迁移

- 影响 staging 与生产的所有 MiMo 请求，不只是 Web 入口；发布按 staging → 生产推进。
- 在途 DSH Host 必须重启才会重新安装 profile / 重新渲染会话 patch；重启后新请求即走 Anthropic 协议。
- 旧会话数据不需要迁移：DSH 的会话格式不变，切换协议后历史中的文本与工具调用保留；OpenAI 协议的 thinking 在 Anthropic 适配器里会按“异模型”规则丢弃或降级为 text，不影响会话继续。
- 回退同样需要改两处并重启；已经用 Anthropic 协议写入的会话在回退后按 OpenAI 规则重放，thinking 可能丢失，但工具调用与文本保留。

## 后果

- MiMo 的所有请求从 OpenAI 兼容协议切到 Anthropic Messages 协议；OpenAI 专有的 `reasoning_content` 回传要求由 thinking block 取代。
- MiMo 返回的 thinking 签名为空。pi-ai 默认 `allowEmptySignature=false` 时会把空签名 thinking 降级为普通 text 回放；实测这样多轮流式与恢复都能工作，所以本次不开启该 compat 开关。若将来需要无损回放 thinking，再把它接进 provider 配置。（2026-12-13 已反转，见文末「更新」。）
- usage 由 DSH 归一化为 Moss 的 input/output；Anthropic 的 cache read 等字段不进入 Moss Usage，计费与容量统计口径不变。
- `StaticModelProviderCatalog` 与 `cordis.patch.yml` 是同一事实的两处投影，改一处必须改另一处；测试分别钉住 Java 侧、渲染出的会话 patch，以及两份投影的一致性。
- Xiaomi 同时是 pi-ai 自带 catalog provider，模型条目会继承其 OpenAI compat 字段；当前 Anthropic 适配器只读取 Anthropic 命名字段，所以无害。DSH / pi-ai 升级时需复核这一继承关系，避免新增同名字段后行为漂移。
- Anthropic 端点尚未支持的新模型或新参数，需要等厂商跟进；届时可临时回退 OpenAI 端点。

## 更新（2026-12-13）：开启无签名 thinking 回放

v24.2 起，Xiaomi/MiMo 的 provider 投影显式开启 pi-ai 的 `compat.allowEmptySignature: true`，反转上面「本次不开启」的结论。

触发原因：thinking 被降级成普通 text 回放后，模型在历史里看到的是「上一轮正文复述了思考」，多轮工具会话会把这个格式继续复制到新的正文里。生产会话已确认该现象，另一个 Principal 的会话也复现。开启后，历史 thinking 按 `thinking` block 原样回传，符合 MiMo「signature 不是必需」的 Anthropic 契约。

范围与约束：

- 只对 `api=anthropic-messages` 且 provider 声明 `ProviderCompatibility.UNSIGNED_THINKING` 生效；真正需要签名校验的 Claude 路由保持 `STRICT`。
- 两份投影同步：`web/src/cordis.patch.yml` 与 `StaticModelProviderCatalog`/`DshSessionPatch`。
- 本更新不改变 provider id、模型 id、端点或回退方式。

## 没做什么

- 不修改 pi-ai 或 DSH 上游，不打版本补丁。
- 不引入本地代理、网关或第三方中转。
- 不在 `llm/stream` 增加工具调用修复插件；该方向因修复位置晚于错误判定而被放弃。
- 不改变 Moss 的 provider/model 选择、DSH 会话格式或工具协议。
