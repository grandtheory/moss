# v2 技术设计：真实 DSH 接入

## 1. 模块与依赖

```text
application/port/RuntimeLocationLookup.java   会话 → 绝对路径
application/SessionRuntimeLocator.java        SessionStore + TenantStore + PrincipalStore
                                              + WorkspaceStore + AgentCatalog
application/port/WorkspaceFiles.java          规划：v4 接管目录创建与权限

adapters/dsh/
  DshSettings.java       版本、profile、provider、model、共享 DSH_HOME、超时、密钥变量名
  DshRuntime.java        子进程 + JSON-RPC 事件分发 + 环境/关闭
  JsonRpcConnection.java 换行分隔的 JSON-RPC 2.0
  JsonRpcException.java / JsonRpcTimeoutException.java
  TurnBridge.java        事件 → TurnResult
  DshKernelRuntime.java  KernelRuntime 实现
  DshRuntimeFactory.java KernelRuntimeFactory 实现，写 sessions patch
```

依赖方向不变：`adapters/dsh` → `application` → `domain`；不依赖 harness。

## 2. 启动上下文

`KernelRuntimeFactory.start(sessionId)` 只有 sessionId，不足以决定 cwd。v2 **不改这个签名**，新增：

```java
public interface RuntimeLocationLookup {
    Optional<RuntimeLocation> locate(String sessionId);
}

public record RuntimeLocation(
        String tenantId, String principalId, String workspaceId,
        Path workspaceRoot, Path sessionsRoot, Path tmpRoot, Path patchFile) {
}
```

`SessionRuntimeLocator` 从 `SessionStore` 取 scope，校验租户/Principal/Workspace/Agent
全部 active 且归属一致，再按存储根拼路径：

```text
<storageRoot>/tenants/<t>/principals/<p>/
  workspace/                 ← cwd
  sessions/                  ← 通过 --patch 覆盖 DSH 的 session root
  storages/                  ← 通过 --patch 覆盖 DSH 的 KV 存储根
  tmp/                       ← TMPDIR
  session-root.patch.yml     ← 每 Principal 的 patch 文件
```

v2 创建目录并写 patch 文件，不 chown、不改 mode；UID 隔离是 v4。patch 的行 id
`session-persistence-jsonl` 与 `storage-json` 对应 dsh-base / `moss-poc`；
其它 profile（如 `sdk-minimal`）行 id 不同，v2 不保证隔离，需单独适配。

## 3. 进程模型

- 一个 Moss Session 一个 DSH 子进程；`SessionKernelRegistry` 保证复用与摘除。
- **共享 DSH_HOME**：`DshSettings.baseHome`（默认 `~/.config/moss/dsh-poc`），
  profile 位于 `<baseHome>/profiles/<profile>`。不把 profile 复制到每个 Principal。
  **共享 DSH_HOME 只用于开发/单机，不是隔离边界**；生产目标是每 Principal 私有
  `.dsh-home`（v4）。服务用户必须对该目录可写：`npm` 要写 `<baseHome>/npm-cache`，
  内置 profile 首次启动也要在 `<baseHome>/profiles` 下自建。
- **受支持的 profile**：`moss-poc`（自定义，xiaomi/MiMo）与内置 `sdk`
  （deepseek-official，`DEEPSEEK_API_KEY`），两者都是 `dsh-base + dsh-sdk-app`，
  本适配器的 patch 行 id 才对得上。启动前读取 profile 的 `package.json`，
  bundle 必须含 `dsh-sdk-app`。`acp`/`web`/`headless` 是别的协议；`sdk-minimal`
  虽是 JSON-RPC，但持久化条目 id 是 `sessions`，暂不支持，一律拒绝。
  内置 `sdk` 尚无目录时允许由 DSH 自动初始化。
- 启动命令：`npx -y @deepseek-ai/dsh@<version> --profile <profile> --patch <patchFile>`；
  测试用 `commandOverride` 替换。
