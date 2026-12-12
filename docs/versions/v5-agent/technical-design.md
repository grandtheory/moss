# v5 Agent 配置 · 技术设计

- 状态：已按本设计实现（2026-11-30）
- 需求：[prd.md](prd.md)
- 决策：[ADR 0004](../../decisions/0004-agent-config-ownership.md)
- 安全边界：[ADR 0001](../../decisions/0001-security-boundary.md)

## 架构

```text
装配（MossHarness 现在只装 definitions/lookup；SessionModelService 由运行入口或测试装配）
  ├─ AgentDefinitionService      ← AgentDefinitionCatalog + ModelProviderCatalog + AgentDefaults
  ├─ SessionModelService         ← SessionModelSelectionStore + AgentDefinitionService
  │                                  + AgentRuntimeLookup + ModelProviderCatalog
  │                                  + KernelInvalidation
  ├─ SessionAgentRuntimeLookup   ← SessionStore + AgentDefinitionService
  │                                  + SessionModelSelectionStore + ModelProviderCatalog
  ├─ SessionKernelRegistry       implements KernelPort + KernelInvalidation
  └─ DshRuntimeFactory
       ├─ RuntimeLocationLookup（路径）
       ├─ AgentRuntimeLookup（AgentDefinition + 生效模型 + Provider）
       ├─ ModelProviderCatalog（构建期内置只读目录）
       ├─ DshSessionPatch（生成 per-principal patch）
       └─ DshRuntime（initialize 生效模型 + resume）

PG stores（v3 风格）
  ├─ JdbcAgentDefinitionCatalog
  └─ JdbcSessionModelSelectionStore
内存 stores（harness）
  ├─ InMemoryAgentDefinitionCatalog
  └─ InMemorySessionModelSelectionStore
```

> K1 不新增管理入口，所以 `MossHarness` 不构造 `SessionModelService`；它随运行入口
> （K5）或测试装配。测试 `AgentConfigurationTest` 与真实装配使用同一组构造器。

- `domain` 只放 `AgentDefinition`、`ModelProvider`、`ModelSelection` 与校验；不接触 DSH、YAML、JDBC。
- `application` 负责“默认值/生效选择/越权/校验顺序”，通过端口取数据；不生成 patch。
- `adapters/dsh` 只把已解析的配置渲染成 DSH patch、把生效模型放进 `initialize`；不做归属判断。
- `adapters/postgres` 只存 `(tenant, principal, agent)` 与 `(session)` 的事实。
- K1 的 kernel 装配点在 `harness` 模块，把 `DshSettings` 的全局 provider/model 变成 `AgentDefaults`，并构造内置 Provider 目录；`MossHarness` 本身不装配 `SessionModelService`，后者由 K5 入口或测试装配。

### 模型切换的数据流

```text
SessionModelService.select(context, B)
  → 校验 provider/model/effort 在全局目录内
  → SessionModelSelectionStore.save(sessionId, B)
  → KernelInvalidation.invalidate(sessionId)      // 只递增 generation，不打断在途轮次
  → 返回 B

下一次未被 busy 拒绝的 TurnService.run
  → SessionKernelRegistry.prompt
      → runtimeGeneration != desiredGeneration
      → 关闭旧 Runtime
      → DshRuntimeFactory.start
          → SessionAgentRuntimeLookup: override B 或 Agent 默认
          → DshSessionPatch + initialize(provider=B)
          → session/resume 同一 session
```

- 当前在途轮次继续用旧 Runtime；`invalidate` 不关闭在途进程。注册表在关闭旧 Runtime 前检查
  `KernelRuntime.isBusy()`：有在途轮次时保留进程，让本轮 `begin` 按 busy 语义拒绝，不打断当前回答。
- `isBusy()` 为真、但 `begin` 前旧轮次刚好结束的窗口内，`begin` 会成功：本轮按旧 Runtime/旧模型执行，
  但 generation 不推进（`startedForDesired=false`），下一次 prompt 仍会重启到 B。`busyKeptRuntimeNeverAdvancesGeneration` 固定这一行为。
- 新一轮启动时 DSH `initialize` 用新 provider/model，`session/resume` 恢复同一 session；DSH 把 initialize 的路由记入 session 记录。
- Moss 的 `session_model_selections` 是“用户意图”；DSH session 记录是“执行事实”。K1 没有第二个客户端，每次新 Runtime 启动都以 Moss 意图重新 initialize，不依赖 DSH 恢复选择。
- 显式 `select` 总是 save + invalidate（即使与当前默认值相同）：Agent 默认配置变更后同样选择也能强制下一轮重启；旧选择失效时也能直接改到合法值。

## 数据模型

### 领域对象

