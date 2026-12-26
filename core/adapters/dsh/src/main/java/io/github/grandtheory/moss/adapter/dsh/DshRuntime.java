package io.github.grandtheory.moss.adapter.dsh;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.port.TurnObserver;
import io.github.grandtheory.moss.domain.ModelProvider;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一个 DSH SDK 子进程：一个 Moss 会话一个进程。
 *
 * <p>线协议是换行分隔的 JSON-RPC；没有单轮 cancel，超时/Stop 都是 shutdown，
 * 下一轮由新进程 + {@code session/resume} 恢复。
 */
public final class DshRuntime implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DshRuntime.class);
    private static final List<String> INHERITED = List.of(
            "PATH", "HOME", "LANG", "LC_ALL", "TERM", "TMPDIR",
            "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY",
            "http_proxy", "https_proxy", "no_proxy");
    /**
     * 内置 profile 里只有 {@code sdk} 与 Moss 的 patch 行 id 对得上
     * （dsh-base + dsh-sdk-app）。acp/web/headless 协议不同；sdk-minimal 的
     * 持久化条目 id 是 {@code sessions}，套不上本适配器的 patch，暂不支持。
     */
    private static final Set<String> SHIPPED_SDK_PROFILES = Set.of("sdk");
    private static final Set<String> SDK_BUNDLES = Set.of("@deepseek-ai/dsh-sdk-app");
    private static final Pattern ENV_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Set<String> PROTECTED_ENV = Set.of(
            "HOME", "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME",
            "DSH_AGENTS_HOME", "MOSS_WORKSPACE_PATH", "TMPDIR", "DSH_HOME",
            "npm_config_cache", "PATH",
            "LD_PRELOAD", "LD_LIBRARY_PATH", "NODE_OPTIONS");
    private static final long MAX_ENV_FILE_BYTES = 64 * 1024;
    /** DSH 对“没有持久化历史”的固定说法；其它 resume 拒绝必须上抛。 */
    private static final Pattern NO_HISTORY =
            Pattern.compile("session \"[^\"]+\" not found");
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final long QUERY_COMPLETION_GRACE_MILLIS = 2_000;

    private final DshSettings settings;
    private final Process process;
    private final List<String> secrets;
    private final JsonRpcConnection rpc;
    private final TurnBridge bridge = new TurnBridge();
    private final Map<String, CompletableFuture<Void>> compactions = new ConcurrentHashMap<>();
    private final Set<String> compactionStarted = ConcurrentHashMap.newKeySet();
    private final List<ProcessHandle> descendants = new ArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private DshRuntime(DshSettings settings, Process process, Map<String, String> environment,
                       List<String> userEnvValues, List<String> apiKeyEnvNames) {
        this.settings = settings;
        this.process = process;
        this.secrets = secretValues(environment, userEnvValues, apiKeyEnvNames);
        this.rpc = new JsonRpcConnection(
                process.getInputStream(), process.getOutputStream(), MAPPER,
                new JsonRpcConnection.Handler() {
                    @Override
                    public void onNotification(String method, JsonNode params) {
                        DshRuntime.this.onNotification(method, params);
                    }

                    @Override
                    public void onClosed() {
                        bridge.fail("DSH 连接已关闭");
                        failCompactions("DSH 连接已关闭");
                    }

                    @Override
                    public JsonRpcConnection.Reply onRequest(
                            JsonNode id, String method, JsonNode params) {
                        // v2 没有审批 UI：一律拒绝，不能静默放行。
                        log.warn("DSH requested '{}' but v2 has no approval flow; rejecting", method);
                        return JsonRpcConnection.Reply.error(
                                -32001, "approval is not supported in v2");
                    }
                }, "dsh-jsonrpc-reader-" + process.pid());
    }

    public static DshRuntime start(DshSettings settings, RuntimeLocation location,
                                   AgentRuntimeConfig config, String sessionId,
                                   DshProcessLauncher launcher,
                                   Map<String, String> extraEnvironment)
            throws IOException {
        if (settings.usesDefaultCommand()) {
            validateProfile(settings);
        }
        ModelProvider provider = config.provider();
        ResolvedEnvironment resolved = resolveEnvironment(location, provider, System.getenv());
        // resolved.variables() 是只读快照；Tool Guard 凭据要合并进来，必须先复制。
        Map<String, String> environment = new LinkedHashMap<>(resolved.variables());
        if (extraEnvironment != null && !extraEnvironment.isEmpty()) {
            environment.putAll(extraEnvironment);
        }
        List<String> keyNames = keyEnvNames(provider);
        requireModelKey(settings, provider, environment);

        Process process = launcher.start(
                settings.command(location.patchFile()),
                location.workspaceRoot(),
                environment,
                location.osUid());
        DshRuntime runtime = null;
        try {
            runtime = new DshRuntime(
                    settings, process, environment, resolved.userValues(), keyNames);
            runtime.drainStderr();
            runtime.initialize(location, config);
            runtime.resumeQuietly(sessionId);
            return runtime;
        } catch (RuntimeException | Error failure) {
            // 平台线程需要原生线程资源；创建失败时不能让刚拉起的子进程无人回收。
            if (runtime != null) {
                runtime.close();
            } else {
                process.destroyForcibly();
            }
            throw failure;
        }
    }

    /**
     * 启动前校验 profile 确实是 stdio JSON-RPC 服务端。
     *
     * <p>只有 DSH 内置的 {@code sdk} 允许尚未初始化（DSH 会自建）；自定义 profile
     * 必须已存在，且 bundle 里含 SDK app。{@code acp}/{@code web}/{@code headless}
     * 协议不同，{@code sdk-minimal} 的 patch 行 id 也不同，都不能拿来跑 v2。
     */
    public static void validateProfile(DshSettings settings) {
        Path packageJson = settings.profileDirectory().resolve("package.json");
        if (!Files.isRegularFile(packageJson)) {
            if (SHIPPED_SDK_PROFILES.contains(settings.profile())) {
                return;
            }
            throw new IllegalStateException(
                    "DSH profile 不存在或不受支持: " + settings.profileDirectory()
                            + "；v2 需要 dsh-base + dsh-sdk-app 组合的 profile（如 moss-poc/sdk），"
                            + "或用 --dsh-command 指定测试进程");
        }
        JsonNode bundles;
        try {
            bundles = MAPPER.readTree(Files.readString(packageJson))
                    .path("dsh").path("profile").path("bundles");
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException(
                    "无法读取 DSH profile 配置: " + packageJson, failure);
        }
        if (bundles.isArray()) {
            for (JsonNode bundle : bundles) {
                if (SDK_BUNDLES.contains(bundle.asText(""))) {
                    return;
                }
            }
        }
        throw new IllegalStateException(
                "DSH profile " + settings.profile() + " 不是 stdio JSON-RPC profile"
                        + "（bundles 需包含 " + SDK_BUNDLES + "）；"
                        + "acp/web/headless 不能用于 Moss");
    }

    /**
     * 子进程环境：先清空，再按白名单继承，最后按 Principal 覆盖
     * HOME/XDG/TMPDIR/DSH_HOME 并注入密钥。HOME 是 workspace（`~` = workspace），
     * 缓存与状态留在 Principal 的 home。测试可直接调用它验证白名单。
     */
    public static Map<String, String> environment(
            RuntimeLocation location, ModelProvider provider, Map<String, String> source) {
        return resolveEnvironment(location, provider, source).variables();
    }

    private record ResolvedEnvironment(Map<String, String> variables, List<String> userValues) {
    }

    private static ResolvedEnvironment resolveEnvironment(
            RuntimeLocation location, ModelProvider provider, Map<String, String> source) {
        Map<String, String> environment = new LinkedHashMap<>();
        for (String name : INHERITED) {
            String value = source.get(name);
            if (value != null) {
                environment.put(name, value);
            }
        }
        Map<String, String> runtime = new LinkedHashMap<>();
        // HOME 指向 workspace：DSH 文件工具用 homedir() 展开 `~/x`，和 shell 的
        // cwd 一致；缓存/XDG 状态仍放 Principal 的 home，不污染 workspace。
        runtime.put("HOME", location.workspaceRoot().toString());
        runtime.put("XDG_CONFIG_HOME", location.homeRoot().resolve(".config").toString());
        runtime.put("XDG_CACHE_HOME", location.homeRoot().resolve(".cache").toString());
        runtime.put("XDG_DATA_HOME", location.homeRoot().resolve(".local/share").toString());
        runtime.put("XDG_STATE_HOME", location.homeRoot().resolve(".local/state").toString());
        // DSH 的用户级 agents 目录默认是 $HOME/.agents；HOME 改成 workspace 后必须
        // 显式挪回 Principal 的 home，否则会和项目级 .agents 混在一起。
        runtime.put("DSH_AGENTS_HOME", location.homeRoot().resolve(".agents").toString());
        // Tool Guard 用它判断 `~` 是否等于 workspace（HOME == MOSS_WORKSPACE_PATH）。
        runtime.put("MOSS_WORKSPACE_PATH", location.workspaceRoot().toString());
        runtime.put("TMPDIR", location.tmpRoot().toString());
        runtime.put("DSH_HOME", location.dshHome().toString());
        runtime.put("npm_config_cache", location.dshHome().resolve("npm-cache").toString());
        environment.putAll(runtime);

        for (String keyName : keyEnvNames(provider)) {
            String key = source.get(keyName);
            if (key != null) {
                environment.put(keyName, key);
            }
        }
        List<String> userValues = applyUserEnv(location.workspaceRoot(), environment);
        // 用户 .env 可以覆盖模型 key，但不能改运行边界。
        environment.putAll(runtime);
        return new ResolvedEnvironment(Map.copyOf(environment), List.copyOf(userValues));
    }

    /**
     * 默认命令启动前的单 provider key 预检；自动路由 provider 的 apiKeyEnv 为 null，
     * 由运行时插件按目标 provider 返回定稿缺 key 文案，不在启动期因缺单把 key 拒绝。
     */
    static void requireModelKey(DshSettings settings, ModelProvider provider,
                                Map<String, String> environment) {
        String keyName = provider.apiKeyEnv();
        if (!settings.usesDefaultCommand() || keyName == null) {
            return;
        }
        String key = environment.get(keyName);
        if (key == null || key.isBlank()) {
            throw new IllegalStateException(
                    "缺少模型 API key：环境变量 " + keyName + " 未设置（可写入 workspace/.env）");
        }
    }

    /**
     * 需要从父环境注入子进程的密钥变量名。自动路由 provider 不绑定单个 key：
     * 两把 key 存在则都注入，运行时由 moss-model-router 按目标 provider 检查。
     */
    static List<String> keyEnvNames(ModelProvider provider) {
        if (provider.apiKeyEnv() != null) {
            return List.of(provider.apiKeyEnv());
        }
        if (DshSessionPatch.AUTO_API.equals(provider.api())) {
            return List.of("XIAOMI_API_KEY", "DEEPSEEK_API_KEY");
        }
        return List.of();
    }

    private static List<String> applyUserEnv(Path workspaceRoot, Map<String, String> environment) {
        Path file = workspaceRoot.resolve(".env");
        List<String> userValues = new ArrayList<>();
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return userValues;
        }
        try {
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException(".env 必须是普通文件: " + file);
            }
            if (Files.size(file) > MAX_ENV_FILE_BYTES) {
                throw new IllegalStateException(".env 超过 64 KiB: " + file);
            }
            if (!Files.getPosixFilePermissions(file)
                    .equals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))) {
                throw new IllegalStateException(".env 权限必须是 600: " + file);
            }
            String content = Files.readString(file, StandardCharsets.UTF_8);
            if (content.indexOf('\0') >= 0) {
                throw new IllegalStateException(".env 含 NUL 字符: " + file);
            }
            int lineNumber = 0;
            for (String raw : content.split("\\R", -1)) {
                lineNumber++;
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int equals = line.indexOf('=');
                if (equals <= 0) {
                    throw new IllegalStateException(
                            ".env 第 " + lineNumber + " 行不是 KEY=VALUE: " + file);
                }
                String key = line.substring(0, equals).strip();
                String value = unquote(line.substring(equals + 1).strip());
                if (!ENV_KEY.matcher(key).matches()) {
                    throw new IllegalStateException(
                            ".env 第 " + lineNumber + " 行 key 非法: " + key);
                }
                if (PROTECTED_ENV.contains(key) || key.startsWith("MOSS_TOOL_GUARD_")) {
                    continue;
                }
                environment.put(key, value);
                if (!value.isEmpty()) {
                    userValues.add(value);
                }
            }
            return userValues;
        } catch (IOException failure) {
            throw new IllegalStateException("无法读取 .env: " + file, failure);
        }
    }

    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '\'' && last == '\'') || (first == '"' && last == '"')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    public void begin(String runId, TurnObserver observer) {
        bridge.begin(runId, observer);
    }

    public void reset() {
        bridge.reset();
    }

    public void prompt(KernelPort.Prompt prompt) {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("sessionId", prompt.sessionId());
        ObjectNode block = params.putArray("contentBlocks").addObject();
        block.put("type", "text");
        block.put("text", prompt.text());
        rpc.request("session/prompt", params, settings.requestTimeout());
    }

    /** 续上已有的 DSH 会话；中断的轮次会补发 {@code turn/end interrupted}。 */
    public void resume(String sessionId) {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("sessionId", sessionId);
        rpc.request("session/resume", params, settings.requestTimeout());
    }

    /** 用原生命令 {@code /compact} 压缩；以 {@code compaction/end} 或查询完成通知为准。 */
    public void compact(String sessionId) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        if (compactions.putIfAbsent(sessionId, done) != null) {
            throw new IllegalStateException("compaction already in progress for " + sessionId);
        }
        // 上一次压缩若没等到 compaction/end，旧标记会压住这次的 query.completed 兜底。
        compactionStarted.remove(sessionId);
        try {
            ObjectNode params = JsonNodeFactory.instance.objectNode();
            params.put("sessionId", sessionId);
            ObjectNode block = params.putArray("contentBlocks").addObject();
            block.put("type", "text");
            block.put("text", "/compact");
            JsonNode receipt = rpc.request("session/query", params, settings.requestTimeout());
            if (!"command".equals(receipt.path("kind").asText())) {
                throw new IllegalStateException("compaction was not routed to the native /compact command");
            }
            JsonNode result = receipt.path("execution").path("result");
            if ("error".equals(result.path("kind").asText())) {
                throw new IllegalStateException(
                        "compaction failed: " + result.path("text").asText("unknown reason"));
            }
            done.get(settings.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("compaction did not finish", timeout);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            throw new IllegalStateException("compaction failed: " + cause.getMessage(), cause);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("compaction interrupted", interrupted);
        } finally {
            compactions.remove(sessionId);
            compactionStarted.remove(sessionId);
        }
    }

    public boolean isAlive() {
        // 连接在 EOF 时先于 Process.isAlive() 置位；只看进程会留出复用死 Runtime 的窗口。
        return !closed.get() && !rpc.isClosed() && process.isAlive();
    }

    /** 当前是否有一轮尚未收口；模型切换时据此避免打断在途轮次。 */
    public boolean isBusy() {
        return bridge.isBusy();
    }

    /** 用户显式停止：先收口在途轮次为 STOPPED，再关闭进程。 */
    public void stop() {
        bridge.stop("turn stopped by request");
        shutdown();
    }

    public void shutdown() {
        shutdown(settings.shutdownGrace());
    }

    /** 在给定截止时间内发送 shutdown 并关闭进程；超时强杀。 */
    public void shutdown(Duration grace) {
        if (closed.get()) {
            return;
        }
        if (grace == null || grace.isNegative()) {
            throw new IllegalArgumentException("grace 不能为负数");
        }
        long deadline = System.nanoTime() + grace.toNanos();
        captureDescendants();
        long remaining = deadline - System.nanoTime();
        if (remaining > 0) {
            // 单独线程发 shutdown：即使写锁被子进程不读 stdin 卡住，
            // 主线程到点也能继续强杀，而不是无限等锁。
            // 写子进程 stdin 同样是阻塞 native I/O，用平台线程避免 pin 住 carrier。
            Thread sender = null;
            try {
                sender = Thread.ofPlatform().daemon(true)
                        .name("dsh-shutdown-request-" + process.pid()).start(() -> {
                    try {
                        rpc.request("shutdown", null, Duration.ofNanos(remaining));
                    } catch (RuntimeException failure) {
                        log.debug("shutdown request failed: {}", failure.getMessage());
                    }
                });
            } catch (RuntimeException | Error failure) {
                // 线程创建不出来时更不能短路后面的强杀路径。
                log.debug("shutdown request thread failed: {}", failure.getMessage());
            }
            if (sender != null) {
                try {
                    TimeUnit.NANOSECONDS.timedJoin(sender, remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        // 同一个截止时间：RPC 超时后剩下的时间才用于等进程退出，不能再用一遍 grace。
        close(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
    }

    @Override
    public void close() {
        close(settings.shutdownGrace());
    }

    public void close(Duration grace) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        long deadline = System.nanoTime() + grace.toNanos();
        settle("DSH runtime 已关闭");
        captureDescendants();
        List<ProcessHandle> children = new ArrayList<>(descendants);

        // 先发信号再关连接：即使连接关闭被写锁拖住，子进程也已经被要求退出。
        process.destroy();
        try {
            rpc.close();
        } catch (RuntimeException failure) {
            log.warn("closing JSON-RPC failed: {}", failure.getMessage());
        }
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                process.destroyForcibly();
            } else if (!process.waitFor(remaining, TimeUnit.NANOSECONDS)) {
                log.warn("DSH runtime {} did not exit within grace; force killing", process.pid());
                process.destroyForcibly();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        } finally {
            children.forEach(ProcessHandle::destroyForcibly);
        }
    }

    /** 立即强杀，不等待进程退出；用于全局停机截止时间已用完。 */
    public void forceClose() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        settle("DSH runtime 已强制关闭");
        captureDescendants();
        List<ProcessHandle> children = new ArrayList<>(descendants);
        process.destroyForcibly();
        try {
            rpc.close();
        } catch (RuntimeException failure) {
            log.warn("closing JSON-RPC failed: {}", failure.getMessage());
        }
        children.forEach(ProcessHandle::destroyForcibly);
    }

    private void settle(String reason) {
        try {
            bridge.fail(reason);
        } catch (RuntimeException failure) {
            log.warn("failed to settle in-flight turn: {}", failure.getMessage());
        }
        try {
            failCompactions(reason);
        } catch (RuntimeException failure) {
            log.warn("failed to settle compactions: {}", failure.getMessage());
        }
    }

    private void initialize(RuntimeLocation location, AgentRuntimeConfig config) {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("cwd", location.workspaceRoot().toString());
        params.put("approvalRequests", false);
        params.put("provider", config.selection().providerId());
        params.put("model", config.selection().modelId());
        if (config.selection().reasoningEffort() != null) {
            params.put("reasoningEffort", config.selection().reasoningEffort());
        }
        params.putObject("capabilities").put("userQuestions", false);
        rpc.request("initialize", params, settings.requestTimeout());
    }

    /**
     * 有新进程接手同一 sessionId 时先尝试续接。
     *
     * <p>只忽略 DSH 明确的“该 session 没有持久化历史”；损坏、格式不兼容、被占用等拒绝
     * 必须让启动失败，否则会退化成 create 后被持久化层拒绝，真正原因被藏掉。
     */
    private void resumeQuietly(String sessionId) {
        try {
            resume(sessionId);
        } catch (JsonRpcTimeoutException timeout) {
            // resume 挂起不能静默吞掉，否则第一轮会带着未知状态开始。
            throw timeout;
        } catch (JsonRpcException failure) {
            String message = failure.getMessage() == null ? "" : failure.getMessage();
            if (NO_HISTORY.matcher(message).find()) {
                log.debug("session {} has no resumable history: {}", sessionId, message);
                return;
            }
            throw failure;
        }
    }

    private void onNotification(String method, JsonNode params) {
        switch (method) {
            case "session.event" -> onSessionEvent(params);
            case "session.query.completed" -> completeQuery(params);
            default -> log.debug("ignoring DSH notification {}", method);
        }
    }

    private void onSessionEvent(JsonNode params) {
        JsonNode event = params.has("event") ? params.get("event") : params;
        String type = event.path("type").asText("");
        String sessionId = params.path("sessionId").asText("");
        if (type.startsWith("compaction/")) {
            compactionStarted.add(sessionId);
            if ("compaction/end".equals(type)) {
                CompletableFuture<Void> done = compaction(sessionId);
                if (done != null) {
                    JsonNode error = event.path("data").get("error");
                    if (error != null && !error.isNull()) {
                        done.completeExceptionally(
                                new IllegalStateException("compaction failed: " + error));
                    } else {
                        done.complete(null);
                    }
                }
                compactionStarted.remove(sessionId);
            }
            return;
        }
        bridge.onEvent(event);
    }

    /** DSH 没有推 compaction/end 时的兜底；一旦看到压缩事件就只认 compaction/end。 */
    private void completeQuery(JsonNode params) {
        String sessionId = params.path("sessionId").asText("");
        if (compactionStarted.contains(sessionId)) {
            return;
        }
        CompletableFuture<Void> done = compaction(sessionId);
        if (done != null) {
            // 通知可能先于压缩事件到达；宽限期结束时再确认一次，看到 compaction/* 就交给 compaction/end。
            CompletableFuture.delayedExecutor(QUERY_COMPLETION_GRACE_MILLIS, TimeUnit.MILLISECONDS)
                    .execute(() -> {
                        if (!compactionStarted.contains(sessionId)) {
                            done.complete(null);
                        }
                    });
        }
    }

    private CompletableFuture<Void> compaction(String sessionId) {
        if (!sessionId.isBlank()) {
            return compactions.get(sessionId);
        }
        return compactions.values().stream().findFirst().orElse(null);
    }

    private void failCompactions(String reason) {
        IllegalStateException failure = new IllegalStateException(reason);
        compactions.values().forEach(done -> done.completeExceptionally(failure));
        compactions.clear();
    }

    private void captureDescendants() {
        process.descendants().forEach(handle -> {
            if (!descendants.contains(handle)) {
                descendants.add(handle);
            }
        });
    }

    private void drainStderr() {
        startStderrPump(process, line -> log.debug("dsh: {}", redact(line, secrets)));
    }

    /**
     * 读子进程 stderr 是阻塞的 native I/O：虚拟线程会 pin 在 carrier 上；JDK 只会
     * 临时补 spare carrier，spare 空闲约 30s 退休后不再补偿，常驻 pump 最终会占满
     * 调度器。daemon 平台线程阻塞只影响它自己。
     */
    static Thread startStderrPump(Process process, Consumer<String> sink) {
        return Thread.ofPlatform().daemon(true).name("dsh-stderr-" + process.pid()).start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sink.accept(line);
                }
            } catch (IOException ignored) {
                // 进程退出时流会断
            }
        });
    }

    static List<String> secretValues(Map<String, String> environment,
                                      List<String> userEnvValues, List<String> apiKeyEnvNames) {
        Set<String> values = new java.util.LinkedHashSet<>();
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            boolean secretName = apiKeyEnvNames.contains(key)
                    || key.endsWith("_KEY")
                    || key.endsWith("_TOKEN")
                    || key.endsWith("_SECRET")
                    || key.endsWith("_PASSWORD");
            if (secretName && value != null && value.length() >= 8) {
                values.add(value);
            }
        }
        // 用户 .env 的值不按名字猜，全部纳入脱敏；过短的值无法安全替换，
        // 会破坏正常日志，按测试方案承诺的下限处理。
        for (String value : userEnvValues) {
            if (value.length() >= 4) {
                values.add(value);
            }
        }
        return values.stream()
                .sorted(java.util.Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    static String redact(String line, List<String> secrets) {
        String result = line;
        for (String secret : secrets) {
            result = result.replace(secret, "***");
        }
        return result;
    }
}
