package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.toolguard.IssuedCredential;

/** T9：guard 未启动不能签发 token；token 绑定身份且可撤销。 */
class ToolGuardTokenRegistryTest {

    @TempDir
    Path tempDir;

    @Test
    void refusesToIssueBeforeTheServerStarts() {
        ToolGuardTokenRegistry registry = new ToolGuardTokenRegistry();

        assertThatThrownBy(() -> registry.issue("s_1", location(), TestAgentRuntimes.config()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未启动");
    }

    @Test
    void issuedTokenResolvesToBoundIdentityAndRevokes() {
        ToolGuardTokenRegistry registry = new ToolGuardTokenRegistry();
        registry.baseUrl("http://127.0.0.1:43210");

        IssuedCredential credential = registry.issue(
                "s_1", location(), TestAgentRuntimes.config()).orElseThrow();

        assertThat(credential.baseUrl()).isEqualTo("http://127.0.0.1:43210");
        assertThat(registry.resolve(credential.token())).get().satisfies(binding -> {
            assertThat(binding.actor().tenantId()).isEqualTo("t_default");
            assertThat(binding.actor().principalId()).isEqualTo("p_1");
            assertThat(binding.actor().workspaceId()).isEqualTo("ws_p_1");
            assertThat(binding.sessionId()).isEqualTo("s_1");
            assertThat(binding.workspaceRoot()).isEqualTo(location().workspaceRoot());
            assertThat(binding.baseUrl()).isEqualTo("http://127.0.0.1:43210");
        });

        registry.revoke(credential.token());
        assertThat(registry.resolve(credential.token())).isEmpty();
        assertThat(registry.resolve(null)).isEmpty();
        assertThat(registry.resolve("unknown")).isEmpty();
    }

    private RuntimeLocation location() {
        Path root = tempDir.resolve("tenants/t_default/principals/p_1").toAbsolutePath();
        return new RuntimeLocation(
                "t_default", "p_1", "ws_p_1", 30000, root,
                root.resolve("workspace"),
                root.resolve("sessions"),
                root.resolve("tmp"),
                root.resolve("home"),
                root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
    }
}
