package io.github.grandtheory.moss.adapter.dsh;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 启动一个 DSH runtime 的配置；与具体会话无关。
 *
 * <p>{@code baseHome} 是共享的 DSH 安装/配置目录，profile 必须位于
 * {@code <baseHome>/profiles/<profile>}；每个会话只用自己的 sessions 根，
 * 通过 {@code --patch} 覆盖。
 */
public record DshSettings(
        String version,
        String profile,
        String provider,
        String model,
        Path baseHome,
        String apiKeyEnvName,
        Duration requestTimeout,
        Duration shutdownGrace,
        List<String> commandOverride) {

    public DshSettings {
        requireText(version, "version");
        requireText(profile, "profile");
        requireText(provider, "provider");
        requireText(model, "model");
        if (baseHome == null || !baseHome.isAbsolute()) {
            throw new IllegalArgumentException("baseHome 必须是绝对路径");
        }
        if (requestTimeout == null || requestTimeout.toMillis() <= 0) {
            throw new IllegalArgumentException("requestTimeout 必须大于 0 毫秒");
        }
        if (shutdownGrace == null || shutdownGrace.toMillis() <= 0) {
            throw new IllegalArgumentException("shutdownGrace 必须大于 0 毫秒");
        }
        commandOverride = commandOverride == null ? List.of() : List.copyOf(commandOverride);
    }

    public static DshSettings defaults(String provider, String model) {
        return new DshSettings(
                "0.2.3-alpha.2", "moss-poc", provider, model,
                Path.of(System.getProperty("user.home"), ".config", "moss", "dsh-poc"),
                "XIAOMI_API_KEY",
                Duration.ofSeconds(60), Duration.ofSeconds(10), List.of());
    }

    /** 生产默认 {@code npx -y @deepseek-ai/dsh@<version> --profile <profile> --patch <file>}。 */
    public List<String> command(Path patchFile) {
        if (!commandOverride.isEmpty()) {
            return commandOverride;
        }
        List<String> command = new ArrayList<>(List.of(
                "npx", "-y", "@deepseek-ai/dsh@" + version, "--profile", profile));
        if (patchFile != null) {
            command.add("--patch");
            command.add(patchFile.toAbsolutePath().normalize().toString());
        }
        return List.copyOf(command);
    }

    public boolean usesDefaultCommand() {
        return commandOverride.isEmpty();
    }

    /** 需要注入子进程的密钥变量名；空表示不注入。 */
    public String resolvedApiKeyEnvName() {
        return apiKeyEnvName == null || apiKeyEnvName.isBlank() ? null : apiKeyEnvName;
    }

    /** profile 目录；真实启动前必须存在。 */
    public Path profileDirectory() {
        return baseHome.resolve("profiles").resolve(profile);
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
    }
}
