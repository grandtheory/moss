package io.github.grandtheory.moss.harness;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** 启动一个 stock DSH Web Host 的参数；与 Principal 无关。 */
public record DshWebHostSettings(
        String profile,
        List<String> command,
        Path cwd,
        Path dshRoot,
        Path moduleRoot,
        String host,
        int port,
        Duration startTimeout) {

    public DshWebHostSettings {
        requireText(profile, "profile");
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("command 不能为空");
        }
        command = List.copyOf(command);
        requireAbsolute(cwd, "cwd");
        requireAbsolute(dshRoot, "dshRoot");
        requireAbsolute(moduleRoot, "moduleRoot");
        if (!MossWebConfig.isLoopback(host)) {
            throw new IllegalArgumentException("Host 只允许回环地址: " + host);
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port 必须在 0..65535: " + port);
        }
        if (startTimeout == null || startTimeout.isNegative() || startTimeout.isZero()) {
            throw new IllegalArgumentException("startTimeout 必须大于 0");
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
    }

    private static void requireAbsolute(Path value, String field) {
        if (value == null || !value.isAbsolute()) {
            throw new IllegalArgumentException(field + " 必须是绝对路径");
        }
    }
}
