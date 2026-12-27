package io.github.grandtheory.moss.application.toolguard;

import java.util.Optional;

import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup;

/** 为每个 DSH Runtime 签发/撤销绑定身份的 token；禁用时返回空。 */
public interface ToolGuardCredentials {

    Optional<IssuedCredential> issue(String sessionId,
                                     RuntimeLocationLookup.RuntimeLocation location,
                                     AgentRuntimeConfig config);

    void revoke(String token);

    ToolGuardCredentials NOOP = new ToolGuardCredentials() {
        @Override
        public Optional<IssuedCredential> issue(String sessionId,
                                               RuntimeLocationLookup.RuntimeLocation location,
                                               AgentRuntimeConfig config) {
            return Optional.empty();
        }

        @Override
        public void revoke(String token) {
        }
    };
}
