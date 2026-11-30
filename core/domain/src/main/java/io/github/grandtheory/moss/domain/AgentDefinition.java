package io.github.grandtheory.moss.domain;

import java.nio.charset.StandardCharsets;

/**
 * Agent 的默认配置：默认模型与 persona 文本。
 *
 * <p>Provider 的 baseURL、密钥、工具策略不在这里；那些是全局配置或后续单元。
 */
public record AgentDefinition(
        String tenantId,
        String principalId,
        String agentId,
        ModelSelection defaultModel,
        String personaPrefix,
        String personaSuffix) {

    private static final int MAX_PERSONA_BYTES = 32 * 1024;

    public AgentDefinition {
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(agentId, "agentId");
        DomainChecks.requirePresent(defaultModel, "defaultModel");
        personaPrefix = normalizePersona(personaPrefix, "personaPrefix");
        personaSuffix = normalizePersona(personaSuffix, "personaSuffix");
    }

    private static String normalizePersona(String value, String field) {
        String text = value == null ? "" : value;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_PERSONA_BYTES) {
            throw new IllegalArgumentException(field + " 超过 32 KiB: " + bytes.length);
        }
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '\n' || current == '\t') {
                continue;
            }
            if (Character.isISOControl(current)) {
                throw new IllegalArgumentException(field + " 含控制字符");
            }
        }
        return text;
    }
}
