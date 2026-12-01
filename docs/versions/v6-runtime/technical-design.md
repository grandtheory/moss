# v6 运行入口与生命周期 · 技术设计

- 状态：实现完成，待审计（2026-11-30）
- 需求：[prd.md](prd.md)
- 复用边界：[ADR 0006](../../decisions/0006-dsh-reuse-boundary.md)
- 入口分层：[ADR 0005](../../decisions/0005-remote-access-boundary.md)
- 安全边界：[ADR 0001](../../decisions/0001-security-boundary.md)

## 架构

```text
MossServe（长驻外壳） / MossHarness（一次性 CLI）
        ↓
MossAssembly（组合根，harness）
  ├─ MossServer
  │    ├─ TenancyService（enter）
  │    ├─ TurnGateway（application）
  │    │    ├─ TenancyService
  │    │    ├─ TurnService → SessionKernelRegistry（KernelPort）
  │    │    └─ SessionService（endSession）
  │    ├─ SessionKernelRegistry（stop/reap/close）
  │    ├─ IdleRuntimeReaper → SessionKernelRegistry.reapIdle
  │    └─ storesHealthy（BooleanSupplier，health 用）
  ├─ stores（PG / 内存）
  └─ DshRuntimeFactory → DSH SDK stdio
```

分层职责：

- `application`：`TurnGateway` 只做“入口身份 → 一轮/停止/结束”的用例编排；不接触 DSH 进程、YAML、JDBC。`SessionKernelRegistry` 继续拥有 Runtime 注册表，本单元只补 idle 时间戳、`stop` 与 `reapIdle`。
- `adapters/dsh`：只把 `stop` 翻译成“先收口在途轮次为 STOPPED，再关闭进程”；不做归属判断。
- `harness`：`MossAssembly` 是唯一装配点；`MossServer` 只做宿主生命周期与健康；`MossServe` 只做进程外壳（信号、日志、阻塞）；`MossHarness` 与 `MossServe` 共用同一装配，避免两套 wiring 漂移。
- `domain`：不改。

### 为什么不是 DSH Host

DSH 的 Web Host/API 已经能做长驻、会话控制、模型选择、jobs、schedule、审批，但它的远程 API 是给 DSH 自己的 Web/Desktop 客户端用的 Typert 内部协议，鉴权是单进程 token，不是多租户身份；Moss 是 Java，接入要么写协议客户端，要么加 Node sidecar。更硬的一条：SDK 的 `initialize` 只有一条模型路由，`session/resume` 会把它写成该 Session 的选择；v5 的 per-Session 模型选择要求一个 Session 一个进程。因此 v6 保留 SDK stdio 适配器，只补 SDK 明确没有的进程生命周期。完整决策见 [ADR 0006](../../decisions/0006-dsh-reuse-boundary.md)。

## 生命周期状态

一个 Session 的 Runtime 只有四种状态：

| 状态 | 判定 | 可被 submit | 可被 stop | 可被 reap |
|---|---|---|---|---|
| 不存在 | `runtimes` 无该 key | 启动新 Runtime | no-op | no-op |
| 空闲 | 存在、`!isBusy()` | 复用 | 关闭 | 超过 idle 阈值才关闭 |
| 在途 | 存在、`isBusy()` | `begin` 抛 busy | 收口 STOPPED 后关闭 | 不关闭 |
| 关闭中 | 已从 map 摘除，正在 `shutdown` | 启动新 Runtime | no-op | no-op |

```text
不存在 --submit--> 空闲 --submit--> 在途 --turn/end--> 空闲
   ^                  |                |
   |                  | stop           | stop
   |                  v                v
   +---- submit --- 关闭中 <---- STOPPED 收口
                      |
                      | idle timeout
                      v
                    关闭中
```

- stop 只关 Runtime，不结束 Session；下一次 submit 以同一 `sessionId` 新进程 + `session/resume` 恢复。
- endSession 先把 Session 标为 ENDED，再 stop；之后 `TenancyService.enter` 会解析出新的 open Session（`sessions_one_open` 约束保证同一 scope 只有一个 open）。
- idle 只回收空闲 Runtime；`isBusy()` 为真时无论空闲多久都不回收。
- 优雅停机不区分 idle/在途：先停止接受新 turn，等在途完成；宽限期后关闭全部 Runtime。

