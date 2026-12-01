package io.github.grandtheory.moss.harness;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.toolguard.IssuedCredential;
import io.github.grandtheory.moss.application.toolguard.ToolActor;
import io.github.grandtheory.moss.application.toolguard.ToolGuardCredentials;

/** 每个 DSH Runtime 一个 token；token 绑定 actor/session/workspace，不能跨身份复用。 */
final class ToolGuardTokenRegistry implements ToolGuardCredentials {

    record Binding(String token, ToolActor actor, Path workspaceRoot,
                   String sessionId, String baseUrl) {
    }

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Binding> tokens = new ConcurrentHashMap<>();
    private volatile String baseUrl;

    void baseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    String baseUrl() {
        return baseUrl;
    }

    @Override
    public Optional<IssuedCredential> issue(String sessionId, RuntimeLocation location,
                                           AgentRuntimeConfig config) {
        String url = baseUrl;
        if (url == null) {
            // guard 已启用但端点尚未启动：宁可让 Runtime 启动失败，也不能无 token 放行。
            throw new IllegalStateException("Tool Guard 服务未启动，不能签发 token");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        ToolActor actor = new ToolActor(location.tenantId(), location.principalId(),
                location.workspaceId(), config.definition().agentId());
        tokens.put(token, new Binding(token, actor, location.workspaceRoot(), sessionId, url));
        return Optional.of(new IssuedCredential(token, url));
    }

    @Override
    public void revoke(String token) {
        if (token != null) {
            tokens.remove(token);
        }
    }

    Optional<Binding> resolve(String token) {
        return token == null ? Optional.empty() : Optional.ofNullable(tokens.get(token));
    }
}
