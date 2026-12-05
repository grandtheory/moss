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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code moss web}：启动 Moss 宿主、Moss Web Control 与 DSH Web Host 的外壳。
 *
 * <p>顺序固定：装配 Moss → 启动 Control → 安装/更新 DSH profile → 启动 Node Host
 * → 等 Host 打印带 token 的 URL 并转印一次。浏览器只与 Host 交互；Control 的
 * service token 只在两个子进程之间传递。
 */
public final class MossWeb {

    private static final Logger log = LoggerFactory.getLogger(MossWeb.class);
    private static final Pattern DSH_URL = Pattern.compile("^dsh web: (http://\\S+)$");
    private static final Duration DEFAULT_HOST_START_TIMEOUT = Duration.ofSeconds(240);

    private MossWeb() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args, System.getenv());
        } catch (RuntimeException | InterruptedException failure) {
            System.err.println("moss web: " + failure.getMessage());
            if (failure.getCause() != null) {
                System.err.println("caused by: " + failure.getCause());
            }
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            code = 1;
        }
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(String[] args, Map<String, String> environment)
            throws InterruptedException {
        MossWebConfig config = MossWebConfig.parse(args, environment);
        if (config.moss().enforceIsolation()) {
            // v9 的 Web Host 还没有 per-Principal UID/DSH_HOME 启动；required 下
            // 同 UID 运行等于静默绕过文件隔离红线，宁可 fail-closed。
            throw new IllegalStateException(
                    "moss web: 当前版本未实现 per-Principal UID/DSH_HOME 的 Host 启动；"
                            + "本地 UAT 请显式使用 --file-isolation off，生产隔离由部署单元补齐");
        }
        MossAssembly assembly = MossAssembly.open(config.moss());
        MossWebControl control = null;
        Process host = null;
        try {
            assembly.server().start();
            String serviceToken = randomToken();
            boolean guardEnabled = config.moss().toolGuard().enabled();
            control = new MossWebControl(
                    assembly.server(),
                    config.moss().tenantId(),
                    config.moss().identityProvider(),
                    config.moss().accountId(),
                    "Moss Web",
                    serviceToken,
                    guardEnabled ? assembly.toolGuardService() : null,
                    guardEnabled ? assembly.turnLedger() : null,
                    assembly.webTurns());
            control.start();
            log.info("moss web control listening at {}", control.baseUrl());

            io.github.grandtheory.moss.application.PrincipalContext identity =
                    assembly.server().resolve(
                            config.moss().tenantId(),
                            config.moss().identityProvider(),
                            config.moss().accountId(),
                            "Moss Web");
            Path workspaceRoot = assembly.provisionWorkspace(identity);
            log.info("moss web identity tenant={} principal={} workspace={} path={}",
                    identity.tenant().tenantId(), identity.principal().principalId(),
                    identity.workspace().workspaceId(), workspaceRoot);
            control.bind(identity, workspaceRoot);
            if (guardEnabled && !config.toolGuardAllow().isEmpty()) {
                assembly.grantWebTools(identity.tenant().tenantId(),
                        identity.principal().principalId(), config.toolGuardAllow());
                log.info("moss web tool guard allowlist {}", config.toolGuardAllow());
            }

            installProfile(config);
            host = startHost(config, control.baseUrl(), serviceToken,
                    identity.principal().principalId(), workspaceRoot, guardEnabled);

            AtomicReference<String> url = new AtomicReference<>();
            CountDownLatch ready = new CountDownLatch(1);
            Process running = host;
            Thread output = Thread.ofVirtual().start(
                    () -> pump(running, url, ready));
            Thread errors = Thread.ofVirtual().start(
                    () -> pumpErrors(running));

            Duration hostTimeout = hostTimeout(environment);
            if (!ready.await(hostTimeout.toSeconds(), TimeUnit.SECONDS)
                    || url.get() == null) {
                running.destroyForcibly();
                output.join(TimeUnit.SECONDS.toMillis(2));
                errors.join(TimeUnit.SECONDS.toMillis(2));
                throw new IllegalStateException(
                        "DSH Web Host 未在 " + hostTimeout.toSeconds() + " 秒内打印入口 URL");
            }
            // DSH 对非 required 插件的 apply 异常只 warn；必须确认 Moss 插件真的 ready，
            // 否则浏览器可用但 Turn 授权/会话采纳/审计全部失效。
            if (!awaitRuntimeReady(control.baseUrl(), serviceToken, Duration.ofSeconds(20))) {
                running.destroyForcibly();
                output.join(TimeUnit.SECONDS.toMillis(2));
                errors.join(TimeUnit.SECONDS.toMillis(2));
                throw new IllegalStateException(
                        "DSH Web Host 已启动但 moss-runtime-plugin 未上报 runtimeReady");
            }
            System.out.println("moss web: " + url.get());
            System.out.flush();

            MossAssembly closing = assembly;
            MossWebControl closingControl = control;
            Process closingHost = host;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                closingHost.destroy();
                try {
                    closingHost.waitFor(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                closingControl.close();
                closing.close();
            }, "moss-web-shutdown"));

            int exit = host.waitFor();
            if (exit != 0) {
                log.warn("DSH Web Host exited with {}", exit);
            }
            return exit == 0 ? 0 : 1;
        } catch (IOException failure) {
            throw new IllegalStateException("启动 moss web 失败: " + failure.getMessage(), failure);
        } finally {
            if (host != null && host.isAlive()) {
                host.destroy();
            }
            if (control != null) {
                control.close();
            }
            assembly.close();
        }
    }

    private static void installProfile(MossWebConfig config) {
        Path script = config.webModuleRoot().resolve("web/src/install-profile.mjs");
        if (!Files.isRegularFile(script)) {
            throw new IllegalStateException("找不到 Web profile 安装脚本: " + script
                    + "（用 --web-module-root 指向 Moss 仓库根）");
        }
        List<String> command = new ArrayList<>(List.of(
                "node", script.toString(),
                "--dsh-root", config.dshRoot().toString(),
                "--home", config.moss().dsh().baseHome().toString(),
                "--profile", config.profile(),
                "--source", config.webModuleRoot().resolve("web/src").toString()));
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(config.dshCwd().toFile())
                .inheritIO();
        try {
            Process install = builder.start();
            int exit = install.waitFor();
            if (exit != 0) {
                throw new IllegalStateException("Web profile 安装失败，退出码 " + exit);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("无法运行 Web profile 安装脚本: " + failure.getMessage(), failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Web profile 安装被中断");
        }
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
     * Host 内运行的 Agent 工具不能看到网关的数据库/云凭据；只保留模型 key
     * （当前是 XIAOMI_API_KEY）和运行所需的普通环境变量。
     */
    private static void scrubGatewaysSecrets(Map<String, String> env) {
        env.keySet().removeIf(key -> {
            if ("XIAOMI_API_KEY".equals(key)) {
                return false;
            }
            String upper = key.toUpperCase(Locale.ROOT);
            return upper.startsWith("MOSS_DB_")
                    || upper.equals("DATABASE_URL")
                    || upper.equals("PGPASSWORD")
                    || upper.contains("PASSWORD")
                    || upper.contains("SECRET")
                    || upper.contains("TOKEN")
                    || upper.contains("API_KEY")
                    || upper.contains("CREDENTIAL")
                    || upper.contains("ACCESS_KEY");
        });
    }

    private static Duration hostTimeout(Map<String, String> environment) {
        String raw = environment.get("MOSS_WEB_HOST_TIMEOUT_SECONDS");
        if (raw == null || raw.isBlank()) {
            return DEFAULT_HOST_START_TIMEOUT;
        }
        try {
            long seconds = Long.parseLong(raw.trim());
            return seconds > 0 ? Duration.ofSeconds(seconds) : DEFAULT_HOST_START_TIMEOUT;
        } catch (NumberFormatException ignored) {
            return DEFAULT_HOST_START_TIMEOUT;
        }
    }

    private static Process startHost(MossWebConfig config, String controlUrl, String serviceToken,
                                     String principalId, Path workspaceRoot, boolean guardEnabled)
            throws IOException {
        List<String> command = new ArrayList<>(config.dshCommand());
        command.addAll(List.of(
                "--profile", config.profile(),
                "--no-open",
                "--host", config.webHost(),
                "--port", Integer.toString(config.webPort())));
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(config.dshCwd().toFile())
                .redirectErrorStream(false);
        Map<String, String> env = builder.environment();
        scrubGatewaysSecrets(env);
        env.put("DSH_HOME", config.moss().dsh().baseHome().toString());
        env.put("MOSS_WEB_CONTROL_URL", controlUrl);
        env.put("MOSS_WEB_CONTROL_TOKEN", serviceToken);
        env.put("MOSS_WEB_PROFILE", config.profile());
        env.put("MOSS_RUNTIME_ID",
                "runtime-" + java.util.UUID.randomUUID());
        env.put("MOSS_TENANT_ID", config.moss().tenantId());
        env.put("MOSS_PRINCIPAL_ID", principalId);
        env.put("MOSS_WORKSPACE_PATH", workspaceRoot.toString());
        env.put("MOSS_WEB_TOOL_GUARD", guardEnabled ? "on" : "off");
        return builder.start();
    }

    private static void pump(Process process, AtomicReference<String> url, CountDownLatch ready) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher matcher = DSH_URL.matcher(line);
                if (matcher.matches()) {
                    url.set(matcher.group(1));
                    ready.countDown();
                } else {
                    // Host 的普通日志走 stderr；URL 行只有一行，且只转印一次。
                    System.err.println(line);
                }
            }
        } catch (IOException failure) {
            log.debug("web host stdout closed: {}", failure.getMessage());
        } finally {
            ready.countDown();
        }
    }

    private static void pumpErrors(Process process) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                System.err.println(line);
            }
        } catch (IOException failure) {
            log.debug("web host stderr closed: {}", failure.getMessage());
        }
    }

    static String randomToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
