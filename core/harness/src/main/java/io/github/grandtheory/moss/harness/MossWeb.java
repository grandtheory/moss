package io.github.grandtheory.moss.harness;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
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
    private static final Duration HOST_START_TIMEOUT = Duration.ofSeconds(90);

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
        MossAssembly assembly = MossAssembly.open(config.moss());
        MossWebControl control = null;
        Process host = null;
        try {
            assembly.server().start();
            String serviceToken = randomToken();
            control = new MossWebControl(
                    assembly.server(),
                    config.moss().tenantId(),
                    config.moss().identityProvider(),
                    config.moss().accountId(),
                    "Moss Web",
                    serviceToken);
            control.start();
            log.info("moss web control listening at {}", control.baseUrl());

            installProfile(config);
            host = startHost(config, control.baseUrl(), serviceToken);

            AtomicReference<String> url = new AtomicReference<>();
            CountDownLatch ready = new CountDownLatch(1);
            Process running = host;
            Thread output = Thread.ofVirtual().start(
                    () -> pump(running, url, ready));
            Thread errors = Thread.ofVirtual().start(
                    () -> pumpErrors(running));

            if (!ready.await(HOST_START_TIMEOUT.toSeconds(), TimeUnit.SECONDS)
                    || url.get() == null) {
                running.destroyForcibly();
                output.join(TimeUnit.SECONDS.toMillis(2));
                errors.join(TimeUnit.SECONDS.toMillis(2));
                throw new IllegalStateException(
                        "DSH Web Host 未在 " + HOST_START_TIMEOUT.toSeconds() + " 秒内打印入口 URL");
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

    private static Process startHost(MossWebConfig config, String controlUrl, String serviceToken)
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
        builder.environment().put("DSH_HOME", config.moss().dsh().baseHome().toString());
        builder.environment().put("MOSS_WEB_CONTROL_URL", controlUrl);
        builder.environment().put("MOSS_WEB_CONTROL_TOKEN", serviceToken);
        builder.environment().put("MOSS_WEB_PROFILE", config.profile());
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
