package io.github.grandtheory.moss.portal.web;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.github.grandtheory.moss.application.ConfirmationException;
import io.github.grandtheory.moss.application.ConfirmationService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.NodePreferenceService;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.domain.ConfirmationProposal;
import io.github.grandtheory.moss.domain.ConfirmationStatus;
import io.github.grandtheory.moss.domain.Node;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.node.NodeEmbedTicketService;
import io.github.grandtheory.moss.portal.node.NodeGatewayService;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

/** 节点管理、嵌入与确认卡片的浏览器 API（OIDC 会话 + 手工同源 Origin 校验）。 */
@RestController
@RequestMapping("/portal/api")
public class NodeApiController {

    private final NodeRegistryService registry;
    private final NodePreferenceService preferences;
    private final ConfirmationService confirmations;
    private final NodeEmbedTicketService tickets;
    private final NodeGatewayService gateway;
    private final MossPortalProperties properties;

    public NodeApiController(NodeRegistryService registry, NodePreferenceService preferences,
                             ConfirmationService confirmations, NodeEmbedTicketService tickets,
                             NodeGatewayService gateway, MossPortalProperties properties) {
        this.registry = registry;
        this.preferences = preferences;
        this.confirmations = confirmations;
        this.tickets = tickets;
        this.gateway = gateway;
        this.properties = properties;
    }

    @GetMapping("/nodes")
    public Map<String, Object> nodes(@AuthenticationPrincipal MossOidcUser user) {
        MossOidcUser who = requireUser(user);
        String tenantId = who.identity().tenant().tenantId();
        String principalId = who.identity().principal().principalId();
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (NodeRegistryService.NodeView view : registry.listNodes(tenantId, principalId)) {
            nodes.add(nodeView(view));
        }
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("minAgentVersion", registry.policy().minAgentVersion());
        defaults.put("minDshVersion", registry.policy().minDshVersion());
        NodeRegistryService.PairingStatus pairing =
                registry.pairingStatus(tenantId, principalId);
        Map<String, Object> pairingMap = new LinkedHashMap<>();
        pairingMap.put("active", pairing.active());
        if (pairing.expiresAt() != null) {
            pairingMap.put("expiresAt", pairing.expiresAt().toString());
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("nodes", nodes);
        response.put("defaults", defaults);
        response.put("pairing", pairingMap);
        response.put("preference", preferenceView(
                preferences.get(tenantId, principalId)));
        return response;
    }

    @PostMapping("/nodes/pairing-codes")
    public Map<String, Object> createPairingCode(
            @AuthenticationPrincipal MossOidcUser user, HttpServletRequest request)
            throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        NodeRegistryService.PairingCreated created = registry.createPairingCode(
                who.identity().principal(), who.identity().workspace());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("code", created.code());
        response.put("expiresAt", created.expiresAt().toString());
        return response;
    }