## 接口

### application：TurnGateway

```java
public final class TurnGateway {

    TurnResult submit(String tenantId, String provider,
                      String externalId, String displayName, String text);

    TurnResult submit(TenancyContext context, String text);

    /** 关闭该 Session 的 Runtime，不结束 Session；在途轮次收口为 STOPPED。 */
    void stop(TenancyContext context);

    /** 先标记 Session ENDED，再关闭 Runtime；之后不能续跑。 */
    void endSession(TenancyContext context);
}
```

- `submit(String...)` 内部先 `TenancyService.enter(...)`，再走 `submit(context, text)`；渠道只提供认证出来的身份。
- `submit(context, text)` 调 `TurnService.run`；v6 阻塞到终态，不存 turnId/事件。
- `stop` / `endSession` 都先走 `requireLiveContext`：按 `sessionId` 从 store 重新加载 Session（`SessionService.requireResumable`，已结束即拒绝），再 `TenancyService.enterAs(tenant, principal)` 复核归属并取得新的 canonical context；最后比对 Session id。这里不单独调用 `requireSessionScope`，因为调用方传入的 workspace/agent 字段不被信任，实际归属以 `enterAs` 重新解析的结果为准。
- `endSession` 顺序固定：`SessionService.end(sessionId)` → `KernelPort.stop(sessionId)`。先标 ENDED 是为了让并发的新 `enter` 不再复用这条 Session；已经在途的 turn 由 stop 收口。
- v8 的异步 turn/事件/stop 不重写本类：v8 在它外面加 turnId/事件存储/传输适配器，`stop(context)` 仍复用。

### application/port：KernelPort、TurnResult

```java
public interface KernelPort {

    void prompt(Prompt prompt);

    void compact(String sessionId);

    void shutdown(String sessionId);

    /** 在截止时间内关闭；默认退化为 shutdown，测试替身可只实现基本语义。 */
    default void shutdown(String sessionId, Duration grace) {
        shutdown(sessionId);
    }

    /** 截止时间已用尽时强杀；默认退化为 shutdown。 */
    default void forceClose(String sessionId) {
        shutdown(sessionId);
    }

    /**
     * 用户显式停止：收口在途轮次为 STOPPED，再关闭 Runtime。
     * 默认等同 shutdown，给不区分停止原因的测试替身。
     */
    default void stop(String sessionId) {
        shutdown(sessionId);
    }
}
```

```java
public record TurnResult(Status status, String finalText, String error, Usage usage) {

    public enum Status {
        FINISHED,
        ABORTED,
        INTERRUPTED,
        FAILED,
        STOPPED   // 用户显式 stop，区别于内核失败/中断
    }
}
```

- `succeeded()` 仍只认 `FINISHED`；`STOPPED` 不成功。
- `TurnService` 的超时/中断仍走 `kernel.shutdown`，并抛 `TurnExecutionException`（不产出 `TurnResult`）；只有 `TurnGateway.stop` 走 `stop`，结果是 `STOPPED`。
- `KernelRuntime` 继承 `stop`；`SessionKernelRegistry` 覆写为“摘除 + `runtime.stop`”。

### application：SessionKernelRegistry

新增字段与方法：

```java
private final Clock clock;
private final Map<String, Instant> lastUsed = new ConcurrentHashMap<>();

public SessionKernelRegistry(KernelRuntimeFactory factory) {
    this(factory, Clock.system());
}

public SessionKernelRegistry(KernelRuntimeFactory factory, Clock clock) { ... }

/** 显式停止：摘除 runtime/generation/lastUsed，再让 runtime 收口 STOPPED。 */
@Override
public void stop(String sessionId) {
    KernelRuntime runtime;
    synchronized (lockFor(sessionId)) {
        runtime = runtimes.remove(sessionId);
        runtimeGenerations.remove(sessionId);
        desiredGenerations.remove(sessionId);
        lastUsed.remove(sessionId);
    }
    if (runtime != null) {
        stopRuntime(sessionId, runtime);
    }
}

/** 关闭空闲超过 cutoff 的 Runtime；返回关闭数。 */
public int reapIdle(Instant cutoff) { ... }

public int activeRuntimes() {
    return runtimes.size();
}
```

