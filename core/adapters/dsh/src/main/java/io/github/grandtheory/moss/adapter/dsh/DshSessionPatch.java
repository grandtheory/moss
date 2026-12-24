package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;

import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.domain.ModelProvider;
import io.github.grandtheory.moss.domain.ProviderModel;

/**
 * 每个 Principal 当前 open Session 的 DSH patch：sessions 根、Provider 目录、
 * Agent 默认模型与 persona。
 *
 * <p>路径是 {@code <principal>/session-root.patch.yml}，同一 scope 的 open session 共用；
 * K1 每个 scope 只有一个 open session（sessions_one_open），多 Agent/多会话并发前需要
 * 改成 per-session 路径。所有值都从已经校验过的领域对象来；这里只负责安全的
 * YAML 序列化与原子写入。
 */
final class DshSessionPatch {

    /** 自动路由 provider 的 api 标记；它由 moss-model-router 插件注册，不写进 llm-pi-ai。 */
    static final String AUTO_API = ModelProvider.MOSS_AUTO_ROUTE;

    private DshSessionPatch() {
    }

    static String render(RuntimeLocation location, AgentRuntimeConfig config,
                         List<ModelProvider> providers) {
        return render(location, config, providers, null, null);
    }

    static String render(RuntimeLocation location, AgentRuntimeConfig config,
                         List<ModelProvider> providers, Path toolGuardPlugin) {
        return render(location, config, providers, toolGuardPlugin, null);
    }

    static String render(RuntimeLocation location, AgentRuntimeConfig config,
                         List<ModelProvider> providers, Path toolGuardPlugin,
                         Path modelRouterPlugin) {
        String sessions = quote(location.sessionsRoot().toAbsolutePath().normalize().toString());
        String storages = quote(location.sessionsRoot().getParent()
                .resolve("storages").toAbsolutePath().normalize().toString());
        StringBuilder yaml = new StringBuilder();
        yaml.append("- id: session-persistence-jsonl\n")
                .append("  config:\n")
                .append("    root: ").append(sessions).append('\n')
                .append("- id: storage-json\n")
                .append("  config:\n")
                .append("    root: ").append(storages).append('\n')
                .append("- id: llm-pi-ai\n")
                .append("  config:\n")
                .append("    providers:\n");
        for (ModelProvider provider : providers) {
            if (AUTO_API.equals(provider.api())) {
                continue;
            }
            appendProvider(yaml, provider);
        }
        yaml.append("- id: agent-default-model\n")
                .append("  config:\n")
                .append("    provider: ").append(quote(config.selection().providerId())).append('\n')
                .append("    model: ").append(quote(config.selection().modelId())).append('\n');
        if (config.selection().reasoningEffort() != null) {
            yaml.append("    reasoningEffort: ")
                    .append(quote(config.selection().reasoningEffort())).append('\n');
        }
        yaml.append("- id: system-prompt\n")
                .append("  config:\n")
                .append("    personaPrefix: ").append(quote(config.definition().personaPrefix()))
                .append('\n')
                .append("    personaSuffix: ").append(quote(config.definition().personaSuffix()))
                .append('\n');
        if (modelRouterPlugin != null || toolGuardPlugin != null) {
            yaml.append("- insert:\n");
            if (modelRouterPlugin != null) {
                yaml.append("    - id: moss-model-router\n")
                        .append("      name: ")
                        .append(quote(modelRouterPlugin.toAbsolutePath().normalize().toString()))
                        .append('\n');
            }
            if (toolGuardPlugin != null) {
                yaml.append("    - id: moss-tool-guard\n")
                        .append("      name: ")
                        .append(quote(toolGuardPlugin.toAbsolutePath().normalize().toString()))
                        .append('\n');
            }
        }
        return yaml.toString();
    }

    static void write(Path patch, String content) throws IOException {
        if (Files.exists(patch) && content.equals(Files.readString(patch, StandardCharsets.UTF_8))) {
            return;
        }
        Path temp = Files.createTempFile(patch.getParent(), "session-root-", ".tmp");
        Files.writeString(temp, content, StandardCharsets.UTF_8,
                StandardOpenOption.TRUNCATE_EXISTING);
        try {
            Files.move(temp, patch,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temp, patch, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 清理失败不能覆盖 move 的原始异常
            }
        }
    }

    private static void appendProvider(StringBuilder yaml, ModelProvider provider) {
        yaml.append("      ").append(quote(provider.providerId())).append(":\n")
                .append("        displayName: ").append(quote(provider.displayName())).append('\n')
                .append("        api: ").append(quote(provider.api())).append('\n')
                .append("        baseURL: ").append(quote(provider.baseUrl())).append('\n');
        if (provider.apiKeyEnv() != null) {
            yaml.append("        apiKeyEnv: ").append(quote(provider.apiKeyEnv())).append('\n');
        }
        // allowEmptySignature 只对 Anthropic Messages 协议有意义；真 Claude 的
        // thinking 签名必需，不能因为 provider 声明了就全局放开。
        if (provider.compatibility().allowUnsignedThinking()
                && ModelProvider.ANTHROPIC_MESSAGES.equals(provider.api())) {
            yaml.append("        compat:\n")
                    .append("          allowEmptySignature: true\n");
        }
        yaml.append("        models:\n");
        for (ProviderModel model : provider.models()) {
            yaml.append("          - id: ").append(quote(model.modelId())).append('\n')
                    .append("            name: ").append(quote(model.displayName())).append('\n')
                    .append("            contextWindow: ").append(model.contextWindow()).append('\n');
            if (!model.reasoningEfforts().isEmpty()) {
                yaml.append("            reasoningEfforts:\n");
                for (String effort : model.reasoningEfforts()) {
                    yaml.append("              ").append(quote(effort)).append(": ")
                            .append(quote(effort)).append('\n');
                }
            }
        }
    }

    /** YAML 双引号标量；拒绝裸拼接，控制字符转义。 */
    static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            switch (current) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\t' -> out.append("\\t");
                case '\r' -> out.append("\\r");
                // YAML 1.1 把这两个当换行；显式转义避免内容被折行改写。
                case 0x2028 -> out.append("\\u2028");
                case 0x2029 -> out.append("\\u2029");
                default -> {
                    if (Character.isISOControl(current)) {
                        out.append(String.format("\\u%04x", (int) current));
                    } else {
                        out.append(current);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