    @PostMapping("/nodes/{nodeId}/revoke")
    public Map<String, Object> revoke(@AuthenticationPrincipal MossOidcUser user,
                                      @PathVariable String nodeId,
                                      HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        Node revoked = registry.revoke(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), nodeId);
        gateway.disconnectNode(nodeId);
        tickets.revokeNode(nodeId);
        return nodeView(registry.view(revoked));
    }

    @GetMapping("/nodes/preference")
    public Map<String, Object> preference(@AuthenticationPrincipal MossOidcUser user) {
        MossOidcUser who = requireUser(user);
        return preferenceView(preferences.get(who.identity().tenant().tenantId(),
                who.identity().principal().principalId()));
    }

    @PutMapping("/nodes/preference")
    public Map<String, Object> savePreference(@AuthenticationPrincipal MossOidcUser user,
                                              @RequestBody(required = false) Map<String, Object> body,
                                              HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        String raw = null;
        if (body != null && body.get("defaultNodeId") != null) {
            raw = body.get("defaultNodeId").toString();
        }
        NodePreferenceService.PreferenceView saved = preferences.save(
                who.identity().principal(), raw);
        return preferenceView(saved);
    }

    @PostMapping("/nodes/{nodeId}/embed")
    public Map<String, Object> embed(@AuthenticationPrincipal MossOidcUser user,
                                     @PathVariable String nodeId,
                                     @RequestBody(required = false) Map<String, Object> body,
                                     HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        Object sessionValue = body == null ? null : body.get("sessionId");
        String sessionId = sessionValue == null ? null : sessionValue.toString();
        if (sessionId == null || sessionId.isBlank()) {
            throw new NodeException("E_SESSION_NOT_FOUND", "会话不存在或无权访问");
        }
        NodeEmbedTicketService.Issued issued;
        try {
            issued = tickets.issue(who.identity().tenant().tenantId(),
                    who.identity().principal().principalId(), who.displayName(),
                    nodeId, sessionId);
        } catch (NodeException failure) {
            if (NodeException.NOT_FOUND.equals(failure.code())) {
                throw new NodeException("E_SESSION_NOT_FOUND", failure.getMessage());
            }
            throw failure;
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("url", issued.url());
        response.put("expiresAt", issued.expiresAt().toString());
        return response;
    }

    @GetMapping("/confirmations")
    public Map<String, Object> listConfirmations(
            @AuthenticationPrincipal MossOidcUser user,
            @RequestParam(value = "mainSessionId", required = false) String mainSessionId) {
        MossOidcUser who = requireUser(user);
        if (mainSessionId == null || mainSessionId.isBlank()) {
            throw new ConfirmationException(ConfirmationException.INVALID, "缺少 mainSessionId");
        }
        List<Map<String, Object>> proposals = new ArrayList<>();
        for (ConfirmationService.ProposalView view : confirmations.listForMain(
                who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), mainSessionId, 100)) {
            proposals.add(proposalView(view));
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("proposals", proposals);
        return response;
    }

    @PostMapping("/confirmations/{proposalId}/token")
    public Map<String, Object> issueToken(@AuthenticationPrincipal MossOidcUser user,
                                          @PathVariable String proposalId,
                                          HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        ConfirmationService.TokenIssued token = confirmations.issueBrowserToken(
                who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), proposalId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("confirmToken", token.token());
        response.put("expiresAt", token.expiresAt().toString());
        return response;
    }

    @PostMapping("/confirmations/{proposalId}/confirm")
    public ResponseEntity<Map<String, Object>> confirm(
            @AuthenticationPrincipal MossOidcUser user,
            @PathVariable String proposalId,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        String token = text(body, "confirmToken");
        ConfirmationService.ProposalEdits edits = new ConfirmationService.ProposalEdits(
                rawText(body, "title"), rawText(body, "description"),
                rawText(body, "nodeId"), rawText(body, "taskId"), rawText(body, "brief"));
        ConfirmationProposal updated = confirmations.confirm(
                who.identity().principal(), who.identity().workspace(),
                proposalId, token, edits);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("proposal", proposalView(confirmations.view(updated)));
        return ResponseEntity.accepted().body(response);
    }

    @PostMapping("/confirmations/{proposalId}/cancel")
    public Map<String, Object> cancel(@AuthenticationPrincipal MossOidcUser user,
                                      @PathVariable String proposalId,
                                      HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        ConfirmationProposal updated = confirmations.cancel(
                who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), proposalId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("proposal", proposalView(confirmations.view(updated)));
        return response;
    }

    private static Map<String, Object> nodeView(NodeRegistryService.NodeView view) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("nodeId", view.nodeId());
        node.put("name", view.name());
        node.put("status", view.status() == null ? "unknown" : view.status().wire());
        if (view.reason() != null) {
            node.put("reason", view.reason());
        }
        if (view.lastSeenAt() != null) {
            node.put("lastSeenAt", view.lastSeenAt().toString());
        }
        if (view.version() != null) {
            node.put("version", view.version());
        }
        if (view.agentVersion() != null) {
            node.put("agentVersion", view.agentVersion());
        }
        if (view.dshVersion() != null) {
            node.put("dshVersion", view.dshVersion());
        }
        if (view.protocolVersion() != null) {
            node.put("protocolVersion", view.protocolVersion());
        }
        if (view.mossHome() != null) {
            node.put("mossHome", view.mossHome());
        }
        node.put("builtin", view.builtin());
        if (view.revokedAt() != null) {
            node.put("revokedAt", view.revokedAt().toString());
        }
        return node;
    }

    private static Map<String, Object> preferenceView(
            NodePreferenceService.PreferenceView preference) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("defaultNodeId", preference == null ? null : preference.defaultNodeId());
        if (preference != null && preference.unavailable() != null) {
            view.put("unavailable", nodeView(preference.unavailable()));
        }
        return view;
    }

    private static Map<String, Object> proposalView(ConfirmationService.ProposalView view) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("proposalId", view.proposalId());
        node.put("planId", view.planId());
        node.put("batchId", view.batchId());
        node.put("targetIndex", view.targetIndex());
        node.put("kind", view.kind());
        node.put("status", view.status());
        node.put("title", view.title());
        node.put("description", view.description());
        node.put("label", view.label());
        node.put("brief", view.brief());
        node.put("taskId", view.taskId());
        node.put("taskTitle", view.taskTitle());
        node.put("nodeId", view.nodeId());
        node.put("nodeName", view.nodeName());
        node.put("nodeStatus", view.nodeStatus());
        node.put("nodeReason", view.nodeReason());
        node.put("mossHome", view.mossHome());
        node.put("projectDir", view.projectDir());
        node.put("proposedTaskId", view.proposedTaskId());
        node.put("proposedSessionId", view.proposedSessionId());
        node.put("anchorMessageId", view.anchorMessageId());
        node.put("createdAt", view.createdAt() == null ? null : view.createdAt().toString());
        node.put("expiresAt", view.expiresAt() == null ? null : view.expiresAt().toString());
        node.put("confirmedAt", view.confirmedAt() == null ? null : view.confirmedAt().toString());
        node.put("completedAt", view.completedAt() == null ? null : view.completedAt().toString());
        node.put("errorCode", view.errorCode());
        node.put("errorMessage", view.errorMessage());
        if (view.result() != null) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("taskId", view.result().taskId());
            result.put("sessionId", view.result().sessionId());
            result.put("assignmentId", view.result().assignmentId());
            result.put("projectDir", view.result().projectDir());
            result.put("nodeId", view.result().nodeId());
            result.put("message", view.result().message());
            node.put("result", result);
        } else {
            node.put("result", null);
        }
        return node;
    }

    private void requireOrigin(HttpServletRequest request) {
        String method = request.getMethod().toUpperCase(Locale.ROOT);
        if ("GET".equals(method) || "HEAD".equals(method)) {
            return;
        }
        String origin = request.getHeader("Origin");
        String base = properties.baseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (origin == null || !origin.equals(base)) {
            throw new NodeException("E_ORIGIN_DENIED", "跨源请求被拒绝");
        }
    }

    private static MossOidcUser requireUser(MossOidcUser user) {
        if (user == null) {
            throw new NodeException(NodeException.ACCESS_DENIED, "未登录");
        }
        return user;
    }

    private static String text(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return text.isBlank() ? null : text;
    }

    /** 确认编辑需要区分“字段未提交”(null) 与“显式清空”(空串)。 */
    private static String rawText(Map<String, Object> body, String key) {
        if (body == null || !body.containsKey(key)) {
            return null;
        }
        Object value = body.get(key);
        return value == null ? null : value.toString();
    }
}