`lastUsed` 更新点：

1. `begin` 成功后写入 `clock.now()`；
2. 包装 `TurnObserver`，在终态回调前写入 `clock.now()`，并记录 `turn finished session run status`；
3. `begin` 成功后记录 `turn submitted session run`；busy 拒绝的 submit 不记，避免把未接受的请求算成已提交。

`reapIdle` 的并发规则：

```java
for (String sessionId : List.copyOf(runtimes.keySet())) {
    KernelRuntime toClose = null;
    synchronized (lockFor(sessionId)) {           // 与 prompt 的启动段互斥
        KernelRuntime runtime = runtimes.get(sessionId);
        if (runtime == null) continue;
        Instant last = lastUsed.getOrDefault(sessionId, Instant.MIN);
        if (last.isAfter(cutoff)) continue;
        if (runtime.isAlive() && runtime.isBusy()) continue;  // 在途不回收
        if (runtimes.remove(sessionId, runtime)) {
            runtimeGenerations.remove(sessionId);
            lastUsed.remove(sessionId);
            toClose = runtime;
        }
    }
    if (toClose != null) shutdownRuntime(sessionId, toClose);  // 锁外收尾，不阻塞新 submit
}
```

- `reapIdle` 只摘 `runtimeGenerations` / `lastUsed`，**不摘 `desiredGenerations`**：空闲回收不是显式停止，之前若有模型变更，下一次启动仍要按 desired 启动。
- `closeRuntime` 统一清理 `runtimeGenerations` 与 `lastUsed`（v5 遗留 1）；`shutdown` 也清 `lastUsed`；`close()` 清空全部 map。
- admission lock 仍只在 `close()` 统一移除，避免“持锁 prompt 还在启动时换掉锁对象”。

### harness：MossServer

```java
public final class MossServer implements AutoCloseable {

    public void start();                       // 启动 idle reaper；幂等

    /** 渠道解析一次身份后可复用 context；stop/endSession 必须带 context。 */
    public TenancyContext enter(String tenantId, String provider,
                                String externalId, String displayName);

    public TurnResult submit(TenancyContext context, String text);

    /** 便捷方法：enter + submit，返回终态；不返回 context。 */
    public TurnResult submit(String tenantId, String provider,
                             String externalId, String displayName, String text);

    public void stop(TenancyContext context);
    public void endSession(TenancyContext context);
    public Health health();
    public void close(Duration grace);

    public record Health(boolean storesOk, int runtimes, int inFlightTurns, boolean closing) {}
}
```

- `enter` 暴露 `TenancyService.enter`，让渠道在多次 turn 之间持有同一个 context，并能在之后 `stop`/`endSession`。
- `submit(context, text)` 走 `TurnGateway`；`submit(String...)` 内部先 `enter` 再走前者。
- `submit` 用 `AtomicBoolean closing` + `synchronized (flightMonitor)` 保护的 `int inFlightTurns`：
  - `enterFlight` 在同一个 monitor 内检查 `closing`，是 true 就抛 `IllegalStateException("MossServer is closing")`，否则 `inFlightTurns++`；
  - `finally` 里 `inFlightTurns--`，归零时 `notifyAll`；`health()` 也在 monitor 内读计数。
- `close(grace)` 用一个总预算，而不是“等 turn grace + 关 Runtime 再等 grace”：
  1. `closing` 置 true（CAS，幂等；重复调用直接返回）；
  2. 计算 `deadline = now + grace`；
  3. 关闭 idle reaper（不再回收）；
  4. 等待 `inFlightTurns == 0`，最多到 `deadline`；
  5. `registry.close(deadline 剩余时间)`：关闭全部 Runtime；预算耗尽后对剩余 Runtime 走 `forceClose`，未完成的 turn 由连接关闭收口为 FAILED；
  6. 日志记录 `drained`、剩余 Runtime 数与剩余宽限时间。
- `close()` 使用配置的 `shutdownGrace`；`stop`/`endSession`/`enter` 在 `closing` 后拒绝。
- `health()` 的 `storesOk` 来自注入的 `BooleanSupplier`；PG 装配传 `database.connections().with(connection -> connection.isValid(2))`，内存装配传 `() -> true`。
- `MossServer` 不持有数据库；数据库由 `MossAssembly` 关闭，保证“先停 Runtime，再关连接池”。

