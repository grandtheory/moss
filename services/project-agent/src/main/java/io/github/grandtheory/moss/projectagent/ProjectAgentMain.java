package io.github.grandtheory.moss.projectagent;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;

/** Project Agent 可执行入口：只出站 WSS，可选 127.0.0.1 健康端点。 */
public final class ProjectAgentMain {

    private ProjectAgentMain() {
    }

    public static void main(String[] args) throws Exception {
        ProjectAgentConfig config;
        try {
            config = ProjectAgentConfig.parse(args, System.getenv());
        } catch (RuntimeException invalid) {
            System.err.println("project-agent config error: " + invalid.getMessage());
            System.exit(2);
            return;
        }
        ProjectAgentRuntime runtime;
        try {
            runtime = ProjectAgentRuntime.start(config);
        } catch (RuntimeException failure) {
            System.err.println("project-agent start error: "
                    + sanitizeStartupError(failure.getMessage(), config.moss().storageRoot()));
            System.exit(1);
            return;
        }
        CountDownLatch stopped = new CountDownLatch(1);
        Thread shutdownHook = new Thread(() -> {
            try {
                runtime.close();
            } finally {
                stopped.countDown();
            }
        }, "v44-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        System.out.println("moss project-agent started agentId=" + config.agentId());
        stopped.await();
    }

    private static String sanitizeStartupError(String message, Path storageRoot) {
        if (message == null || message.isBlank()) {
            return "启动失败";
        }
        String root = storageRoot == null ? null : storageRoot.toAbsolutePath().toString();
        String home = System.getProperty("user.home");
        String sanitized = io.github.grandtheory.moss.projectagent.api.PathSanitizer.sanitize(
                message, root, home);
        return sanitized == null ? "启动失败" : sanitized;
    }
}