```java
public record ModelSelection(
        String providerId,     // 非空
        String modelId,        // 非空
        String reasoningEffort // 可空；空 = 适配器默认
) {}

public record ProviderModel(
        String modelId,
        String displayName,
        int contextWindow,
        List<String> reasoningEfforts // 可为空；K1 用同名 level → wire 映射
) {}

public record ModelProvider(
        String providerId,     // [a-z][a-z0-9_-]*
        String displayName,
        String api,            // 如 openai-completions
        String baseUrl,        // http/https 绝对 URL
        String apiKeyEnv,      // 可空；环境变量名，不是密钥
        List<ProviderModel> models,
        ProviderCompatibility compatibility // v24.2；默认 STRICT
) {}

public record ProviderCompatibility(
        boolean allowUnsignedThinking // 仅 Anthropic Messages 路由可投影
) {}

public record AgentDefinition(
        String tenantId,
        String principalId,
        String agentId,
        ModelSelection defaultModel,
        String personaPrefix,  // 可空；上限 32 KiB
        String personaSuffix   // 可空；上限 32 KiB
) {}
```

`AgentRuntimeConfig`（`application/port` 的已解析配置，adapter 可见的只读记录）：

```java
public record AgentRuntimeConfig(
        AgentDefinition definition,
        ModelSelection selection,
        ModelProvider provider) {}
```

`AgentDefaults`（application）：

```java
public record AgentDefaults(ModelSelection model) {}
```

校验规则：

- `ModelProvider`：id 只允许小写字母/数字/`_`/`-`；`baseUrl` 是 http/https 绝对 URL；`models` 非空、id 唯一；`reasoningEfforts` 不重复、非空白。`compatibility` 为空时按 `STRICT`；`allowUnsignedThinking` 只在 `api=anthropic-messages` 时投影为 pi-ai 的 `compat.allowEmptySignature`，真 Claude 不能打开。
- `AgentDefinition`：三个 id 非空；`defaultModel` 非空；persona 拒绝 NUL 与除 `\n`/`\t` 外的控制字符；UTF-8 字节不超过 32 KiB（每个字段）。
- `ModelSelection`：provider/model 非空；effort 空白归一为 null。
- Agent 不能设置 `baseUrl`、`apiKeyEnv`、`api`；这些只在全局 `ModelProvider`。

### PostgreSQL（Flyway V2）

```sql
CREATE TABLE agent_definitions (
    agent_id          TEXT PRIMARY KEY,
    tenant_id         TEXT NOT NULL,
    principal_id      TEXT NOT NULL,
    provider_id       TEXT NOT NULL,
    model_id          TEXT NOT NULL,
    reasoning_effort  TEXT,
    persona_prefix    TEXT NOT NULL DEFAULT '',
    persona_suffix    TEXT NOT NULL DEFAULT '',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT agent_definitions_persona_prefix_len CHECK (octet_length(persona_prefix) <= 32768),
    CONSTRAINT agent_definitions_persona_suffix_len CHECK (octet_length(persona_suffix) <= 32768),
    FOREIGN KEY (tenant_id, principal_id, agent_id)
        REFERENCES agents (tenant_id, principal_id, agent_id)
);

CREATE TABLE session_model_selections (
    session_id        TEXT PRIMARY KEY REFERENCES sessions (session_id) ON DELETE CASCADE,
    provider_id       TEXT NOT NULL,
    model_id          TEXT NOT NULL,
    reasoning_effort  TEXT,
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

- 不新增 provider 表；K1 的 Provider 目录是构建期内置只读目录，新增 Provider 需要发版（见开放问题 Q2）。
- 没有定义行 = 使用 `AgentDefaults`；不 backfill 旧 Agent。
- 重复执行 Flyway migrate 不重复应用 V2；V1 不动。

## 接口

### 端口（application/port）

```java
public interface AgentDefinitionCatalog {
    Optional<AgentDefinition> find(String tenantId, String principalId, String agentId);
    void save(AgentDefinition definition); // 只允许更新已存在的 agent
}

public interface ModelProviderCatalog {
    List<ModelProvider> list();
    Optional<ModelProvider> find(String providerId);
}

public interface SessionModelSelectionStore {
    Optional<ModelSelection> find(String sessionId);
    void save(String sessionId, ModelSelection selection);
}

public interface AgentRuntimeLookup {
    Optional<AgentRuntimeConfig> find(String sessionId);
}

public interface KernelInvalidation {
    /** 下一次 prompt 必须重新启动 Runtime；不打断在途轮次。 */
    void invalidate(String sessionId);
}
```

### 应用服务

```java
public final class AgentDefinitionService {
    AgentDefinition find(SessionScope scope);
    AgentDefinition find(TenancyContext context);
    AgentDefinition update(TenancyContext context, AgentDefinition definition);
}