### harness：MossAssembly

```java
public final class MossAssembly implements AutoCloseable {

    public static MossAssembly open(MossConfig config);

    public MossServer server();
    public MossConfig config();

    @Override
    public void close();   // server.close(grace) → 数据库 close
}
```

- 与 v5 `MossHarness` 的装配顺序一致：stores → 服务 → locator → provider 目录 → definitions → runtimeLookup → workspaceFiles → launcher → registry → turns → gateway → reaper → server。
- `MossHarness` 与 `MossServe` 都只调 `MossAssembly.open`，不再各自复制 wiring。
- `MossAssembly.open` 内 `tenantStore.ensure(...)` 保留现有行为；内存模式进程退出即丢。
- PG 模式返回的 `PostgresDatabase` 由 assembly 持有并在 `close()` 关闭；`MossServer.close` 不碰它。

### harness：IdleRuntimeReaper

```java
public final class IdleRuntimeReaper implements AutoCloseable {

    IdleRuntimeReaper(SessionKernelRegistry registry,
                      Duration idleTimeout, Duration interval, Clock clock);

    public void start();     // idleTimeout=0 时禁用；daemon 单线程
    int tick();              // package-private，测试直接调用
    public void close();
}
```

- `tick()`：`registry.reapIdle(clock.now().minus(idleTimeout))`；关闭数 > 0 时 `log.info`。
- 调度用 `Executors.newSingleThreadScheduledExecutor` + daemon thread factory；`close()` 用 `shutdownNow`。
- 阈值与间隔在 `MossConfig` 校验：`idleTimeout >= 0`、`interval > 0`；`idleTimeout=0` 表示关闭回收。

### harness：MossConfig / CLI

`MossConfig` 是 `MossHarness` 与 `MossServe` 的共享解析结果：

```java
public record MossConfig(
        String tenantId,
        String tenantName,
        String identityProvider,
        String accountId,          // 仅 harness 需要
        String prompt,             // 仅 harness 需要
        Path storageRoot,
        boolean enforceIsolation,
        DshSettings dsh,
        PostgresSettings database, // null = 内存
        Duration idleTimeout,
        Duration reapInterval,
        Duration shutdownGrace,
        Duration healthInterval) {}
```

新增参数（默认值）：

| 参数 | 默认 | 说明 |
|---|---|---|
| `--tenant-name` | `Default` | 展示名，仅用于装配 tenant |
| `--account-provider` | `cli` | 一次性 CLI 的身份 provider |
| `--idle-timeout` | `30m` | `0` 关闭 idle 回收；支持 `s/m/h` 后缀 |
| `--reap-interval` | `1m` | 回收扫描间隔 |
| `--shutdown-grace` | `10s` | 优雅停机总预算：等在途 turn 与关闭 Runtime 共用 |
| `--health-interval` | `30s` | `moss serve` 健康日志间隔 |

原有参数（`--tenant`、`--account`、`--prompt`、`--storage-root`、`--file-isolation`、`--dsh-*`、`--provider`、`--model`、`--api-key-env`、`--db-*`、`--db-pool-size`）语义不变。`--account` / `--prompt` 只由 `MossHarness` 校验必填；`MossServe` 不要求。

时长解析只接受 `0` 或 `<正整数><s|m|h>`；非法值启动前拒绝，不静默回退。未知 `--*` 参数直接拒绝（不做拼写宽容），避免配置打错却被静默忽略。

### harness：MossServe

```text
parse MossConfig → MossAssembly.open → 创建 health 调度器
  → 安装 shutdown hook
  → server.start() → 输出 started 日志
  → 启动 health 日志（daemon，固定间隔）
  → 主线程 await latch
  → SIGTERM/SIGINT：hook 停 health → assembly.close()（server 再 DB）→ latch.countDown()
  → 主线程返回，JVM 退出
```

