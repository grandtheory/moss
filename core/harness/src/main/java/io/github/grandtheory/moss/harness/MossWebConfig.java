package io.github.grandtheory.moss.harness;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code moss web} 的配置：Moss 宿主配置 + 浏览器入口配置。
 *
 * <p>Web 参数不进入 {@link MossConfig}：它们只属于 Web 宿主外壳，一次性 CLI 与
 * {@code moss serve} 不需要。解析时先把 {@code --web-*} 摘出来，其余参数原样交给
 * {@link MossConfig#parse}，避免扩大共享配置面。
 */
public record MossWebConfig(
        MossConfig moss,
        String webHost,
        int webPort,
        String profile,
        List<String> dshCommand,
        Path dshCwd,
        Path dshRoot,
        Path webModuleRoot,
        List<String> toolGuardAllow) {

    private static final Set<String> WEB_OPTIONS = Set.of(
            "--web-host", "--web-port", "--web-profile",
            "--web-dsh-command", "--web-dsh-cwd", "--web-dsh-root",
            "--web-module-root", "--web-tool-guard-allow");

    public MossWebConfig {
        if (moss == null) {
            throw new IllegalArgumentException("moss 不能为空");
        }
        if (webHost == null || webHost.isBlank()) {
            throw new IllegalArgumentException("webHost 不能为空");
        }
        if (!isLoopback(webHost)) {
            throw new IllegalArgumentException(
                    "--web-host 只允许回环地址（127.0.0.1 / ::1 / localhost）: " + webHost);
        }
        if (webPort < 0 || webPort > 65535) {
            throw new IllegalArgumentException("--web-port 必须在 0..65535: " + webPort);
        }
        if (profile == null || profile.isBlank()) {
            throw new IllegalArgumentException("webProfile 不能为空");
        }
        if (dshCommand == null || dshCommand.isEmpty()) {
            throw new IllegalArgumentException("webDshCommand 不能为空");
        }
        if (dshCwd == null || !dshCwd.isAbsolute()) {
            throw new IllegalArgumentException("webDshCwd 必须是绝对路径");
        }
        if (dshRoot == null || !dshRoot.isAbsolute()) {
            throw new IllegalArgumentException("webDshRoot 必须是绝对路径");
        }
        if (webModuleRoot == null || !webModuleRoot.isAbsolute()) {
            throw new IllegalArgumentException("webModuleRoot 必须是绝对路径");
        }
        if (moss.accountId() == null || moss.accountId().isBlank()) {
            throw new IllegalArgumentException("moss web 需要 --account（Web Principal 的 externalId）");
        }
        if (toolGuardAllow == null) {
            toolGuardAllow = List.of();
        }
    }

    public static MossWebConfig parse(String[] args, Map<String, String> environment) {
        Map<String, String> web = new LinkedHashMap<>();
        List<String> rest = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            if (!argument.startsWith("--")) {
                rest.add(argument);
                continue;
            }
            int equals = argument.indexOf('=');
            String name = equals > 2 ? argument.substring(0, equals) : argument;
            if (!WEB_OPTIONS.contains(name)) {
                rest.add(argument);
                continue;
            }
            if (equals > 2) {
                web.put(name, argument.substring(equals + 1));
            } else {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("缺少参数值: " + name);
                }
                web.put(name, args[++i]);
            }
        }

        Path cwd = Path.of("").toAbsolutePath().normalize();
        String host = web.getOrDefault("--web-host", "127.0.0.1");
        String portText = web.getOrDefault("--web-port", "0");
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("--web-port 不是数字: " + portText);
        }
        String commandText = web.getOrDefault(
                "--web-dsh-command", environment.getOrDefault("MOSS_WEB_DSH_COMMAND", "dsh"));
        List<String> command = new ArrayList<>();
        for (String part : commandText.split(",")) {
            if (!part.isBlank()) {
                command.add(part.trim());
            }
        }
        Path dshCwd = Path.of(web.getOrDefault(
                "--web-dsh-cwd", environment.getOrDefault("MOSS_WEB_DSH_CWD", cwd.toString())))
                .toAbsolutePath().normalize();
        Path dshRoot = Path.of(web.getOrDefault(
                "--web-dsh-root", environment.getOrDefault("MOSS_DSH_ROOT", dshCwd.toString())))
                .toAbsolutePath().normalize();
        Path moduleRoot = Path.of(web.getOrDefault(
                "--web-module-root", environment.getOrDefault("MOSS_WEB_MODULE_ROOT", cwd.toString())))
                .toAbsolutePath().normalize();

        List<String> allow = new ArrayList<>();
        for (String part : web.getOrDefault("--web-tool-guard-allow", "").split(",")) {
            if (!part.isBlank()) {
                allow.add(part.trim());
            }
        }

        return new MossWebConfig(
                MossConfig.parse(rest.toArray(String[]::new), environment),
                host, port,
                web.getOrDefault("--web-profile", "moss-web"),
                List.copyOf(command), dshCwd, dshRoot, moduleRoot,
                List.copyOf(allow));
    }

    static boolean isLoopback(String host) {
        return host.equals("127.0.0.1") || host.equals("::1") || host.equals("localhost");
    }
}
