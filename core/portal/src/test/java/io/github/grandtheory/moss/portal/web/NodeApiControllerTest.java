package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.ConfirmationService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.NodePreferenceService;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.ConfirmationKind;
import io.github.grandtheory.moss.domain.ConfirmationProposal;
import io.github.grandtheory.moss.domain.ConfirmationResult;
import io.github.grandtheory.moss.domain.ConfirmationStatus;
import io.github.grandtheory.moss.domain.ConfirmationTarget;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.node.NodeEmbedTicketService;
import io.github.grandtheory.moss.portal.node.NodeGatewayService;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

class NodeApiControllerTest {

    private final NodeRegistryService registry = mock(NodeRegistryService.class);
    private final NodePreferenceService preferences = mock(NodePreferenceService.class);
    private final ConfirmationService confirmations = mock(ConfirmationService.class);
    private final NodeEmbedTicketService tickets = mock(NodeEmbedTicketService.class);
    private final NodeGatewayService gateway = mock(NodeGatewayService.class);
    private final MossPortalProperties properties = new MossPortalProperties(
            "t_default", "Default", null, "moss", "moss",
            "https://moss.example.com", Duration.ofDays(7),
            null, null, null, null,
            new MossPortalProperties.Android(null, List.of()), null,
                null
            );
    private final NodeApiController controller = new NodeApiController(
            registry, preferences, confirmations, tickets, gateway, properties);

    private final Principal principal = new Principal(
            "p_1", "t_1", PrincipalKind.HUMAN, null, "李", 30001, PrincipalStatus.ACTIVE);
    private final PrincipalContext identity = new PrincipalContext(
            new Tenant("t_1", "Test", TenantStatus.ACTIVE), principal,
            new Workspace("w_1", "t_1", "p_1",
                    Workspace.relativePathFor("t_1", "p_1"), WorkspaceStatus.ACTIVE),
            new Agent("main@p_1", "t_1", "p_1", AgentKind.MAIN, "main", AgentStatus.ACTIVE));
    private final MossOidcUser user = mock(MossOidcUser.class);

    NodeApiControllerTest() {
        when(user.identity()).thenReturn(identity);
        when(user.displayName()).thenReturn("李");
        when(registry.policy()).thenReturn(
                io.github.grandtheory.moss.application.NodePolicy.defaults());
        when(registry.pairingStatus("t_1", "p_1")).thenReturn(
                new NodeRegistryService.PairingStatus(false, null));
        when(preferences.get("t_1", "p_1")).thenReturn(
                new NodePreferenceService.PreferenceView(null, null));
    }

