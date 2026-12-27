package io.github.grandtheory.moss.harness;

import java.util.Locale;
import java.util.Map;

/**
 * DSH Host 子进程的环境白名单/脱敏。
 *
 * <p>Host 里的 Agent 工具不能看到网关的数据库、云凭据或 portal 的 OIDC/Spring
 * 配置；模型 key 是明确的例外（当前只保留 {@code XIAOMI_API_KEY} 与
 * {@code DEEPSEEK_API_KEY}）。
 */
public final class HostEnvironment {

    private HostEnvironment() {
    }

    public static void scrub(Map<String, String> env) {
        env.keySet().removeIf(key -> {
            if ("XIAOMI_API_KEY".equals(key) || "DEEPSEEK_API_KEY".equals(key)) {
                return false;
            }
            String upper = key.toUpperCase(Locale.ROOT);
            return upper.startsWith("MOSS_DB_")
                    || upper.startsWith("MOSS_OIDC_")
                    || upper.startsWith("MOSS_PORTAL_")
                    // 全部 Principal 的 SkillMaster key 只留在 portal；Host 只拿
                    // 自己的那一把（DshWebHost 在 scrub 之后注入）。
                    || upper.equals("MOSS_SKILLMASTER_KEYS")
                    || upper.startsWith("SPRING_")
                    || upper.startsWith("SERVER_")
                    || upper.equals("DATABASE_URL")
                    || upper.equals("PGPASSWORD")
                    || upper.contains("PASSWORD")
                    || upper.contains("SECRET")
                    || upper.contains("TOKEN")
                    || upper.contains("API_KEY")
                    || upper.contains("CREDENTIAL")
                    || upper.contains("ACCESS_KEY");
        });
    }
}