public final class SessionModelService {
    ModelSelection current(TenancyContext context);
    ModelSelection select(TenancyContext context, ModelSelection selection);
}
```

- `find(TenancyContext)`：先校验 `TenancyRules.requireRoutable` 与 `requireSessionScope`；查 `AgentDefinitionCatalog`（无行则 `AgentDefaults` + 空 persona），并校验默认模型。
- `find(SessionScope)`：只读取定义，不校验 TenancyRules 与默认模型；启动路径的归属由 `SessionRuntimeLocator` 校验，生效选择由 `AgentRuntimeConfig` 校验，使合法的 Session override 不被失效默认值挡住。
- `update`：同样校验两个 TenancyRules；`definition` 的 `(tenant, principal, agent)` 必须与 `TenancyContext` 一致；校验 provider/model/effort；只 upsert，不创建新 Agent。
- `select`：校验 `TenancyRules.requireSessionScope` 且 Session 未结束；校验 provider/model/effort 在目录内；总是 save 后调用 `KernelInvalidation.invalidate`。
- 错误：越权抛 `TenancyAccessException`；配置非法抛 `IllegalArgumentException`。存储层端口只承诺 `RuntimeException`：PG 适配器抛 `PersistenceException`，内存实现抛 `IllegalStateException`。都在启动 Runtime 之前。

### 应用适配

```java
public final class SessionAgentRuntimeLookup implements AgentRuntimeLookup {
    // SessionStore.find(sessionId)
    // → definition = AgentDefinitionService.find(session.scope())
    // → selection = SessionModelSelectionStore.find(sessionId).orElse(definition.defaultModel())
    // → provider = ModelProviderCatalog.find(selection.providerId())；缺失 → IllegalStateException
    // → AgentRuntimeConfig 构造时校验 model/effort 属于 provider；不合法 → IllegalArgumentException
}
```

### DSH 适配器

`DshRuntimeFactory` 构造器改为：

```java
DshRuntimeFactory(
    DshSettings settings,
    RuntimeLocationLookup locations,
    AgentRuntimeLookup agentRuntimes,
    ModelProviderCatalog providers,
    WorkspaceFiles workspaceFiles,
    DshProcessLauncher launcher)
```

`start(sessionId)` 顺序：

1. `locations.locate(sessionId)`；
2. `agentRuntimes.find(sessionId)`（缺配置 = 启动失败）；
3. `workspaceFiles.provision(location)`；
4. `DshSessionPatch.write(location.patchFile(), DshSessionPatch.render(location, config, providers.list()))`；
5. patch 644；
6. `DshRuntime.start(settings, location, config, sessionId, launcher)`。

`DshSessionPatch` 生成内容（顺序固定）：

```yaml
- id: session-persistence-jsonl
  config:
    root: '<sessions>'
- id: storage-json
  config:
    root: '<storages>'
- id: llm-pi-ai
  config:
    providers:
      <providerId>:
        displayName: '<name>'
        api: '<api>'
        baseURL: '<baseUrl>'
        apiKeyEnv: '<env>'
        models:
          - id: '<modelId>'
            name: '<displayName>'
            contextWindow: <int>
            reasoningEfforts:   # 目录有才写
              <level>: <level>
- id: agent-default-model
  config:
    provider: '<providerId>'
    model: '<modelId>'
    reasoningEffort: '<effort>'   # 有才写
- id: system-prompt
  config:
    personaPrefix: '<prefix>'
    personaSuffix: '<suffix>'
```

- 所有字符串用 YAML 双引号转义（`\`、`"`、换行、tab、控制字符），不拼接裸 YAML。
- `llm-pi-ai` 写全目录，避免和 profile 里的小米配置形成部分覆盖。
- persona 只走 `system-prompt` 的 prefix/suffix；不暴露 `complete`、`includeHarnessIdentity`，Agent 不能关闭身份/安全段。
- patch 路径仍是 `<principal>/session-root.patch.yml`，同一 scope 的 open session 共用；K1 的 `sessions_one_open` 保证每个 scope 只有一个 open session。多 Agent/多会话并发前要改成 per-session 路径。

`DshRuntime.start(settings, location, config, sessionId, launcher)`：

- `environment(location, config.provider(), source)`：继承白名单不变；用 `config.provider().apiKeyEnv()` 注入密钥；`HOME/TMPDIR/DSH_HOME/npm_config_cache` 仍来自 location（`settings` 不再参与环境构造）。
- `initialize` 的 `provider/model` 取 `config.selection()`；`reasoningEffort` 非空才写。
- `session/resume(sessionId)` 不变；DSH 把 initialize 路由记录为 Session selection。