- 子进程环境先清空，再继承白名单：`PATH`、`HOME`、`LANG`、`LC_ALL`、`TERM`、`TMPDIR`；
  随后 `HOME` 指向 Principal 根、`TMPDIR` 指向 `tmp/`、`DSH_HOME` 指向共享 baseHome，
  并按变量名注入密钥。
- stdout 由读线程逐行解析 JSON；stderr 单独读取，按密钥值脱敏后写日志。
- 启动顺序：`initialize` → 尝试 `session/resume`（无历史时忽略错误）→ 等待第一轮。
- 关闭：发 `shutdown` → 关连接 → `destroy()` → 宽限期内未退则 `destroyForcibly()`；
  关闭前与关闭时都抓一次 `descendants()` 快照并强制清理。

## 4. JSON-RPC 协议

- 帧格式：一行一个 JSON 对象（`\n` 分隔），不是 `Content-Length`。
- 请求：`initialize`、`session/prompt`、`session/resume`、`session/query`、`shutdown`。
- 握手参数：

```json
{"cwd": "<workspaceRoot>", "approvalRequests": false,
 "provider": "<provider>", "model": "<model>",
 "capabilities": {"userQuestions": false}}
```

- 一轮：

```json
{"sessionId": "<sessionId>",
 "contentBlocks": [{"type": "text", "text": "<prompt>"}]}
```

- 压缩：`session/query` + `contentBlocks:[{type:text,text:"/compact"}]`；以
  `compaction/end` 为准，`session.query.completed` 作为 2s 兜底。兜底在宽限期
  结束时复检：若期间已出现 `compaction/*`，就继续等 `compaction/end`；
  每次压缩开始前清理上一次可能残留的标记。
- 无单轮 cancel：超时/Stop 一律 `shutdown`；下一轮新进程启动时尝试 `session/resume`。

## 5. 事件映射

DSH 通过 `session.event` 通知推送事件，`data.turn` 标识轮次。

| 事件 | v2 处理 |
|---|---|
| `turn/start` | 记录当前轮次，只有此后的事件才归属本轮 |
| `assistant/message` | 拼接 `content[].type=text` 的正文；累计 `usage` 的 input/output 桶 |
| `tool/call` / `tool/result` | 忽略 |
| `turn/end` + `reason.kind=completed` | `TurnResult.FINISHED` |
| `turn/end` + `aborted` / `blocked` / `max-tokens` / `forked` | `TurnResult.ABORTED` |
| `turn/end` + `interrupted` | `TurnResult.INTERRUPTED` |
| `turn/end` + `error` | `TurnResult.FAILED`，原因取 `reason.error.message`（兼容 `reason.message`） |
| 未知 kind | `TurnResult.FAILED` |

终态只收口一次；新一轮必须收到自己的 `turn/start`，且 `turn/end` 的 `data.turn`
必须与本轮一致。resume 重放或缺轮次号的终态一律丢弃，避免误收口新轮。

## 6. 超时、中断、崩溃

- `initialize` 与每次请求都有请求超时（默认 60s）。
- 一轮的总体超时由 `TurnService` 控制；超时后调用 `KernelPort.shutdown`。
- 子进程崩溃：stdout EOF → 所有 pending 请求失败 → `onClosed` 把在途轮次收口为
  FAILED（不必等 TurnService 超时）。注册表在下一轮复用前检查 `isAlive()`
  （已关闭 / JSON-RPC 连接已 EOF / 进程已退出，三者任一即视为死），
  死 Runtime 先摘除再重启，不会让下一轮白失败。
- `session/resume` 只忽略 DSH 明确的 `session "<id>" not found`（没有持久化历史）；
  超时、连接关闭、格式不兼容、被占用等拒绝一律让启动失败，并保留原始原因。
- 中断：`TurnService` 与超时一致地关闭 Runtime。
- 关闭 Runtime 时，在途轮次与压缩都会以失败收口，调用方不会挂到自身超时；
  回调抛异常不会阻止进程/子进程清理。
