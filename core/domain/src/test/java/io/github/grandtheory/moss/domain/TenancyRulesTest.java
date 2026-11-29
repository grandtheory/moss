package io.github.grandtheory.moss.domain;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

/** 领域不变式：非法身份、越界路径、错配归属都必须当场失败。 */
class TenancyRulesTest {

    private static final Instant NOW = Instant.parse("2026-11-29T08:00:00Z");

    @Test
    void humanPrincipalNeedsNoAccountField() {
        assertThatCode(() -> new Principal(
                "p_1", "t_default", PrincipalKind.HUMAN, null, "Alice",
                30000, PrincipalStatus.ACTIVE))
                .doesNotThrowAnyException();
    }

    @Test
    void humanPrincipalCannotHaveOwner() {
        assertThatThrownBy(() -> new Principal(
                "p_1", "t_default", PrincipalKind.HUMAN, "p_owner", "Alice",
                30000, PrincipalStatus.ACTIVE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ownerPrincipalId");
    }

    @Test
    void agentPrincipalMustHaveOwner() {
        assertThatThrownBy(() -> new Principal(
                "p_2", "t_default", PrincipalKind.AGENT, null, "Researcher",
                30001, PrincipalStatus.ACTIVE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ownerPrincipalId");
    }

    @Test
    void identityRejectsInvalidProvider() {
        assertThatThrownBy(() -> new PrincipalIdentity(
                "t_default", "p_1", "Feishu", "on_1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("provider");
    }

    @Test
    void identityRequiresExternalId() {
        assertThatThrownBy(() -> new PrincipalIdentity(
                "t_default", "p_1", "feishu", " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("externalId");
    }

    @Test
    void identityRejectsControlCharacters() {
        assertThatThrownBy(() -> new PrincipalIdentity(
                "t_default", "p_1", "feishu", "on_\nmalicious"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");
    }

    @Test
    void osUidMustBePositive() {
        assertThatThrownBy(() -> new Principal(
                "p_1", "t_default", PrincipalKind.HUMAN, null, "Alice",
                0, PrincipalStatus.ACTIVE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("osUid");
    }

    @Test
    void workspaceRejectsAbsolutePath() {
        assertThatThrownBy(() -> new Workspace(
                "ws_1", "t_default", "p_1", "/etc/passwd", WorkspaceStatus.ACTIVE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("绝对路径");
    }

    @Test
    void workspaceRejectsParentTraversal() {
        assertThatThrownBy(() -> new Workspace(
                "ws_1", "t_default", "p_1",
                "tenants/t_default/principals/p_1/../../p_2", WorkspaceStatus.ACTIVE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能包含 ..");
    }

    @Test
    void routableAcceptsConsistentOwnership() {
        assertThatCode(() -> TenancyRules.requireRoutable(
                tenant(), human(), workspace("ws_1", "p_1"), agent("main@p_1", "p_1")))
                .doesNotThrowAnyException();
    }

    @Test
    void routableRejectsForeignWorkspace() {
        assertThatThrownBy(() -> TenancyRules.requireRoutable(
                tenant(), human(), workspace("ws_2", "p_2"), agent("main@p_1", "p_1")))
                .isInstanceOf(TenancyAccessException.class)
                .hasMessageContaining("Workspace");
    }

    @Test
    void routableRejectsDisabledAgent() {
        Agent disabled = new Agent(
                "main@p_1", "t_default", "p_1", AgentKind.MAIN, "main", AgentStatus.DISABLED);

        assertThatThrownBy(() -> TenancyRules.requireRoutable(
                tenant(), human(), workspace("ws_1", "p_1"), disabled))
                .isInstanceOf(TenancyAccessException.class)
                .hasMessageContaining("Agent");
    }

    @Test
    void sessionScopeMustMatchContext() {
        Session foreign = new Session(
                "s_1",
                new SessionScope("t_default", "p_2", "ws_2", "main@p_2"),
                SessionStatus.ACTIVE,
                NOW);

        assertThatThrownBy(() -> TenancyRules.requireSessionScope(
                foreign, tenant(), human(), workspace("ws_1", "p_1"), agent("main@p_1", "p_1")))
                .isInstanceOf(TenancyAccessException.class)
                .hasMessageContaining("Session");
    }

    @Test
    void endedSessionCannotBeUsed() {
        Session ended = new Session(
                "s_1",
                new SessionScope("t_default", "p_1", "ws_1", "main@p_1"),
                SessionStatus.ENDED,
                NOW);

        assertThatThrownBy(() -> TenancyRules.requireSessionScope(
                ended, tenant(), human(), workspace("ws_1", "p_1"), agent("main@p_1", "p_1")))
                .isInstanceOf(TenancyAccessException.class)
                .hasMessageContaining("已结束");
    }

    private static Tenant tenant() {
        return new Tenant("t_default", "Default", TenantStatus.ACTIVE);
    }

    private static Principal human() {
        return new Principal(
                "p_1", "t_default", PrincipalKind.HUMAN, null, "Alice",
                30000, PrincipalStatus.ACTIVE);
    }

    private static Workspace workspace(String workspaceId, String principalId) {
        return new Workspace(
                workspaceId, "t_default", principalId,
                "tenants/t_default/principals/" + principalId, WorkspaceStatus.ACTIVE);
    }

    private static Agent agent(String agentId, String principalId) {
        return new Agent(
                agentId, "t_default", principalId, AgentKind.MAIN, "main", AgentStatus.ACTIVE);
    }
}
