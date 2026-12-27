package io.github.grandtheory.moss.portal.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.adapter.postgres.PostgresSettings;
import io.github.grandtheory.moss.harness.MossConfig;
import io.github.grandtheory.moss.harness.ToolGuardSettings;

/** {@code moss.portal.*} 配置；OIDC client 配置由 Spring Security 自己绑定。 */
@ConfigurationProperties(prefix = "moss.portal")
public record MossPortalProperties(
        @DefaultValue("t_default") String tenantId,
        @DefaultValue("Default") String tenantName,
        String allowedSub,
        @DefaultValue("moss") String requiredRole,
        @DefaultValue("moss") String audience,
        @DefaultValue("http://localhost:8080") String baseUrl,
        @DefaultValue("7d") Duration sessionAbsolute,
        @DefaultValue Host host,
        @DefaultValue Storage storage,
        @DefaultValue Dsh dsh,
        @DefaultValue Db db,
        @DefaultValue Android android,
        @DefaultValue ToolGuard toolGuard,
        @DefaultValue Nodes nodes) {

    @ConstructorBinding
    public MossPortalProperties {
        host = host == null
                ? new Host(null, null, null, null, null, null, 0, null, null, null, null, 5, 2)
                : host;
        storage = storage == null ? new Storage(null, null) : storage;
        dsh = dsh == null ? new Dsh(null, null, null, null, null, null, null, null, null) : dsh;
        db = db == null ? new Db(null, null, null, 10) : db;
        android = android == null ? new Android(null, List.of()) : android;
        toolGuard = toolGuard == null
                ? new ToolGuard(false, false, null, null) : toolGuard;
        nodes = nodes == null ? new Nodes(1_048_576) : nodes;
    }

    /** 兼容 v48 之前的 13 参构造（测试/旧配置）；nodes 使用默认。 */
    public MossPortalProperties(String tenantId, String tenantName, String allowedSub,
                                String requiredRole, String audience, String baseUrl,
                                Duration sessionAbsolute, Host host, Storage storage, Dsh dsh,
                                Db db, Android android, ToolGuard toolGuard) {
        this(tenantId, tenantName, allowedSub, requiredRole, audience, baseUrl, sessionAbsolute,
                host, storage, dsh, db, android, toolGuard, new Nodes(1_048_576));
    }

    /**
     * 入口准入：空名单时按 Grand Theory 的授权开放，任何拿到 {@code aud=moss} +
     * {@code moss} 角色的 human Principal 都可登录并首次建档；设置后只放行该
     * sub，作为应急收窄。
     */
    public boolean admits(String sub) {
        if (sub == null || sub.isBlank()) {
            return false;
        }
        return allowedSub == null || allowedSub.isBlank() || allowedSub.equals(sub);
    }

    public boolean singlePrincipalOnly() {
        return allowedSub != null && !allowedSub.isBlank();
    }

    public MossConfig toMossConfig() {
        boolean enforceIsolation = switch (storage.fileIsolation()) {
            case "required" -> true;
            case "off" -> false;
            default -> throw new IllegalStateException(
                    "moss.portal.storage.file-isolation 只能是 required 或 off: "
                            + storage.fileIsolation());
        };
        DshSettings dshSettings = new DshSettings(
                dsh.version(), dsh.profile(), dsh.provider(), dsh.model(),
                dsh.baseHome(), dsh.apiKeyEnv(), dsh.requestTimeout(),
                dsh.shutdownGrace(), dsh.command());
        PostgresSettings database = database();
        ToolGuardSettings guard = new ToolGuardSettings(
                toolGuard.enabled(), toolGuard.approvalsEnabled(),
                toolGuard.approvalTimeout(), toolGuard.tenantApprover());
        return new MossConfig(
                tenantId, tenantName, "grandtheory", null, null,
                storage.root(), enforceIsolation, dshSettings, database,
                host.idle(), host.reapInterval(), Duration.ofSeconds(10),
                Duration.ofSeconds(30), guard, MossConfig.skillmasterKeys(System.getenv()));
    }

    private PostgresSettings database() {
        boolean any = notBlank(db.url()) || notBlank(db.user()) || notBlank(db.password());
        if (!any) {
            return null;
        }
        if (!notBlank(db.url()) || !notBlank(db.user()) || db.password() == null) {
            throw new IllegalStateException(
                    "数据库配置不完整：url / user / password 必须同时提供");
        }
        return new PostgresSettings(
                db.url(), db.user(), db.password(), db.poolSize());
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    public record Host(
            @DefaultValue("moss-web") String profile,
            List<String> command,
            Path cwd,
            Path root,
            Path moduleRoot,
            @DefaultValue("127.0.0.1") String bind,
            @DefaultValue("0") int port,
            @DefaultValue("8h") Duration idle,
            @DefaultValue("1m") Duration reapInterval,
            @DefaultValue("240s") Duration startTimeout,
            List<String> toolGuardAllow,
            @DefaultValue("5") int maxActive,
            @DefaultValue("2") int maxStarting) {

        public Host {
            profile = profile == null || profile.isBlank() ? "moss-web" : profile;
            command = command == null || command.isEmpty() ? List.of("dsh") : List.copyOf(command);
            Path cwdDefault = Path.of("").toAbsolutePath().normalize();
            cwd = cwd == null ? cwdDefault : cwd.toAbsolutePath().normalize();
            root = root == null ? cwdDefault : root.toAbsolutePath().normalize();
            moduleRoot = moduleRoot == null ? cwdDefault : moduleRoot.toAbsolutePath().normalize();
            bind = bind == null || bind.isBlank() ? "127.0.0.1" : bind;
            idle = idle == null ? Duration.ofHours(8) : idle;
            reapInterval = reapInterval == null ? Duration.ofMinutes(1) : reapInterval;
            startTimeout = startTimeout == null ? Duration.ofSeconds(240) : startTimeout;
            toolGuardAllow = toolGuardAllow == null ? List.of() : List.copyOf(toolGuardAllow);
            if (maxActive < 1 || maxStarting < 1) {
                throw new IllegalArgumentException("host.max-active / max-starting 必须大于 0");
            }
        }
    }

    public record Storage(
            @DefaultValue("${user.home}/.moss/portal") Path root,
            @DefaultValue("required") String fileIsolation) {

        public Storage {
            Path fallback = Path.of(System.getProperty("user.home"), ".moss", "portal");
            root = root == null ? fallback : root.toAbsolutePath().normalize();
            fileIsolation = fileIsolation == null || fileIsolation.isBlank()
                    ? "required" : fileIsolation;
        }
    }

    public record Dsh(
            @DefaultValue("0.2.3-alpha.3") String version,
            @DefaultValue("moss-poc") String profile,
            @DefaultValue("moss") String provider,
            @DefaultValue("") String model,
            @DefaultValue("${user.home}/.config/moss/dsh-uat") Path baseHome,
            @DefaultValue("") String apiKeyEnv,
            @DefaultValue("60s") Duration requestTimeout,
            @DefaultValue("10s") Duration shutdownGrace,
            List<String> command) {

        public Dsh {
            version = version == null || version.isBlank() ? "0.2.3-alpha.3" : version;
            profile = profile == null || profile.isBlank() ? "moss-poc" : profile;
            provider = provider == null || provider.isBlank() ? "moss" : provider;
            if (model == null || model.isBlank()) {
                model = switch (provider) {
                    case "xiaomi" -> "mimo-v2.6-flash";
                    case "deepseek" -> "deepseek-flash";
                    default -> "auto";
                };
            }
            Path fallback = Path.of(System.getProperty("user.home"), ".config", "moss", "dsh-uat");
            baseHome = baseHome == null ? fallback : baseHome.toAbsolutePath().normalize();
            if (apiKeyEnv == null || apiKeyEnv.isBlank()) {
                apiKeyEnv = "deepseek".equals(provider) ? "DEEPSEEK_API_KEY" : "XIAOMI_API_KEY";
            }
            requestTimeout = requestTimeout == null ? Duration.ofSeconds(60) : requestTimeout;
            shutdownGrace = shutdownGrace == null ? Duration.ofSeconds(10) : shutdownGrace;
            command = command == null ? List.of() : List.copyOf(command);
        }
    }

    public record Db(
            String url,
            String user,
            String password,
            @DefaultValue("10") int poolSize) {
    }

    /** TWA 的 Digital Asset Links：当前环境要声明的包名与签名指纹。 */
    public record Android(
            String packageName,
            List<String> sha256Fingerprints) {

        public Android {
            sha256Fingerprints = sha256Fingerprints == null
                    ? List.of() : List.copyOf(sha256Fingerprints);
        }
    }

    /** 节点出站网关帧上限（v48；不再提供隔离 origin 与本地前端资源缓存）。 */
    public record Nodes(
            @DefaultValue("1048576") int maxFrameBytes) {

        public Nodes {
            if (maxFrameBytes <= 0) {
                maxFrameBytes = 1_048_576;
            }
        }
    }

    public record ToolGuard(
            @DefaultValue("off") boolean enabled,
            @DefaultValue("false") boolean approvalsEnabled,
            @DefaultValue("5m") Duration approvalTimeout,
            String tenantApprover) {

        public ToolGuard {
            approvalTimeout = approvalTimeout == null ? Duration.ofMinutes(5) : approvalTimeout;
        }
    }
}
