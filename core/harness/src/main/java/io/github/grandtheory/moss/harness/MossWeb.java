package io.github.grandtheory.moss.harness;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/**
 * {@code moss web}：启动 Moss 宿主、Moss Web Control 与 DSH Web Host 的外壳。
 *
 * <p>顺序固定：装配 Moss → 启动 Control → 安装/更新 DSH profile → 启动 Node Host
 * → 等 Host 打印带 token 的 URL 并转印一次。浏览器只与 Host 交互；Control 的
 * service token 只在两个子进程之间传递。
 */
public final class MossWeb {

    private static final Logger log = LoggerFactory.getLogger(MossWeb.class);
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
        MossAssembly assembly = MossAssembly.open(config.moss());
        MossWebControl control = null;
        DshWebHost host = null;
        try {
            assembly.server().start();
            String serviceToken = DshWebHost.randomToken();
            boolean guardEnabled = config.moss().toolGuard().enabled();
            control = new MossWebControl(
                    assembly.server(),
                    config.moss().tenantId(),
                    config.moss().identityProvider(),
                    config.moss().accountId(),
                    "Moss Web",
                    serviceToken,
                    guardEnabled ? assembly.toolGuardService() : null,
                    assembly.turnLedger(),
                    assembly.webTurns(), assembly.taskService(), assembly.attentionService(),
                    assembly.resultPackService(), assembly.workbenchEventService(),
                    assembly.sessionService(), assembly.attentionPolicyService(),
                    assembly.promptPreferencesService(), assembly.notificationService(),
                    assembly.assignmentService());
            control.setWorkerFlow(assembly.serverHostWorkerFlow());
            control.start();
            log.info("moss web control listening at {}", control.baseUrl());

            PrincipalContext identity = assembly.server().resolve(
                    config.moss().tenantId(),
                    config.moss().identityProvider(),
                    config.moss().accountId(),
                    "Moss Web");
            RuntimeLocation location = assembly.provisionWorkspace(identity);
            Path workspaceRoot = location.workspaceRoot();
            log.info("moss web identity tenant={} principal={} workspace={} path={}",
                    identity.tenant().tenantId(), identity.principal().principalId(),
                    identity.workspace().workspaceId(), workspaceRoot);
            control.bind(identity, workspaceRoot);
            if (guardEnabled && !config.toolGuardAllow().isEmpty()) {
                assembly.grantWebTools(identity.tenant().tenantId(),
                        identity.principal().principalId(), config.toolGuardAllow());
                log.info("moss web tool guard allowlist {}", config.toolGuardAllow());
            }

            host = DshWebHost.start(
                    config.moss(),
                    hostSettings(config, hostTimeout(environment)),
                    identity, location, control, serviceToken, guardEnabled,
                    assembly.dshProcessLauncher());
            System.out.println("moss web: " + host.launchUrl());
            System.out.flush();

            MossAssembly closing = assembly;
            MossWebControl closingControl = control;
            DshWebHost closingHost = host;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                closingHost.close();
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
            if (host != null) {
                host.close();
            }
            if (control != null) {
                control.close();
            }
            assembly.close();
        }
    }

    private static DshWebHostSettings hostSettings(
            MossWebConfig config, Duration startTimeout) {
        return new DshWebHostSettings(
                config.profile(), config.dshCommand(), config.dshCwd(), config.dshRoot(),
                config.webModuleRoot(), config.webHost(), config.webPort(), startTimeout);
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
}
