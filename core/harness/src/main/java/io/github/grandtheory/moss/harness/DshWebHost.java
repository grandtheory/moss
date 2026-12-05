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

import io.github.grandtheory.moss.application.PrincipalContext;

/**
 * 一个 Principal 的 stock DSH Web Host 子进程。
 *
 * <p>只负责安装 profile、启动 {@code dsh web}、捕获入口 URL、等 Moss 插件 ready
 * 和停止；不知道浏览器、会话或反代。launch URL 带进程 token，调用方负责不打印。
 */
public final class DshWebHost implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DshWebHost.class);
    private static final Pattern DSH_URL = Pattern.compile("^dsh web: (http://\\S+)$");
    private static final Object PROFILE_LOCK = new Object();
    private static final Set<String> INSTALLED = ConcurrentHashMap.newKeySet();

    private final Process process;
    private final String launchUrl;

    private DshWebHost(Process process, String launchUrl) {
        this.process = process;
        this.launchUrl = launchUrl;
    }

    public static DshWebHost start(
            MossConfig moss,
            DshWebHostSettings settings,
            PrincipalContext identity,
            Path workspaceRoot,
            MossWebControl control,
            String serviceToken,
            boolean guardEnabled) throws IOException, InterruptedException {
        installProfile(moss, settings);
        Process process = startProcess(
                moss, settings, identity, workspaceRoot, control, serviceToken, guardEnabled);
        AtomicReference<String> url = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        Thread output = Thread.ofVirtual().start(() -> pump(process, url, ready));
        Thread errors = Thread.ofVirtual().start(() -> pumpErrors(process));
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

    private static void installProfile(MossConfig moss, DshWebHostSettings settings) {
        String key = moss.dsh().baseHome() + "|" + settings.profile() + "|"
                + settings.moduleRoot();
        synchronized (PROFILE_LOCK) {
            if (INSTALLED.contains(key)) {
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
            Path workspaceRoot,
            MossWebControl control,
            String serviceToken,
            boolean guardEnabled) throws IOException {
        List<String> command = new ArrayList<>(settings.command());
        command.addAll(List.of(
                "--profile", settings.profile(),
                "--no-open",
                "--host", settings.host(),
                "--port", Integer.toString(settings.port())));
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(settings.cwd().toFile())
                .redirectErrorStream(false);
        Map<String, String> env = builder.environment();
        HostEnvironment.scrub(env);
        env.put("DSH_HOME", moss.dsh().baseHome().toString());
        env.put("MOSS_WEB_CONTROL_URL", control.baseUrl());
        env.put("MOSS_WEB_CONTROL_TOKEN", serviceToken);
        env.put("MOSS_WEB_PROFILE", settings.profile());
        env.put("MOSS_RUNTIME_ID", "runtime-" + java.util.UUID.randomUUID());
        env.put("MOSS_TENANT_ID", identity.tenant().tenantId());
        env.put("MOSS_PRINCIPAL_ID", identity.principal().principalId());
        env.put("MOSS_WORKSPACE_PATH", workspaceRoot.toString());
        env.put("MOSS_WEB_TOOL_GUARD", guardEnabled ? "on" : "off");
        return builder.start();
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
                    System.err.println(redact(line));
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
                System.err.println(redact(line));
            }
        } catch (IOException failure) {
            log.debug("web host stderr closed: {}", failure.getMessage());
        }
    }

    static String redact(String line) {
        return line == null ? null : line.replaceAll("(token=)[^&\\s]+", "$1***");
    }
}