### 注册表

`SessionKernelRegistry implements KernelPort, KernelInvalidation`：

```java
private final Map<String, Long> desiredGenerations = new ConcurrentHashMap<>();
private final Map<String, Long> runtimeGenerations = new ConcurrentHashMap<>();

public void invalidate(String sessionId) {
    desiredGenerations.merge(sessionId, 1L, Long::sum);
}
```

`prompt(prompt)` 的启动/占用段按 session 串行（admission lock），一轮执行时不持锁：

```java
synchronized (lockFor(sessionId)) {
    long desired = desiredGenerations.getOrDefault(sessionId, 0L);
    KernelRuntime existing = runtimes.get(sessionId);
    Long started = runtimeGenerations.get(sessionId);
    if (existing != null && (!existing.isAlive() || started == null || started != desired)) {
        if (existing.isAlive() && existing.isBusy()) {
            // 在途轮次还在跑：保留 Runtime，让 begin 按 busy 拒绝本轮
        } else {
            closeRuntime(sessionId, existing);
            runtimeGenerations.remove(sessionId);
        }
    }
    runtime = runtimes.computeIfAbsent(sessionId, factory::start);
    runtime.begin(runId, observer);        // busy 时抛 IllegalStateException，不关闭
    // 只有本次确实新建/重启了 Runtime（startedForDesired）才登记 generation；
    // “保留在途 Runtime”与 busy 失败都不能把 desired 记到旧进程上。
    if (startedForDesired) {
        runtimeGenerations.put(sessionId, desired);
    }
}
runtime.prompt(prompt);                    // 锁外执行整轮
```

- `KernelRuntime.isBusy()` 由 DSH 的 `TurnBridge` 提供（已 begin、未收口）；这是“不打断在途轮次”的判据，单靠“有人调用 prompt”不够。
- `shutdown(sessionId)` 移除 `runtimeGenerations` 与 `desiredGenerations`；admission lock 只在 `close()` 统一清空（持锁 prompt 尚在启动时移除锁对象会让并发 prompt 不再串行）。会话结束路径接入入口后由入口调用 `shutdown`，K1 的 CLI 不调用。
- 不新增线程、不主动关闭空闲 Runtime；K4 再做 idle reaper。

### CLI/管理面

- 本单元不新增 CLI/HTTP。`MossHarness` 参数不变；`--provider/--model` 用于构造内置 Provider 描述与 `AgentDefaults`。
- K1 harness 只装配内置 `xiaomi` Provider；默认命令下 `--provider` 非 `xiaomi` 时启动前拒绝，避免把其它 provider 的密钥发往小米端点；`--dsh-command` 注入不受此限（保持 v2 的任意 provider 行为）。
- `AgentDefinitionService.update` 与 `SessionModelService.select` 就是未来 K5 入口调用的应用服务。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | 领域对象、端口、V2 迁移、内存/PG stores、契约测试 | A2、A7 |
| 2 | Provider 目录、`DshSessionPatch`、按 Agent 默认配置启动、MossHarness 装配 | A1、A3、A5 |
| 3 | Session 模型选择服务、注册表 generation、重启+resume | A4、A6 |
| 4 | 真实 DSH/预发验证、文档回写、ADR | A8、A9 |

每期结束都能构建；第 1 期起旧 CLI/PG/隔离测试保持通过。

## 开放问题

1. **Q1**：K1 的 reasoning effort 只做“同名 level → 同名 wire”映射，够不够？（当前倾向：够；小米不声明 effort，未知 effort 拒绝；以后在 Provider 描述里加 wire 映射。）
2. **Q2**：Provider 目录 K1 是构建期内置只读目录，还是进 PG？（当前倾向：K1 用构建期内置只读目录，新增 Provider 需发版；需要租户自定义时再迁 PG/管理面。）
3. **Q3**：Agent 默认配置更新后，已启动的 Runtime 是否要主动重启？（当前倾向：不主动；只影响之后启动的 Runtime；用户可用 Session 模型选择强制下一次重启。K4 有生命周期后再统一。）
4. **Q4**：Moss 的 Session 选择与 DSH session 记录谁优先？（当前倾向：Moss 是用户意图，恢复时以 Moss 重新 initialize；K1 没有第二个客户端，不做双向同步。）
5. **Q5**：换模型时当前轮正在跑，怎么保证不打断？（当前倾向：`invalidate` 只递增 generation；下一次 prompt 才关旧 Runtime；当前轮继续用旧模型。）
6. **Q6**：真实 DSH 切换验证需要第二个可用模型/密钥；只有一个模型时怎么记？（当前倾向：T9 记为“部分/未执行”，不冒充通过；用脚本化 DSH 覆盖路由与 resume。）