- 不监听端口，不接受控制命令；它证明长驻与生命周期，渠道由后续单元嵌入 `MossServer`。
- shutdown hook 顺序固定：先 `health.shutdownNow()`（避免 tick 探测已关闭的池），再关 `MossAssembly`（`server.close(grace)` → 数据库），最后 `latch.countDown()`；不调用 `System.exit`。
- hook 前后各向 stderr 打印 `moss: shutdown requested` / `moss: shutdown complete`：logback 自己的 shutdown hook 可能先停掉日志上下文，这两行用于进程级断言。
- health 日志：`health stores=ok|failed runtimes=N turns=N closing=true|false`；探测异常只记 `failed`，不退出宿主。
- 启动日志：`moss serve started tenant=... storageRoot=... idleTimeout=...ms shutdownGrace=...ms`。
- 启动失败（配置/DB/装配）向 stderr 打印 `moss: ...` 并返回 1；正常退出返回 0。

### harness：MossHarness

- 改为：`MossConfig.parse` → 校验 `--account`/`--prompt` → `MossAssembly.open` → `server.submit(tenantId, identityProvider, accountId, accountId, prompt)` → 打印 `finalText` → 失败时 stderr 打印 `status=... error=...` 并返回 1。
- 已文档化参数、stdout（只放最终回答）与退出码保持不变；stderr 新增 INFO 生命周期日志（`turn submitted`/`turn finished`/`runtime stopped` 等），这是 v6 的可观测性要求，不是行为回归。
- 一次性 CLI 不调用 `server.start()`；turn 完成后 `MossAssembly.close()` 关闭 registry 与数据库。

## 停止与收口

### DSH 适配器

- `TurnBridge.stop(String reason)`：若有在途 observer，构造 `TurnResult(STOPPED, text, reason, usage)`，`clear()` 后回调；没有在途则 no-op。与 `turn/end` 的迟到事件互斥：`clear()` 后 observer 为 null，迟到事件被忽略。
- `DshRuntime.stop()`：先 `bridge.stop("turn stopped by request")`，再 `shutdown()`（发 `shutdown` 请求，走原有 `close()` 的进程清理）。`close()` 里的 `bridge.fail(...)` 此时已是 no-op。
- `DshKernelRuntime.stop(sessionId)` 覆写为 `runtime.stop()`。
- `SessionKernelRegistry.stop` 在 admission lock 内摘除 runtime，再锁外调用 `runtime.stop`；避免持锁等待进程退出。
  - 若 stop 与 prompt 的启动段并发：stop 等锁；prompt 完成 `begin` 后释放锁，stop 收口该轮为 STOPPED。
  - 若 stop 先拿到锁且 runtime 不存在：no-op；随后 prompt 正常启动。stop 只影响调用时已存在的 Runtime。
- `shutdown`（模型切换/超时/注册表关闭）仍走强制关闭，不产生 STOPPED。
- `DshRuntime.shutdown(grace)` 用一个 deadline 覆盖“发 shutdown 请求 + 等进程退出”；请求在独立线程发送并只等剩余时间，即使 `JsonRpcConnection` 的写锁被子进程卡住，到点也会进入强杀。`close`/`forceClose` 先给进程发信号，再关连接；`JsonRpcConnection.close()` 关底层流而不是 `BufferedWriter.close()`，避免停机线程卡在 flush 上。

### 与 TurnService 的关系

`TurnService` 在 `kernel.prompt` 返回后等待 observer；`stop` 使 observer 以 STOPPED 完成，`TurnService.run` 正常返回。`TurnService` 的超时/中断仍调用 `kernel.shutdown` 并抛 `TurnExecutionException`，不产出 `TurnResult`，也不复用 STOPPED。

## 并发与失败矩阵

