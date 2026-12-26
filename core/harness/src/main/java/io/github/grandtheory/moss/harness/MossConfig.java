package io.github.grandtheory.moss.harness;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.adapter.postgres.PostgresSettings;

/**
 * {@link MossHarness} 与 {@link MossServe} 共用的配置解析。
 *
 * <p>只解析参数/环境，不打开数据库、不启动进程。{@code accountId}/{@code prompt}
 * 只在一次性 CLI 里必填，长驻宿主可以为 null。
 */
public record MossConfig(
        String tenantId,
        String tenantName,
        String identityProvider,
        String accountId,
        String prompt,
        Path storageRoot,
        boolean enforceIsolation,
        DshSettings dsh,
        PostgresSettings database,
        Duration idleTimeout,
        Duration reapInterval,
        Duration shutdownGrace,
        Duration healthInterval,
        ToolGuardSettings toolGuard,
        Map<String, String> skillmasterKeys) {

    private static final Pattern DURATION = Pattern.compile("^(\\d+)([smh])$");
    private static final Set<String> KNOWN_OPTIONS = Set.of(
            "--tenant", "--tenant-name", "--account-provider", "--account", "--prompt",
            "--storage-root", "--file-isolation",
            "--dsh-version", "--dsh-profile", "--dsh-home", "--dsh-command",
            "--dsh-init-timeout", "--dsh-shutdown-timeout",
            "--provider", "--model", "--api-key-env",
            "--db-url", "--db-user", "--db-password", "--db-pool-size",
            "--idle-timeout", "--reap-interval", "--shutdown-grace", "--health-interval",
            "--tool-guard", "--tool-guard-approvals",
            "--tool-guard-approval-timeout", "--tool-guard-tenant-approver");

    public MossConfig {
        requireText(tenantId, "tenantId");
        requireText(tenantName, "tenantName");
        requireText(identityProvider, "identityProvider");
        if (storageRoot == null || !storageRoot.isAbsolute()) {
            throw new IllegalArgumentException("storageRoot 必须是绝对路径");
        }
        if (dsh == null) {
            throw new IllegalArgumentException("dsh 不能为空");
        }
        requireDuration(idleTimeout, "idleTimeout", true);
        requireDuration(reapInterval, "reapInterval", false);
        requireDuration(shutdownGrace, "shutdownGrace", true);
        requireDuration(healthInterval, "healthInterval", false);
        if (toolGuard == null) {
            throw new IllegalArgumentException("toolGuard 不能为空");
        }
        skillmasterKeys = skillmasterKeys == null ? Map.of() : Map.copyOf(skillmasterKeys);
    }

    public static MossConfig parse(String[] args, Map<String, String> environment) {
        Map<String, String> options = new LinkedHashMap<>();
        List<String> words = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                int equals = args[i].indexOf('=');
                if (equals > 2) {
                    options.put(args[i].substring(0, equals), args[i].substring(equals + 1));
                } else {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("缺少参数值: " + args[i]);
                    }
                    options.put(args[i], args[++i]);
                }
            } else {
                words.add(args[i]);
            }
        }
        for (String option : options.keySet()) {
            if (!KNOWN_OPTIONS.contains(option)) {
                throw new IllegalArgumentException("未知参数: " + option);
            }
        }

        String prompt = options.get("--prompt");
        if (prompt == null && !words.isEmpty()) {
            prompt = String.join(" ", words);
        }
        Path storageRoot = Path.of(options.getOrDefault(
                "--storage-root", System.getProperty("java.io.tmpdir") + "/moss-v2"));

        String isolation = options.getOrDefault("--file-isolation", "required");
        boolean enforceIsolation;
        switch (isolation) {
            case "required" -> enforceIsolation = true;
            case "off" -> {
                System.err.println("WARN 文件隔离已关闭：Runtime 与网关同 UID，不能宣称隔离");
                enforceIsolation = false;
            }
            default -> throw new IllegalArgumentException(
                    "--file-isolation 只能是 required 或 off: " + isolation);
        }

        Path baseHome = Path.of(options.getOrDefault(
                "--dsh-home", System.getProperty("user.home") + "/.config/moss/dsh-poc"));
        String provider = options.getOrDefault("--provider", "moss");
        String defaultApiKeyEnv = "deepseek".equals(provider)
                ? "DEEPSEEK_API_KEY" : "XIAOMI_API_KEY";
        String defaultModel = switch (provider) {
            case "xiaomi" -> "mimo-v2.6-flash";
            case "deepseek" -> "deepseek-flash";
            default -> "auto";
        };
        DshSettings dsh = new DshSettings(
                options.getOrDefault("--dsh-version", "0.2.3-alpha.2"),
                options.getOrDefault("--dsh-profile", "moss-poc"),
                provider,
                options.getOrDefault("--model", defaultModel),
                baseHome,
                options.getOrDefault("--api-key-env", defaultApiKeyEnv),
                duration(options, "--dsh-init-timeout", "60s", false),
                duration(options, "--dsh-shutdown-timeout", "10s", false),
                commandOverride(options));

        String dbUrl = optionOrEnv(options, "--db-url", "MOSS_DB_URL", environment);
        String dbUser = optionOrEnv(options, "--db-user", "MOSS_DB_USER", environment);
        String dbPassword = options.containsKey("--db-password")
                ? options.get("--db-password")
                : environment.get("MOSS_DB_PASSWORD");
        if (dbPassword != null && dbPassword.isBlank()) {
            dbPassword = null;
        }
        boolean anyDb = dbUrl != null || dbUser != null || dbPassword != null;
        boolean completeDb = dbUrl != null && dbUser != null && !dbUser.isBlank()
                && dbPassword != null;
        if (anyDb && !completeDb) {
            throw new IllegalArgumentException(
                    "数据库配置不完整：--db-url / --db-user / --db-password 必须同时提供");
        }
        int poolSize = Integer.parseInt(options.getOrDefault("--db-pool-size", "10"));
        PostgresSettings database = completeDb
                ? new PostgresSettings(dbUrl, dbUser, dbPassword, poolSize) : null;

        boolean toolGuardEnabled;
        switch (options.getOrDefault("--tool-guard", "off")) {
            case "off" -> toolGuardEnabled = false;
            case "on" -> toolGuardEnabled = true;
            default -> throw new IllegalArgumentException(
                    "--tool-guard 只能是 off 或 on: " + options.get("--tool-guard"));
        }
        boolean approvalsEnabled;
        switch (options.getOrDefault("--tool-guard-approvals", "off")) {
            case "off" -> approvalsEnabled = false;
            case "on" -> throw new IllegalArgumentException(
                    "--tool-guard-approvals=on 在 v7 一期尚不可用：审批通道未接入，"
                            + "跨 Principal/外部工具会按 deny 处理；C2b 再启用");
            default -> throw new IllegalArgumentException(
                    "--tool-guard-approvals 只能是 off 或 on: "
                            + options.get("--tool-guard-approvals"));
        }
        String tenantApprover = options.get("--tool-guard-tenant-approver");
        ToolGuardSettings toolGuard = new ToolGuardSettings(
                toolGuardEnabled,
                approvalsEnabled,
                duration(options, "--tool-guard-approval-timeout", "5m", false),
                tenantApprover == null || tenantApprover.isBlank() ? null : tenantApprover);

        return new MossConfig(
                options.getOrDefault("--tenant", "t_default"),
                options.getOrDefault("--tenant-name", "Default"),
                options.getOrDefault("--account-provider", "cli"),
                options.get("--account"),
                prompt,
                storageRoot,
                enforceIsolation,
                dsh,
                database,
                duration(options, "--idle-timeout", "8h", true),
                duration(options, "--reap-interval", "1m", false),
                duration(options, "--shutdown-grace", "10s", true),
                duration(options, "--health-interval", "30s", false),
                toolGuard,
                skillmasterKeys(environment));
    }

    /**
     * 私有部署的 Principal displayName → SkillMaster API key。空值表示未配置：
     * 搜索/加载 SkillMaster 技能会报错，插件自带技能不受影响。
     */
    public static Map<String, String> skillmasterKeys(Map<String, String> environment) {
        String raw = environment.get("MOSS_SKILLMASTER_KEYS");
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        JsonNode parsed;
        try {
            parsed = JsonMapper.builder().build().readTree(raw);
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("MOSS_SKILLMASTER_KEYS 不是合法 JSON", failure);
        }
        if (parsed == null || !parsed.isObject()) {
            throw new IllegalArgumentException("MOSS_SKILLMASTER_KEYS 必须是 JSON 对象");
        }
        Map<String, String> keys = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : parsed.properties()) {
            String name = entry.getKey();
            JsonNode value = entry.getValue();
            if (name.isBlank() || !value.isString() || value.asText().isBlank()) {
                throw new IllegalArgumentException(
                        "MOSS_SKILLMASTER_KEYS 的每一项都必须是非空字符串: " + name);
            }
            keys.put(name, value.asText());
        }
        return Map.copyOf(keys);
    }

    private static List<String> commandOverride(Map<String, String> options) {
        String command = options.get("--dsh-command");
        if (command == null || command.isBlank()) {
            return List.of();
        }
        return List.of(command.split(","));
    }

    private static String optionOrEnv(
            Map<String, String> options, String option, String env,
            Map<String, String> environment) {
        String value = options.get(option);
        if (value != null) {
            return value;
        }
        String fromEnv = environment.get(env);
        return fromEnv == null || fromEnv.isBlank() ? null : fromEnv;
    }

    private static Duration duration(
            Map<String, String> options, String name, String fallback, boolean zeroAllowed) {
        String value = options.getOrDefault(name, fallback);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        if ("0".equals(value)) {
            if (!zeroAllowed) {
                throw new IllegalArgumentException(name + " 必须大于 0: " + value);
            }
            return Duration.ZERO;
        }
        Matcher matcher = DURATION.matcher(value);
        if (!matcher.matches()) {
            throw new IllegalArgumentException(
                    name + " 只接受 0 或 <正整数><s|m|h>: " + value);
        }
        long amount = Long.parseLong(matcher.group(1));
        if (amount <= 0) {
            throw new IllegalArgumentException(name + " 必须大于 0: " + value);
        }
        long seconds = switch (matcher.group(2)) {
            case "s" -> amount;
            case "m" -> Math.multiplyExact(amount, 60);
            case "h" -> Math.multiplyExact(amount, 3600);
            default -> throw new IllegalArgumentException("不支持的时长单位: " + value);
        };
        return Duration.ofSeconds(seconds);
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
    }

    private static void requireDuration(Duration value, String field, boolean zeroAllowed) {
        if (value == null || value.isNegative() || (!zeroAllowed && value.isZero())) {
            throw new IllegalArgumentException(
                    field + (zeroAllowed ? " 不能为负数" : " 必须大于 0"));
        }
    }
}