    @Test
    void listsNodesWithBuiltinServerDefaultsAndPreference() {
        NodeRegistryService.NodeView local = new NodeRegistryService.NodeView(
                "nd-1", "我的 Mac", NodeStatus.ONLINE, null,
                Instant.parse("2026-12-24T00:00:00Z"), "0.1.0", "0.1.0",
                "0.2.3-alpha.3", "moss.node.v1", "/Users/me/Moss", false, null);
        when(registry.listNodes("t_1", "p_1")).thenReturn(
                List.of(NodeRegistryService.serverView(), local));
        Map<String, Object> result = controller.nodes(user);
        assertThat((List<?>) result.get("nodes")).hasSize(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> first = ((List<Map<String, Object>>) result.get("nodes")).get(0);
        assertThat(first.get("nodeId")).isEqualTo("server");
        assertThat(first.get("builtin")).isEqualTo(true);
        assertThat(result).containsKeys("nodes", "defaults", "pairing", "preference");
    }

    @Test
    void pairingCodeAndRevokeRequireSameOriginAndDisconnectNode() throws Exception {
        HttpServletRequest cross = mock(HttpServletRequest.class);
        when(cross.getMethod()).thenReturn("POST");
        when(cross.getHeader("Origin")).thenReturn("https://evil.example.com");
        assertThatThrownBy(() -> controller.createPairingCode(user, cross))
                .isInstanceOf(NodeException.class)
                .extracting("code").isEqualTo("E_ORIGIN_DENIED");

        HttpServletRequest same = mock(HttpServletRequest.class);
        when(same.getMethod()).thenReturn("POST");
        when(same.getHeader("Origin")).thenReturn("https://moss.example.com");
        when(registry.createPairingCode(principal, identity.workspace()))
                .thenReturn(new NodeRegistryService.PairingCreated(
                        "MOSS-ABCDEFGH", Instant.parse("2026-12-24T00:15:00Z")));
        Map<String, Object> paired = controller.createPairingCode(user, same);
        assertThat(paired.get("code")).isEqualTo("MOSS-ABCDEFGH");

        io.github.grandtheory.moss.domain.Node revoked = new io.github.grandtheory.moss.domain.Node(
                "nd-1", "我的 Mac", "hash", "0.1.0", "moss.node.v1",
                "0.2.3-alpha.3", "/Users/me/Moss", "{}",
                Instant.parse("2026-12-24T00:00:00Z"), Instant.parse("2026-12-24T00:00:00Z"),
                Instant.parse("2026-12-24T00:10:00Z"));
        when(registry.revoke("t_1", "p_1", "nd-1")).thenReturn(revoked);
        when(registry.view(revoked)).thenReturn(localView("revoked"));
        Map<String, Object> result = controller.revoke(user, "nd-1", same);
        verify(gateway).disconnectNode("nd-1");
        verify(tickets).revokeNode("nd-1");
        assertThat(result.get("status")).isEqualTo("revoked");
    }

    @Test
    void embedIssuesTicketAndMapsMissingSessionToSessionNotFound() throws Exception {
        HttpServletRequest same = mock(HttpServletRequest.class);
        when(same.getMethod()).thenReturn("POST");
        when(same.getHeader("Origin")).thenReturn("https://moss.example.com");
        when(tickets.issue("t_1", "p_1", "李", "nd-1", "s_1"))
                .thenReturn(new NodeEmbedTicketService.Issued(
                        "https://node-nd-1.moss.example.com/__moss/auth?ticket=t&session=s_1",
                        Instant.parse("2026-12-24T00:01:00Z"), "t", "s_1"));
        Map<String, Object> result = controller.embed(user, "nd-1", Map.of("sessionId", "s_1"), same);
        assertThat((String) result.get("url")).contains("/__moss/auth?ticket=");
        when(tickets.issue("t_1", "p_1", "李", "nd-1", "s_missing"))
                .thenThrow(new NodeException(NodeException.NOT_FOUND, "会话不可用"));
        assertThatThrownBy(() -> controller.embed(
                user, "nd-1", Map.of("sessionId", "s_missing"), same))
                .isInstanceOf(NodeException.class)
                .extracting("code").isEqualTo("E_SESSION_NOT_FOUND");
    }

    @Test
    void confirmationTokenConfirmAndCancelDelegateToSharedService() throws Exception {
        HttpServletRequest same = mock(HttpServletRequest.class);
        when(same.getMethod()).thenReturn("POST");
        when(same.getHeader("Origin")).thenReturn("https://moss.example.com");
        when(confirmations.issueBrowserToken("t_1", "p_1", "cp_1"))
                .thenReturn(new ConfirmationService.TokenIssued(
                        "one-time-token", Instant.parse("2026-12-24T00:15:00Z")));
        Map<String, Object> token = controller.issueToken(user, "cp_1", same);
        assertThat(token.get("confirmToken")).isEqualTo("one-time-token");

        ConfirmationProposal proposal = new ConfirmationProposal(
                "cp_1", "dp_1", "db_1", 0, "t_1", "p_1", "w_1", "s_main",
                ConfirmationKind.CREATE_PROJECT, ConfirmationStatus.EXECUTING,
                "{}", null, Instant.parse("2026-12-24T00:15:00Z"),
                Instant.parse("2026-12-24T00:00:00Z"),
                Instant.parse("2026-12-24T00:01:00Z"), null, "clm_1", null,
                Instant.parse("2026-12-24T00:02:00Z"), null, null, null);
        when(confirmations.confirm(eq(principal), eq(identity.workspace()), eq("cp_1"),
                eq("one-time-token"), any())).thenReturn(proposal);
        when(confirmations.view(any())).thenReturn(new ConfirmationService.ProposalView(
                "cp_1", "dp_1", "db_1", 0, "create_project", "executing",
                "官网改版", "新描述", null, null, null, null,
                "nd-1", "我的 Mac", "online", null, "/Users/me/Moss",
                "projects/官网改版", "t_prop", null, null,
                Instant.parse("2026-12-24T00:00:00Z"), Instant.parse("2026-12-24T00:15:00Z"),
                Instant.parse("2026-12-24T00:01:00Z"), null, null, null, null));
        var response = controller.confirm(user, "cp_1", Map.of(
                "confirmToken", "one-time-token",
                "title", "官网改版", "description", "新描述",
                "nodeId", "nd-1"), same);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.containsKey("proposal")).isTrue();

        when(confirmations.cancel("t_1", "p_1", "cp_1")).thenReturn(proposal);
        Map<String, Object> cancelled = controller.cancel(user, "cp_1", same);
        assertThat(cancelled).containsKey("proposal");
        verify(confirmations).cancel("t_1", "p_1", "cp_1");
    }

    private static NodeRegistryService.NodeView localView(String status) {
        return new NodeRegistryService.NodeView(
                "nd-1", "我的 Mac", NodeStatus.valueOf(status.toUpperCase()), null,
                Instant.parse("2026-12-24T00:00:00Z"), "0.1.0", "0.1.0",
                "0.2.3-alpha.3", "moss.node.v1", "/Users/me/Moss", false,
                Instant.parse("2026-12-24T00:10:00Z"));
    }
}