| 场景 | 结果 |
|---|---|
| 同 Session 两个 submit | 第二个在 `begin` 处 busy；`TurnService` 包装后对外抛 `TurnExecutionException`（cause 为 `IllegalStateException`）；不关闭第一个的 Runtime |
| 不同 Session 两个 submit | 各自 Runtime 并行；注册表按 session 锁 |
| stop 空闲 | 关闭 Runtime；Session 仍可续跑 |
| stop 在途 | 收口 STOPPED；关闭 Runtime；Session 仍可续跑 |
| stop 后立即 submit | 新 Runtime + `session/resume`；若上一轮 STOPPED 已落盘，DSH 按 interrupted 修复 |
| endSession | Session ENDED；Runtime 关闭；下一次 enter 新建 Session |
| endSession 与在途 submit | 已进入的 turn 被 stop 收口；新 enter 不复用 ENDED Session |
| idle 回收与 submit | admission lock 串行；回收后 submit 启动新 Runtime |
| close(grace) 与在途 turn | 停止接受新 turn；等在途完成；超时后强制关闭，结果 FAILED |
| close 与 stop | 重复 `close` 与重复 `stop` 各自幂等；`close` 之后再 `stop`/`endSession` 被拒绝（`IllegalStateException`） |
| 重复 stop | 第二次 no-op |
| 回收时 runtime 已死 | 关闭并摘除，不等待 |

## 健康与日志

- `MossServer.health()` 返回 `storesOk`、`runtimes`、`inFlightTurns`、`closing`；不暴露路径、密钥、session 内容。
- `TurnGateway` / 注册表日志：`turn submitted session=... run=...`、`turn finished session=... run=... status=...`。
- 生命周期日志：`runtime stopped session=...`、`runtime reaped session=...`、`server closing inFlight=... grace=...`、`server closed remaining=...`。
- `MossServe` 周期性 health 日志；健康探测失败只记 `failed`，不让宿主退出（避免一次 DB 抖动杀掉所有 Runtime）。
- 日志后端：`harness` 依赖 `logback-classic`，`logback.xml` 把 INFO 输出到 **stderr**，`MossHarness` 的 stdout 仍只放最终回答；测试用 `logback-test.xml` 把根级别降到 WARN，T6 临时打开 INFO 并用 `ListAppender` 断言。日志后端不是业务依赖，不改变存储/执行语义。

## v5 遗留

1. **generation 残留**：所有移除路径都清理同样的三项（`runtimes`/`runtimeGenerations`/`lastUsed`）；`begin` 的非 busy 失败、prompt 提交失败、模型切换走 `closeRuntime`（busy `begin` 不关闭在途 Runtime），reap 在锁内摘除后走 `shutdownRuntime`，停机在 `close(Duration)` 里统一清空。
2. **patch YAML 解析**：`core/adapters/dsh/pom.xml` 加 `org.yaml:snakeyaml`（test scope，版本由 Spring Boot BOM 管理）；`DshSessionPatchTest` 用 `new Yaml().load(rendered)` 解析，断言顶层列表、provider/model、persona 字段，而不是只做字符串包含。
3. **迁移保留旧行**：`PostgresMigrationTest` 新增用例：用 stores 建 tenant/principal/workspace/agent/session，关闭数据库；再次 `open()`（Flyway 重跑）后断言该 session 仍在、V1/V2 各只应用一次。

## 分期

| 期 | 交付 | 验收 |
|---|---|---|
| 1 | `TurnResult.STOPPED`、`KernelPort.stop`、注册表 stop/reap/lastUsed/清理 | A3、A4、A7 的注册表部分 |
| 2 | `TurnGateway`、`MossServer`、`MossAssembly`、`MossHarness` 改用共享装配 | A1、A2、A4、A8 |
| 3 | `MossServe`、`IdleRuntimeReaper` 调度、health/日志、优雅停机 | A3、A5、A6 |
| 4 | v5 遗留测试、文档回写、ADR 0006、全量回归 | A7、A8 |

每期结束都能构建；第 1 期起旧 CLI/PG/隔离测试保持通过。

## 开放问题

1. **v8 远程入口是否复用 DSH Host**：本单元不接；v8 先做 spike，比较“Moss API + SSE”与“每 Principal DSH Host + SSO 代理”，再定。ADR 0006 只锁 v6 的集成面。
2. **idle 阈值粒度**：v6 是部署级全局配置；如果以后不同租户需要不同空闲策略，再进租户配置。
3. **stop 对已结束 Session 的语义**：v6 走 `requireLiveContext`（`requireResumable` + `enterAs` 复核 + session id 比对），已结束即拒绝；如果渠道需要幂等 stop，可在渠道层先查状态，不把幂等语义塞进网关。
4. **health 失败策略**：v6 只报告，不自动关闭宿主；多实例/编排时再由探针决定重启。
