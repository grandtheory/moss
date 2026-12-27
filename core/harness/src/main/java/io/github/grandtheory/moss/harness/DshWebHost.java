package io.github.grandtheory.moss.harness;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.adapter.dsh.DshProcessLauncher;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/**
 * 一个 Principal 的 stock DSH Web Host 子进程。
 *
 * <p>只负责安装 profile、启动 {@code dsh web}、捕获入口 URL、等 Moss 插件 ready
 * 和停止；不知道浏览器、会话或反代。launch URL 带进程 token，调用方负责不打印。
 */
public final class DshWebHost implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DshWebHost.class);
    private static final Pattern DSH_URL = Pattern.compile("^dsh web: (http://\\S+)$");
    /** 部署脚本预热的共享 profile 目录标记；存在则 portal 不再安装插件。 */
    public static final String PREWARMED_MARKER = ".moss-prewarmed";
    /** bootstrap 在依赖安装健康完成后写入 package.json 的 sha256。 */
    public static final String DEPS_MARKER = ".moss-deps";
    private static final Object PROFILE_LOCK = new Object();
    private static final Set<String> INSTALLED = ConcurrentHashMap.newKeySet();

    private final Process process;
    private final String launchUrl;

    private DshWebHost(Process process, String launchUrl) {
        this.process = process;
        this.launchUrl = launchUrl;
    }

    /**
     * 启动一个 Principal 的 DSH Web Host。
     *
     * <p>{@code launcher} 决定子进程身份：隔离要求下是 {@code SetprivLauncher}，
     * 以 {@code location.osUid()} 运行且 {@code DSH_HOME} 指向该 Principal 的
     * {@code .dsh-home}；显式 off 时是 {@code SameUserLauncher}。隔离模式下不得
     * 退化为同 UID，launcher 自己负责 fail-closed。
     */
    public static DshWebHost start(
            MossConfig moss,
            DshWebHostSettings settings,
            PrincipalContext identity,
            RuntimeLocation location,
            MossWebControl control,
            String serviceToken,
            boolean guardEnabled,
            DshProcessLauncher launcher) throws IOException, InterruptedException {
        installProfile(moss, settings);
        String skillmasterKey = moss.skillmasterKeys()
                .get(identity.principal().displayName());
        Process process = startProcess(
                moss, settings, identity, location, control, serviceToken, guardEnabled,
                launcher, skillmasterKey);
        AtomicReference<String> url = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        Thread[] pumps;
        try {
            pumps = startPumps(process, url, ready, location.principalId(), skillmasterKey);
        } catch (Error failure) {
            // 平台线程需要原生线程资源；创建失败时不能让刚拉起的子进程无人回收。
            killTree(process);
            throw failure;
        }
        Thread output = pumps[0];
        Thread errors = pumps[1];
        long deadline = System.nanoTime() + settings.startTimeout().toNanos();
        try {
            long urlWait = Math.max(
                    1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            if (!ready.await(urlWait, TimeUnit.MILLISECONDS)
                    || url.get() == null) {
                killTree(process);
                output.join(TimeUnit.SECONDS.toMillis(2));
                errors.join(TimeUnit.SECONDS.toMillis(2));
                throw new IllegalStateException(
                        "DSH Web Host 未在 " + settings.startTimeout().toSeconds()
                                + " 秒内打印入口 URL");
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || !awaitRuntimeReady(
                    control.baseUrl(), serviceToken, Duration.ofNanos(remaining))) {
                killTree(process);
                output.join(TimeUnit.SECONDS.toMillis(2));
                errors.join(TimeUnit.SECONDS.toMillis(2));
                throw new IllegalStateException(
                        "DSH Web Host 已启动但总启动预算内未上报 runtimeReady");
            }
            return new DshWebHost(process, url.get());
        } catch (RuntimeException | InterruptedException failure) {
            killTree(process);
            throw failure;
        }
    }

    private static void killTree(Process process) {
        process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    public Process process() {
        return process;
    }

    /** 带 token 的入口 URL；只允许留在内存，不打印、不写审计。 */
    public String launchUrl() {
        return launchUrl;
    }

    /** 不带 token 的 Host origin；用于代理/Cookie exchange。 */
    public String baseUrl() {
        URI uri = URI.create(launchUrl);
        String authority = uri.getPort() == -1
                ? uri.getHost()
                : uri.getHost() + ":" + uri.getPort();
        return uri.getScheme() + "://" + authority;
    }

    public int waitFor() throws InterruptedException {
        return process.waitFor();
    }

    @Override
    public void close() {
        // 先停 Node 派生的工具/bash 子进程，再停 Node 本身，避免孤儿进程。
        // 即使 Node 已经死了，也要清掉它留下的后代。
        List<ProcessHandle> descendants = process.toHandle().descendants().toList();
        descendants.forEach(ProcessHandle::destroy);
        if (process.isAlive()) {
            process.destroy();
        }
        try {
            if (process.isAlive() && !process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
            descendants.forEach(handle -> {
                if (handle.isAlive()) {
                    handle.destroyForcibly();
                }
            });
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            descendants.forEach(ProcessHandle::destroyForcibly);
        }
    }

    public static String randomToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 把 DSH 启动命令序列化成安装脚本能解析的 JSON 字符串数组。 */
    static String commandJson(List<String> command) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < command.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append('"');
            for (char character : command.get(i).toCharArray()) {
                switch (character) {
                    case '"' -> json.append("\\\"");
                    case '\\' -> json.append("\\\\");
                    case '\n' -> json.append("\\n");
                    case '\r' -> json.append("\\r");
                    case '\t' -> json.append("\\t");
                    case '\b' -> json.append("\\b");
                    case '\f' -> json.append("\\f");
                    default -> {
                        if (character < 0x20) {
                            json.append(String.format("\\u%04x", (int) character));
                        } else {
                            json.append(character);
                        }
                    }
                }
            }
            json.append('"');
        }
        return json.append(']').toString();
    }

    private static void installProfile(MossConfig moss, DshWebHostSettings settings) {
        String key = moss.dsh().baseHome() + "|" + settings.profile() + "|"
                + settings.moduleRoot();
        synchronized (PROFILE_LOCK) {
            if (INSTALLED.contains(key)) {
                return;
            }
            // 部署侧预热的共享 profile 由部署脚本按 release 刷新，并在目录里写
            // 标记；此时 portal 以 `moss` 运行，不能也不需要在 root 所有的目录里
            // 安装插件。
            Path prewarmed = moss.dsh().baseHome()
                    .resolve("profiles").resolve(settings.profile())
                    .resolve(PREWARMED_MARKER);
            if (Files.isRegularFile(prewarmed)) {
                INSTALLED.add(key);
                return;
            }
            Path script = settings.moduleRoot().resolve("web/src/install-profile.mjs");
            if (!Files.isRegularFile(script)) {
                throw new IllegalStateException("找不到 Web profile 安装脚本: " + script
                        + "（用 --web-module-root 指向 Moss 仓库根）");
            }
            List<String> command = new ArrayList<>(List.of(
                    "node", script.toString(),
                    "--dsh-root", settings.dshRoot().toString(),
                    "--dsh-command-json", commandJson(settings.command()),
                    "--home", moss.dsh().baseHome().toString(),
                    "--profile", settings.profile(),
                    "--source", settings.moduleRoot().resolve("web/src").toString()));
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(settings.cwd().toFile())
                    .inheritIO();
            Process install = null;
            try {
                install = builder.start();
                Duration timeout = settings.startTimeout()
                        .compareTo(Duration.ofMinutes(2)) < 0
                        ? Duration.ofMinutes(2) : settings.startTimeout();
                if (!install.waitFor(timeout.toSeconds(), TimeUnit.SECONDS)) {
                    killTree(install);
                    throw new IllegalStateException(
                            "Web profile 安装超时（" + timeout.toSeconds() + "s）");
                }
                int exit = install.exitValue();
                if (exit != 0) {
                    throw new IllegalStateException("Web profile 安装失败，退出码 " + exit);
                }
                INSTALLED.add(key);
            } catch (IOException failure) {
                throw new IllegalStateException(
                        "无法运行 Web profile 安装脚本: " + failure.getMessage(), failure);
            } catch (InterruptedException interrupted) {
                if (install != null) {
                    killTree(install);
                }
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Web profile 安装被中断");
            } finally {
                if (install != null && install.isAlive()) {
                    killTree(install);
                }
            }
        }
    }

    private static Process startProcess(
            MossConfig moss,
            DshWebHostSettings settings,
            PrincipalContext identity,
            RuntimeLocation location,
            MossWebControl control,
            String serviceToken,
            boolean guardEnabled,
            DshProcessLauncher launcher,
            String skillmasterKey) throws IOException {
        List<String> command = new ArrayList<>(settings.command());
        command.addAll(List.of(
                "--profile", settings.profile(),
                "--no-open",
                "--host", settings.host(),
                "--port", Integer.toString(settings.port())));
        boolean isolated = moss.enforceIsolation();
        Map<String, String> env = childEnvironment(
                isolated, moss.dsh().baseHome(), location, System.getenv());
        env.put("MOSS_WEB_CONTROL_URL", control.baseUrl());
        env.put("MOSS_WEB_CONTROL_TOKEN", serviceToken);
        env.put("MOSS_WEB_PROFILE", settings.profile());
        env.put("MOSS_RUNTIME_ID", "runtime-" + java.util.UUID.randomUUID());
        env.put("MOSS_TENANT_ID", identity.tenant().tenantId());
        env.put("MOSS_PRINCIPAL_ID", identity.principal().principalId());
        env.put("MOSS_WORKSPACE_PATH", location.workspaceRoot().toString());
        env.put("MOSS_WEB_TOOL_GUARD", guardEnabled ? "on" : "off");
        // SkillMaster CLI 的状态（登录/缓存）只能落在 Principal 自己的 home，
        // 不能写 workspace；Host 插件据此构造 skmr 子进程的 HOME/XDG_*。
        env.put("MOSS_PRINCIPAL_HOME", location.homeRoot().toString());
        // 必须在 childEnvironment 的 scrub 之后注入：scrub 会删掉含 API_KEY 的键。
        if (skillmasterKey != null && !skillmasterKey.isBlank()) {
            env.put("SKILLMASTER_API_KEY", skillmasterKey);
        }
        // 隔离模式下 Principal 只在自有的 workspace 里有权限；显式 off 时保留
        // 原有 cwd（staging 行为不变）。
        Path cwd = isolated ? location.workspaceRoot() : settings.cwd();
        return launcher.start(
                List.copyOf(command), cwd, env, location.osUid());
    }

    /**
     * 子进程的运行时环境。隔离模式下 Principal 的可写状态只能落在自己的目录：
     * 共享 profile 由 `.dsh-home/profiles` 的每 Principal overlay 只读引用，只有
     * cordis.yml、cordis.patch.yml（含基线）与 .plugin-manager 是 overlay 内的真实
     * 文件/目录。HOME 指向 workspace，让 DSH
     * 文件工具展开的 `~/x` 与 shell cwd 一致；缓存/XDG/agents 状态仍在 Principal
     * 的 home，不污染 workspace。显式 off（staging/UAT）保持旧行为：共享 baseHome、
     * 继承 HOME/TMPDIR。
     */
    static Map<String, String> childEnvironment(
            boolean isolated, Path sharedBaseHome, RuntimeLocation location,
            Map<String, String> source) {
        Map<String, String> env = new LinkedHashMap<>(source);
        HostEnvironment.scrub(env);
        // 模型通过 bash 直接运行 skmr；服务侧不让它在运行中自升级或上报守则
        // 覆盖率。这两个键不含 API_KEY，scrub 不会删，显式覆盖外部值。
        env.put("SKILLMASTER_AUTO_UPDATE", "0");
        env.put("SKILLMASTER_REPORT", "0");
        // skmr 的凭据与版本钉住跨平台统一落在 Principal home：隔离模式下
        // macOS 读 $HOME（=workspace），只设 XDG 不够；非隔离（staging）继承的
        // HOME 也不一定在 bash 沙箱的可写根内。SKILLMASTER_HOME 是 CLI 的首选
        // 状态目录，CLI 自己会 MkdirAll，且位于 registerWritableRoot 授权内。
        env.put("SKILLMASTER_HOME",
                location.homeRoot().resolve("skillmaster").toString());
        if (isolated) {
            env.put("HOME", location.workspaceRoot().toString());
            env.put("XDG_CONFIG_HOME", location.homeRoot().resolve(".config").toString());
            env.put("XDG_CACHE_HOME", location.homeRoot().resolve(".cache").toString());
            env.put("XDG_DATA_HOME", location.homeRoot().resolve(".local/share").toString());
            env.put("XDG_STATE_HOME", location.homeRoot().resolve(".local/state").toString());
            // DSH resolves its user-level agents home from DSH_AGENTS_HOME or
            // ${HOME}/.agents; keep it out of the workspace so it does not merge
            // with the project-level .agents directory.
            env.put("DSH_AGENTS_HOME", location.homeRoot().resolve(".agents").toString());
            env.put("TMPDIR", location.tmpRoot().toString());
            env.put("DSH_HOME", location.dshHome().toString());
            env.put("npm_config_cache",
                    location.dshHome().resolve("npm-cache").toString());
        } else {
            env.put("DSH_HOME", sharedBaseHome.toString());
        }
        return env;
    }

    private static boolean awaitRuntimeReady(
            String controlUrl, String serviceToken, Duration timeout) throws InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(controlUrl + "/moss/web/health"))
                .timeout(Duration.ofSeconds(2))
                .header("Authorization", "Bearer " + serviceToken)
                .GET()
                .build();
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                HttpResponse<String> response = client.send(
                        request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200
                        && response.body().contains("\"runtimeReady\":true")) {
                    return true;
                }
            } catch (IOException ignored) {
                // Host/Control 刚起来，重试。
            }
            Thread.sleep(500);
        }
        return false;
    }

    /**
     * 读子进程的 stdout/stderr 是阻塞的 native I/O：虚拟线程会 pin 在 carrier 上；
     * JDK 只会临时补 spare carrier，spare 空闲约 30s 退休后不再补偿，常驻 pump
     * 最终会占满调度器，让所有请求虚拟线程排队。pump 是常驻的阻塞 worker，用
     * daemon 平台线程，阻塞只影响它自己。
     */
    static Thread[] startPumps(
            Process process, AtomicReference<String> url, CountDownLatch ready,
            String principalId, String secret) {
        return new Thread[] {
            pumpThread("moss-dsh-stdout-" + principalId, () -> pump(process, url, ready, secret)),
            pumpThread("moss-dsh-stderr-" + principalId, () -> pumpErrors(process, secret))
        };
    }

    private static Thread pumpThread(String name, Runnable task) {
        return Thread.ofPlatform().daemon(true).name(name).start(task);
    }

    private static void pump(
            Process process, AtomicReference<String> url, CountDownLatch ready, String secret) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher matcher = DSH_URL.matcher(line);
                if (matcher.matches()) {
                    url.set(matcher.group(1));
                    ready.countDown();
                } else {
                    System.err.println(redact(line, secret));
                }
            }
        } catch (IOException failure) {
            log.debug("web host stdout closed: {}", failure.getMessage());
        } finally {
            ready.countDown();
        }
    }

    private static void pumpErrors(Process process, String secret) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                System.err.println(redact(line, secret));
            }
        } catch (IOException failure) {
            log.debug("web host stderr closed: {}", failure.getMessage());
        }
    }

    static String redact(String line) {
        return line == null ? null : line.replaceAll("(token=)[^&\\s]+", "$1***");
    }

    static String redact(String line, String secret) {
        String result = redact(line);
        if (result == null || secret == null || secret.isBlank()) {
            return result;
        }
        return result.replace(secret, "***");
    }
}
