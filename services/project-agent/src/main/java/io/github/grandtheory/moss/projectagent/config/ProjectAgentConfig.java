package io.github.grandtheory.moss.projectagent.config;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import io.github.grandtheory.moss.harness.MossConfig;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;

/**
 * Project Agent 配置：--agent-* 选项由本类解析，其余参数原样交给 MossConfig.parse。
 * 实例凭据只从环境变量或文件读取，不支持命令行明文 token。
 */
public record ProjectAgentConfig(
        MossConfig moss,
        String agentId,
        String agentToken,
        URI gatewayUrl,
        String runtimeRef,
        String displayName,
        String description,
        String instructions,
        SourceRefPolicy sourcePolicy,
        Integer healthPort) {

    public static final String AGENT_TYPE = "moss.project-agent";

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.@-]+");
    private static final int DESCRIPTION_MAX_CODE_POINTS = 1024;
    private static final int INSTRUCTIONS_MAX_BYTES = 32 * 1024;

    private static final Set<String> AGENT_OPTIONS = Set.of(
            "--agent-id", "--agent-token-file", "--agent-network-ws-url",
            "--agent-runtime-ref", "--agent-display-name",
            "--agent-description", "--agent-instructions", "--agent-instructions-file",
            "--agent-allowed-source-refs", "--agent-default-operations", "--health-port");

    public ProjectAgentConfig {
        if (moss == null) {
            throw new IllegalArgumentException("moss 不能为空");
        }
        if (moss.accountId() == null || moss.accountId().isBlank()) {
            throw new IllegalArgumentException(
                    "Project Agent 需要 --account（实例 Principal 的 externalId）");
        }
        if (agentId == null || agentId.isBlank() || agentId.length() > 128
                || !ID.matcher(agentId).matches()) {
            throw new IllegalArgumentException(
                    "agentId 必须为 1..128 的 [A-Za-z0-9_.@-]+: " + agentId);
        }
        if (agentToken == null || agentToken.isBlank()) {
            throw new IllegalArgumentException("实例凭据为空");
        }
        if (gatewayUrl == null) {
            throw new IllegalArgumentException("gatewayUrl 不能为空");
        }
        String scheme = gatewayUrl.getScheme() == null
                ? "" : gatewayUrl.getScheme().toLowerCase(Locale.ROOT);
        if (!"wss".equals(scheme) && !"ws".equals(scheme)) {
            throw new IllegalArgumentException("gatewayUrl 必须是 ws:// 或 wss://");
        }
        if ("ws".equals(scheme) && !isLoopbackHost(gatewayUrl.getHost())) {
            throw new IllegalArgumentException("非回环地址必须使用 wss://");
        }
        if (gatewayUrl.getHost() == null || gatewayUrl.getHost().isBlank()) {
            throw new IllegalArgumentException("gatewayUrl 缺少 host");
        }
        if (gatewayUrl.getRawUserInfo() != null || gatewayUrl.getRawQuery() != null
                || gatewayUrl.getRawFragment() != null) {
            throw new IllegalArgumentException(
                    "gatewayUrl 不允许携带 userinfo/query/fragment");
        }
        if (gatewayUrl.getPath() == null || gatewayUrl.getPath().isBlank()
                || "/".equals(gatewayUrl.getPath())) {
            try {
                gatewayUrl = new URI(gatewayUrl.getScheme(), null, gatewayUrl.getHost(),
                        gatewayUrl.getPort(), "/ws/agent-gateway", null, null);
            } catch (Exception invalid) {
                throw new IllegalArgumentException("gatewayUrl 不合法", invalid);
            }
        }
        if (runtimeRef == null || runtimeRef.isBlank()) {
            runtimeRef = "project-agent:" + hostname();
        }
        if (displayName != null && displayName.isBlank()) {
            displayName = null;
        }
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("必须配置非空 description（L0）");
        }
        if (description.codePointCount(0, description.length()) > DESCRIPTION_MAX_CODE_POINTS) {
            throw new IllegalArgumentException(
                    "description 最多 " + DESCRIPTION_MAX_CODE_POINTS + " 个 Unicode 字符");
        }
        if (instructions == null || instructions.isBlank()) {
            throw new IllegalArgumentException("必须配置非空 instructions（L1）");
        }
        if (instructions.getBytes(StandardCharsets.UTF_8).length > INSTRUCTIONS_MAX_BYTES) {
            throw new IllegalArgumentException("instructions 超过 32 KiB UTF-8");
        }
        if (sourcePolicy == null) {
            throw new IllegalArgumentException("sourcePolicy 不能为空");
        }
        if (healthPort != null && (healthPort < 0 || healthPort > 65535)) {
            throw new IllegalArgumentException("healthPort 必须在 0..65535");
        }
    }

    public static ProjectAgentConfig parse(String[] args, Map<String, String> environment) {
        Map<String, String> agent = new LinkedHashMap<>();
        List<String> rest = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            if (!argument.startsWith("--")) {
                rest.add(argument);
                continue;
            }
            int equals = argument.indexOf('=');
            String name = equals > 2 ? argument.substring(0, equals) : argument;
            if (!AGENT_OPTIONS.contains(name)) {
                rest.add(argument);
                continue;
            }
            if (equals > 2) {
                agent.put(name, argument.substring(equals + 1));
            } else {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("缺少参数值: " + name);
                }
                agent.put(name, args[++i]);
            }
        }
        MossConfig moss = MossConfig.parse(rest.toArray(String[]::new), environment);

        String agentId = value(agent, "--agent-id", environment, "MOSS_PROJECT_AGENT_ID");
        String wsUrl = value(agent, "--agent-network-ws-url", environment,
                "MOSS_AGENT_NETWORK_WS_URL");
        if (wsUrl == null || wsUrl.isBlank()) {
            throw new IllegalArgumentException("缺少 gateway URL（--agent-network-ws-url）");
        }
        URI gatewayUrl;
        try {
            gatewayUrl = URI.create(wsUrl.trim());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("gateway URL 不合法", invalid);
        }

        String token = readToken(agent, environment);
        String description = value(agent, "--agent-description", environment,
                "MOSS_PROJECT_AGENT_DESCRIPTION");
        String instructions = readInstructions(agent, environment);
        String runtimeRef = value(agent, "--agent-runtime-ref", environment,
                "MOSS_PROJECT_AGENT_RUNTIME_REF");
        String displayName = value(agent, "--agent-display-name", environment,
                "MOSS_PROJECT_AGENT_DISPLAY_NAME");

        String allowed = value(agent, "--agent-allowed-source-refs", environment,
                "MOSS_PROJECT_AGENT_ALLOWED_SOURCE_REFS");
        String defaults = value(agent, "--agent-default-operations", environment,
                "MOSS_PROJECT_AGENT_DEFAULT_OPERATIONS");
        SourceRefPolicy policy = SourceRefPolicy.parse(
                allowed, defaults, ProjectOperationCatalog.names());

        Integer healthPort = null;
        String healthRaw = value(agent, "--health-port", environment,
                "MOSS_PROJECT_AGENT_HEALTH_PORT");
        if (healthRaw != null && !healthRaw.isBlank()) {
            try {
                healthPort = Integer.parseInt(healthRaw.trim());
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("--health-port 不是整数: " + healthRaw);
            }
        }

        return new ProjectAgentConfig(moss, agentId, token, gatewayUrl, runtimeRef,
                displayName, description, instructions, policy, healthPort);
    }

    private static String value(Map<String, String> options, String option,
                                Map<String, String> environment, String envName) {
        String fromArgs = options.get(option);
        if (fromArgs != null) {
            return fromArgs;
        }
        String fromEnv = environment.get(envName);
        return fromEnv == null ? null : fromEnv;
    }

    private static String readToken(Map<String, String> options, Map<String, String> environment) {
        String file = value(options, "--agent-token-file", environment,
                "MOSS_PROJECT_AGENT_TOKEN_FILE");
        if (file != null && !file.isBlank()) {
            Path path = Path.of(file.trim());
            String display = path.getFileName() == null ? "token-file" : path.getFileName().toString();
            try {
                if (!Files.isRegularFile(path)) {
                    throw new IllegalArgumentException("实例凭据文件不是普通文件: " + display);
                }
                requireProtectedPermissions(path, "实例凭据文件");
                String token = Files.readString(path, StandardCharsets.UTF_8).trim();
                if (token.isEmpty()) {
                    throw new IllegalArgumentException("实例凭据文件为空");
                }
                return token;
            } catch (IOException failure) {
                throw new IllegalArgumentException("无法读取实例凭据文件: " + display, failure);
            }
        }
        String inline = environment.get("MOSS_PROJECT_AGENT_TOKEN");
        if (inline == null || inline.isBlank()) {
            throw new IllegalArgumentException(
                    "缺少实例凭据：请设置 MOSS_PROJECT_AGENT_TOKEN 或 MOSS_PROJECT_AGENT_TOKEN_FILE");
        }
        return inline.trim();
    }

    private static String readInstructions(Map<String, String> options,
                                           Map<String, String> environment) {
        // CLI 优先于环境变量：CLI 的 --agent-instructions 优先于环境里的文件变量；
        // CLI 文件优先于一切环境变量。
        if (options.containsKey("--agent-instructions-file")) {
            return readInstructionsFile(options.get("--agent-instructions-file"));
        }
        String cliInstructions = options.get("--agent-instructions");
        if (cliInstructions != null) {
            return cliInstructions;
        }
        String envFile = environment.get("MOSS_PROJECT_AGENT_INSTRUCTIONS_FILE");
        if (envFile != null && !envFile.isBlank()) {
            return readInstructionsFile(envFile);
        }
        return environment.get("MOSS_PROJECT_AGENT_INSTRUCTIONS");
    }

    private static String readInstructionsFile(String file) {
        Path path = Path.of(file.trim());
        String display = path.getFileName() == null ? "instructions-file" : path.getFileName().toString();
        try {
            if (!Files.isRegularFile(path)) {
                throw new IllegalArgumentException("instructions 文件不是普通文件: " + display);
            }
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalArgumentException("无法读取 instructions 文件: " + display, failure);
        }
    }

    private static void requireProtectedPermissions(Path path, String label) {
        try {
            java.util.Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path);
            if (permissions.contains(PosixFilePermission.GROUP_READ)
                    || permissions.contains(PosixFilePermission.GROUP_WRITE)
                    || permissions.contains(PosixFilePermission.GROUP_EXECUTE)
                    || permissions.contains(PosixFilePermission.OTHERS_READ)
                    || permissions.contains(PosixFilePermission.OTHERS_WRITE)
                    || permissions.contains(PosixFilePermission.OTHERS_EXECUTE)) {
                throw new IllegalArgumentException(label + "权限过宽（需要 600）");
            }
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统无法检查权限；保持可移植。
        }
    }

    /** 与 Lattice SDK UriSafety.isLoopbackHost 保持同一规则，避免配置通过后 SDK 拒绝。 */
    private static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if ("localhost".equals(normalized) || "::1".equals(normalized)
                || "[::1]".equals(normalized)) {
            return true;
        }
        String[] parts = normalized.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        int first = -1;
        for (int index = 0; index < parts.length; index++) {
            String part = parts[index];
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) {
                    return false;
                }
            }
            int value = Integer.parseInt(part);
            if (value > 255) {
                return false;
            }
            if (index == 0) {
                first = value;
            }
        }
        return first == 127;
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            return "localhost";
        }
    }
}
