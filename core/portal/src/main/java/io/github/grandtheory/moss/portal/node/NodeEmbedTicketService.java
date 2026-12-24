package io.github.grandtheory.moss.portal.node;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

import io.github.grandtheory.moss.application.LocalFileService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.harness.MossAssembly;

/** 一次性嵌入 ticket（60s）与节点 origin 的 MOSS_NODE_VIEW 视图 cookie（8h）。 */
@Service
public class NodeEmbedTicketService {

    public static final String VIEW_COOKIE = "MOSS_NODE_VIEW";
    private static final Duration TICKET_TTL = Duration.ofSeconds(60);
    private static final Duration VIEW_TTL = Duration.ofHours(8);

    private final LocalFileService localFiles;
    private final NodeOriginResolver origins;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final Map<String, View> views = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public NodeEmbedTicketService(MossAssembly assembly, NodeOriginResolver origins) {
        this(assembly.localFileService(), origins, Clock.system());
    }

    NodeEmbedTicketService(LocalFileService localFiles, NodeOriginResolver origins, Clock clock) {
        this.localFiles = localFiles;
        this.origins = origins;
        this.clock = clock;
    }

    public record Issued(String url, Instant expiresAt, String ticket, String sessionId) {
    }

    private record Ticket(String tenantId, String principalId, String displayName,
                          String nodeId, String sessionId, Instant expiresAt) {
    }

    public record View(String viewId, String tenantId, String principalId, String displayName,
                       String nodeId, String sessionId, Instant expiresAt) {
    }

    public Issued issue(String tenantId, String principalId, String displayName,
                        String nodeId, String sessionId) {
        localFiles.authorize(tenantId, principalId, nodeId, sessionId);
        Instant now = clock.now();
        String ticketRaw = randomToken();
        Ticket ticket = new Ticket(tenantId, principalId, displayName, nodeId, sessionId,
                now.plus(TICKET_TTL));
        tickets.put(sha256(ticketRaw), ticket);
        cleanup(now);
        String url = origins.originFor(nodeId)
                + "/__moss/auth?ticket=" + urlEncode(ticketRaw)
                + "&session=" + urlEncode(sessionId);
        return new Issued(url, ticket.expiresAt(), ticketRaw, sessionId);
    }

    public View consumeTicket(String ticketRaw, String sessionId) {
        if (ticketRaw == null || ticketRaw.isBlank()) {
            throw new NodeException(NodeException.ACCESS_DENIED, "嵌入凭证无效");
        }
        Ticket ticket = tickets.remove(sha256(ticketRaw));
        if (ticket == null || ticket.expiresAt().isBefore(clock.now())
                || (sessionId != null && !sessionId.isBlank()
                        && !sessionId.equals(ticket.sessionId()))) {
            throw new NodeException(NodeException.ACCESS_DENIED, "嵌入凭证无效或已过期");
        }
        String viewId = randomToken();
        View view = new View(viewId, ticket.tenantId(), ticket.principalId(),
                ticket.displayName(), ticket.nodeId(), ticket.sessionId(),
                clock.now().plus(VIEW_TTL));
        views.put(viewId, view);
        return view;
    }

    public View resolveView(String viewId) {
        if (viewId == null || viewId.isBlank()) {
            return null;
        }
        View view = views.get(viewId);
        if (view == null) {
            return null;
        }
        if (!view.expiresAt().isAfter(clock.now())) {
            views.remove(viewId, view);
            return null;
        }
        return view;
    }

    /** 测试/撤销清理：撤销节点时让该节点视图失效。 */
    public void revokeNode(String nodeId) {
        views.entrySet().removeIf(entry -> entry.getValue().nodeId().equals(nodeId));
    }

    private void cleanup(Instant now) {
        tickets.entrySet().removeIf(entry -> entry.getValue().expiresAt().isBefore(now));
        views.entrySet().removeIf(entry -> entry.getValue().expiresAt().isBefore(now));
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public static View resolveCookie(String cookieHeader, NodeEmbedTicketService service) {
        String viewId = cookieValue(cookieHeader, VIEW_COOKIE);
        return service.resolveView(viewId);
    }

    public static String cookieValue(String cookieHeader, String name) {
        if (cookieHeader == null) {
            return null;
        }
        for (String part : cookieHeader.split(";")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0 && trimmed.substring(0, eq).trim().equals(name)) {
                return trimmed.substring(eq + 1).trim();
            }
        }
        return null;
    }
}