- 上述路径已在本机真实进程上验证：同 Runtime 多轮、跨进程 resume、真实
  `/compact`、以及强杀子进程后下一轮重启并 resume。

## 7. 配置与密钥

```text
DshSettings(
  version, profile, provider, model, baseHome,
  apiKeyEnvName, requestTimeout, shutdownGrace, commandOverride)
```

默认值：version `0.2.3-alpha.2`、profile `moss-poc`、baseHome `~/.config/moss/dsh-poc`、
requestTimeout 60s、shutdownGrace 10s。

- 真实启动前校验 profile 的 bundle（见 §3）；内置 `sdk` 允许自动初始化。
- 密钥只从显式命名的环境变量取，注入子进程；不写日志、不进 `TurnResult`。
  `--api-key-env` 必须与目标 profile 的 `apiKeyEnv` 一致，否则 DSH 找不到 key。
  内置 `sdk` 只挂了 deepseek-official，必须同时传
  `--provider deepseek-official --api-key-env DEEPSEEK_API_KEY`；默认的
  `xiaomi`/`XIAOMI_API_KEY` 只适用于 `moss-poc`。
- 环境白名单额外放行代理变量；`npm_config_cache` 指向共享 baseHome 下的缓存目录，
  避免 HOME 按 Principal 隔离后每个 Principal 重新下载 DSH。
- `commandOverride` 供测试注入脚本化假进程；此时跳过 profile 与 key 检查。
- 审批请求在 v2 没有 UI，一律以 JSON-RPC error 拒绝（fail-closed）。

## 8. CLI

```bash
java -cp <classpath> io.github.grandtheory.moss.harness.MossHarness \
  --tenant t_default --account acct_alice \
  --storage-root /tmp/moss \
  --dsh-home ~/.config/moss/dsh-poc \
  --provider xiaomi --model mimo-v2.6-flash \
  "你好"
```

- 参数（不是环境变量）：`--tenant`、`--account`、`--storage-root`、`--dsh-home`、
  `--dsh-version`、`--dsh-profile`、`--provider`、`--model`、`--api-key-env`、
  `--dsh-command`、`--prompt`。
- 成功打印正文，退出 0；失败在 stderr 打印 `status=` 与原因，退出非 0。
- 仍用内存 stores（v3 换 PG）；每次进程退出状态丢失，这是 v2 的已知边界。

## 9. 与 v1 的兼容

- `KernelPort` / `KernelRuntime` / `KernelRuntimeFactory` 不变。
- `SessionKernelRegistry`、`TurnService` 不变。
- 新增 `RuntimeLocationLookup` 与 `SessionRuntimeLocator`；v1 的测试保持通过。

## 10. 未决

- `TurnResult.Usage` 只有 input/output；cache 桶在 v3 账本再扩。
- 真实 DSH 0.2.3 的 `session/prompt` 应答时机已按“先 ack、事件后到”测试，并已在本机真实一轮中验证。
- 共享 DSH_HOME 的 `storages/` 已按 Principal patch；office 输出等其它可写状态未逐一隔离。
- 空闲期子进程崩溃后，注册表在下一轮启动前摘除死 Runtime，不会白失败一轮。
- DSH 版本升级策略：单独交付单元，适配器内做能力探测或版本断言。
- 瘦运行时（v5 候选）：`@deepseek-ai/dsh` 把全部 profile 与实验插件声明为普通依赖
  （安装约 1.4G），换 profile 只改运行时加载、不改下载。部署期候选是私有镜像预装 +
  最小 profile，必要时自建 launcher 裁剪 office/语音；不在 v2 内处理。
- 工具面基线（v2.1）：`moss-poc` 当前暴露 27 个模型工具，已由真实一轮确认；
  保留全部 27 个（含多智能体与 Office），v2.1 负责把工具面显式固定下来，
  并关闭语音等未挂载的可选能力。
