package io.github.grandtheory.moss.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.NodeBindingStore;
import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.application.port.NodePairingStore;
import io.github.grandtheory.moss.application.port.NodeStore;
import io.github.grandtheory.moss.domain.Node;
import io.github.grandtheory.moss.domain.NodeBinding;
import io.github.grandtheory.moss.domain.NodePairingCode;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Workspace;

/** Node Registry：配对码、node token 哈希、绑定、心跳、版本兼容、撤销与状态派生。 */
public final class NodeRegistryService {

    public static final String SERVER_NODE_ID = "server";
    public static final String SERVER_NODE_NAME = "服务器（内置）";

    private static final String CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final Pattern SEMVER = Pattern.compile(
            "^(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?$");

    private final NodeStore nodes;
    private final NodeBindingStore bindings;
    private final NodePairingStore pairings;
    private final NodeConnectionPort connections;
    private final Clock clock;
    private final IdGenerator ids;
    private final NodePolicy policy;
    private final PortalAuditService audit;
    private final SecureRandom random = new SecureRandom();
    /** 节点进程内 DSH Host 就绪态；来自心跳/hello，不落库。 */
    private final Map<String, Boolean> hostReady = new ConcurrentHashMap<>();

    public NodeRegistryService(NodeStore nodes, NodeBindingStore bindings,
                               NodePairingStore pairings, NodeConnectionPort connections,
                               Clock clock, IdGenerator ids, NodePolicy policy) {
        this(nodes, bindings, pairings, connections, clock, ids, policy, null);
    }

    public NodeRegistryService(NodeStore nodes, NodeBindingStore bindings,
                               NodePairingStore pairings, NodeConnectionPort connections,
                               Clock clock, IdGenerator ids, NodePolicy policy,
                               PortalAuditService audit) {
        this.nodes = nodes;
        this.bindings = bindings;
        this.pairings = pairings;
        this.connections = connections;
        this.clock = clock;
        this.ids = ids;
        this.policy = policy == null ? NodePolicy.defaults() : policy;
        this.audit = audit;
    }

    public record PairingCreated(String code, Instant expiresAt) {
    }

    public record PairingStatus(boolean active, Instant expiresAt) {
    }

    public record HelloRequest(
            String protocol, String pairingCode, String nodeId, String nodeToken,
            String nodeName, String agentVersion, String dshVersion, String mossHome,
            String capabilitiesJson, Long lastEventSeq) {
    }

    public record HelloAck(
            String nodeId, String nodeToken, boolean reconnected,
            long heartbeatIntervalMs, long offlineAfterMs,
            String minAgentVersion, String minDshVersion) {
    }

    public record NodeView(
            String nodeId, String name, NodeStatus status, String reason,
            Instant lastSeenAt, String version, String agentVersion, String dshVersion,
            String protocolVersion, String mossHome, boolean builtin, Instant revokedAt) {
    }

    public record NodeRef(
            String nodeId, String name, boolean server, NodeStatus status, String mossHome) {
    }

    public PairingCreated createPairingCode(Principal principal, Workspace workspace) {
        if (!principal.tenantId().equals(workspace.tenantId())
                || !principal.principalId().equals(workspace.principalId())) {
            throw new NodeException(NodeException.ACCESS_DENIED, "Workspace 不属于当前 Principal");
        }
        Instant now = clock.now();
        for (NodePairingCode existing : pairings.listByPrincipal(
                principal.tenantId(), principal.principalId())) {
            if (!existing.used() && existing.expiresAt().isAfter(now)) {
                pairings.update(new NodePairingCode(existing.pairingId(), existing.tenantId(),
                        existing.principalId(), existing.workspaceId(), existing.codeHash(),
                        now, existing.usedAt(), existing.usedNodeId(), existing.createdAt()));
            }
        }
        String code = generatePairingCode();
        Instant expiresAt = now.plus(policy.pairingTtl());
        pairings.create(new NodePairingCode(ids.next("pair_"), principal.tenantId(),
                principal.principalId(), workspace.workspaceId(), sha256(code),
                expiresAt, null, null, now));
        record(principal.tenantId(), principal.principalId(), null,
                PortalEventType.NODE_PAIRING_CREATED, "{\"expiresAt\":\"" + expiresAt + "\"}");
        return new PairingCreated(code, expiresAt);
    }

    public PairingStatus pairingStatus(String tenantId, String principalId) {
        Instant now = clock.now();
        return pairings.listByPrincipal(tenantId, principalId).stream()
                .filter(code -> code.usable(now))
                .findFirst()
                .map(code -> new PairingStatus(true, code.expiresAt()))
                .orElse(new PairingStatus(false, null));
    }

    public HelloAck authenticate(HelloRequest request) {
        if (request == null || request.protocol() == null || request.protocol().isBlank()) {
            throw deny(NodeHandshakeException.HELLO_INVALID, "缺少 protocol", null, null);
        }
        boolean hasCode = request.pairingCode() != null && !request.pairingCode().isBlank();
        boolean hasToken = request.nodeId() != null && !request.nodeId().isBlank()
                && request.nodeToken() != null && !request.nodeToken().isBlank();
        if (hasCode == hasToken) {
            throw deny(NodeHandshakeException.HELLO_INVALID,
                    "pairingCode 与 nodeId+nodeToken 必须二选一", null, null);
        }
        validateHelloFields(request);
        return hasCode ? pair(request) : reconnect(request);
    }

    private HelloAck pair(HelloRequest request) {
        Instant now = clock.now();
        String normalized = normalizePairingCode(request.pairingCode());
        NodePairingCode pairing = pairings.findByCodeHash(sha256(normalized))
                .orElse(null);
        if (pairing == null || !pairing.usable(now)) {
            record(pairing == null ? null : pairing.tenantId(),
                    pairing == null ? null : pairing.principalId(), null,
                    PortalEventType.NODE_PAIRING_DENIED, "{\"reason\":\"invalid_or_expired\"}");
            throw new NodeHandshakeException(NodeHandshakeException.PAIRING_INVALID,
                    "配对码无效、已使用或已过期");
        }
        String nodeId = generateNodeId();
        String token = generateToken();
        if (!pairings.claim(pairing.pairingId(), now)) {
            record(pairing.tenantId(), pairing.principalId(), null,
                    PortalEventType.NODE_PAIRING_DENIED, "{\"reason\":\"invalid_or_expired\"}");
            throw new NodeHandshakeException(NodeHandshakeException.PAIRING_INVALID,
                    "配对码无效、已使用或已过期");
        }
        Node node = new Node(nodeId, request.nodeName().trim(), sha256(token),
                request.agentVersion(), request.protocol(), request.dshVersion(),
                request.mossHome(), blankToDefault(request.capabilitiesJson(), "{}"),
                now, now, null);
        try {
            nodes.create(node);
            bindings.create(new NodeBinding(nodeId, pairing.tenantId(),
                    pairing.principalId(), pairing.workspaceId(), now));
        } catch (RuntimeException conflict) {
            try {
                pairings.update(pairing);
            } catch (RuntimeException ignored) {
            }
            throw new NodeHandshakeException(NodeHandshakeException.BINDING_CONFLICT,
                    "节点绑定冲突");
        }
        pairings.update(new NodePairingCode(pairing.pairingId(), pairing.tenantId(),
                pairing.principalId(), pairing.workspaceId(), pairing.codeHash(),
                pairing.expiresAt(), now, nodeId, pairing.createdAt()));
        requireCompatible(request.agentVersion(), request.dshVersion(), request.protocol(), node);
        record(pairing.tenantId(), pairing.principalId(), nodeId,
                PortalEventType.NODE_PAIRED, "{\"nodeName\":\"" + jsonEscape(node.nodeName()) + "\"}");
        return new HelloAck(nodeId, token, false, policy.heartbeatInterval().toMillis(),
                policy.offlineAfter().toMillis(), policy.minAgentVersion(), policy.minDshVersion());
    }

    private HelloAck reconnect(HelloRequest request) {
        Instant now = clock.now();
        Node node = nodes.find(request.nodeId()).orElse(null);
        if (node == null || !constantTimeEquals(node.tokenHash(), sha256(request.nodeToken()))) {
            record(node == null ? null : bindingTenant(node.nodeId()),
                    node == null ? null : bindingPrincipal(node.nodeId()), request.nodeId(),
                    PortalEventType.NODE_AUTH_DENIED, "{\"reason\":\"token_invalid\"}");
            throw new NodeHandshakeException(NodeHandshakeException.TOKEN_INVALID,
                    "nodeId 或 nodeToken 无效");
        }
        NodeBinding binding = bindings.findByNodeId(node.nodeId()).orElse(null);
        if (binding == null) {
            throw new NodeHandshakeException(NodeHandshakeException.BINDING_CONFLICT,
                    "节点没有绑定 Principal");
        }
        if (node.revoked()) {
            record(binding.tenantId(), binding.principalId(), node.nodeId(),
                    PortalEventType.NODE_AUTH_DENIED, "{\"reason\":\"revoked\"}");
            throw new NodeHandshakeException(NodeHandshakeException.REVOKED, "节点已撤销");
        }
        Node updated = node.withVersions(request.agentVersion(), request.protocol(),
                request.dshVersion(), request.mossHome(),
                blankToDefault(request.capabilitiesJson(), node.capabilitiesJson()))
                .withSeen(now);
        nodes.update(updated);
        requireCompatible(request.agentVersion(), request.dshVersion(), request.protocol(), updated);
        return new HelloAck(node.nodeId(), null, true, policy.heartbeatInterval().toMillis(),
                policy.offlineAfter().toMillis(), policy.minAgentVersion(), policy.minDshVersion());
    }

    private void validateHelloFields(HelloRequest request) {
        if (request.nodeName() == null || request.nodeName().isBlank()
                || request.nodeName().codePointCount(0, request.nodeName().length()) > 100) {
            throw new NodeHandshakeException(NodeHandshakeException.HELLO_INVALID,
                    "nodeName 必填且不超过 100 字符");
        }
        if (request.agentVersion() == null || request.agentVersion().isBlank()
                || request.dshVersion() == null || request.dshVersion().isBlank()) {
            throw new NodeHandshakeException(NodeHandshakeException.HELLO_INVALID,
                    "缺少 agent/dsh 版本");
        }
        if (request.mossHome() == null || !request.mossHome().startsWith("/")
                || request.mossHome().indexOf('\0') >= 0) {
            throw new NodeHandshakeException(NodeHandshakeException.HELLO_INVALID,
                    "mossHome 必须是绝对路径");
        }
    }

    private void requireCompatible(String agentVersion, String dshVersion,
                                   String protocol, Node recorded) {
        if (protocol == null || !policy.protocols().contains(protocol)) {
            throw new NodeHandshakeException(NodeHandshakeException.PROTOCOL_UNSUPPORTED,
                    "不支持的协议版本: " + protocol, null, null);
        }
        boolean agentOk = compareSemver(agentVersion, policy.minAgentVersion()) >= 0;
        boolean dshOk = compareSemver(dshVersion, policy.minDshVersion()) >= 0;
        if (!agentOk || !dshOk) {
            throw new NodeHandshakeException(NodeHandshakeException.VERSION_INCOMPATIBLE,
                    "节点版本不兼容", policy.minAgentVersion(), policy.minDshVersion());
        }
    }

    /** 记录节点上报的本地 DSH Host 就绪态；false 时对外视为 OFFLINE。 */
    public void recordHostReady(String nodeId, boolean ready) {
        if (nodeId != null && !nodeId.isBlank()) {
            hostReady.put(nodeId, ready);
        }
    }

    public void clearHostReady(String nodeId) {
        if (nodeId != null) {
            hostReady.remove(nodeId);
        }
    }

    public boolean hostReady(String nodeId) {
        return !Boolean.FALSE.equals(hostReady.get(nodeId));
    }

    public Node touchHeartbeat(String nodeId) {
        Node node = nodes.find(nodeId)
                .orElseThrow(() -> new NodeException(NodeException.NOT_FOUND, "节点不存在: " + nodeId));
        Node seen = node.withSeen(clock.now());
        nodes.update(seen);
        return seen;
    }

    /** 心跳同时维护版本/主目录/能力；缺省字段保持重连 hello 写入的值。 */
    public Node touchHeartbeat(String nodeId, String agentVersion, String dshVersion,
                               String mossHome, String capabilitiesJson) {
        Node node = nodes.find(nodeId)
                .orElseThrow(() -> new NodeException(NodeException.NOT_FOUND, "节点不存在: " + nodeId));
        String nextAgent = agentVersion == null || agentVersion.isBlank()
                ? node.agentVersion() : agentVersion;
        String nextDsh = dshVersion == null || dshVersion.isBlank()
                ? node.dshVersion() : dshVersion;
        String nextHome = mossHome == null || mossHome.isBlank()
                || !mossHome.startsWith("/") || mossHome.indexOf('\0') >= 0
                ? node.mossHome() : mossHome;
        String nextCapabilities = capabilitiesJson == null || capabilitiesJson.isBlank()
                ? node.capabilitiesJson() : capabilitiesJson;
        Node updated = node.withVersions(nextAgent, node.protocolVersion(), nextDsh, nextHome,
                nextCapabilities).withSeen(clock.now());
        nodes.update(updated);
        return updated;
    }

    public Node revoke(String tenantId, String principalId, String nodeId) {
        if (SERVER_NODE_ID.equals(nodeId)) {
            throw new NodeException(NodeException.BUILTIN, "内置服务器节点不能撤销");
        }
        Node node = requireOwnedNode(tenantId, principalId, nodeId);
        if (node.revoked()) {
            return node;
        }
        Node revoked = node.revoke(clock.now());
        nodes.update(revoked);
        connections.disconnect(nodeId, 4002, "revoked");
        record(tenantId, principalId, nodeId, PortalEventType.NODE_REVOKED, "{}");
        return revoked;
    }

    public Node requireOwnedNode(String tenantId, String principalId, String nodeId) {
        if (nodeId == null || nodeId.isBlank() || SERVER_NODE_ID.equals(nodeId)) {
            throw new NodeException(NodeException.NOT_FOUND, "节点不存在: " + nodeId);
        }
        Node node = nodes.find(nodeId)
                .orElseThrow(() -> new NodeException(NodeException.NOT_FOUND,
                        "节点不存在: " + nodeId));
        NodeBinding binding = bindings.findByNodeId(nodeId)
                .orElseThrow(() -> new NodeException(NodeException.NOT_FOUND,
                        "节点未绑定"));
        if (!binding.tenantId().equals(tenantId) || !binding.principalId().equals(principalId)) {
            throw new NodeException(NodeException.ACCESS_DENIED, "无权访问该节点");
        }
        return node;
    }

    public Optional<NodeBinding> binding(String nodeId) {
        return bindings.findByNodeId(nodeId);
    }

    public List<NodeView> listNodes(String tenantId, String principalId) {
        List<NodeView> result = new ArrayList<>();
        result.add(serverView());
        for (NodeBinding binding : bindings.listByPrincipal(tenantId, principalId)) {
            nodes.find(binding.nodeId()).ifPresent(node -> result.add(view(node)));
        }
        return result;
    }

    public NodeStatus statusOf(Node node) {
        if (node.revoked()) {
            return NodeStatus.REVOKED;
        }
        if (!compatible(node)) {
            return NodeStatus.INCOMPATIBLE;
        }
        if (!connections.isConnected(node.nodeId())) {
            return NodeStatus.OFFLINE;
        }
        if (node.lastSeenAt() == null
                || node.lastSeenAt().plus(policy.offlineAfter()).isBefore(clock.now())) {
            return NodeStatus.OFFLINE;
        }
        if (!hostReady(node.nodeId())) {
            return NodeStatus.OFFLINE;
        }
        return NodeStatus.ONLINE;
    }

    public NodeStatus statusOfNode(String tenantId, String principalId, String nodeId) {
        if (SERVER_NODE_ID.equals(nodeId)) {
            return NodeStatus.ONLINE;
        }
        if (nodeId == null || nodeId.isBlank()) {
            return NodeStatus.UNKNOWN;
        }
        try {
            return statusOf(requireOwnedNode(tenantId, principalId, nodeId));
        } catch (NodeException denied) {
            return NodeStatus.UNKNOWN;
        }
    }

    public String nodeName(String tenantId, String principalId, String nodeId) {
        if (SERVER_NODE_ID.equals(nodeId)) {
            return SERVER_NODE_NAME;
        }
        try {
            return requireOwnedNode(tenantId, principalId, nodeId).nodeName();
        } catch (NodeException missing) {
            return null;
        }
    }

    public NodeView view(Node node) {
        NodeStatus status = statusOf(node);
        String reason = status == NodeStatus.OFFLINE && !hostReady(node.nodeId())
                ? "本地 DSH 未就绪" : reason(status);
        return new NodeView(node.nodeId(), node.nodeName(), status, reason,
                node.lastSeenAt(), node.agentVersion(), node.agentVersion(),
                node.dshVersion(), node.protocolVersion(), node.mossHome(), false,
                node.revokedAt());
    }

    public static NodeView serverView() {
        return new NodeView(SERVER_NODE_ID, SERVER_NODE_NAME, NodeStatus.ONLINE, null,
                null, null, null, null, null, null, true, null);
    }

    /** 新建项目/会话时校验节点是否属于当前 Principal 且在线可用；server 始终可用。 */
    public NodeRef requireUsable(String tenantId, String principalId, String nodeIdOrName) {
        if (nodeIdOrName == null || nodeIdOrName.isBlank()) {
            throw new NodeException(NodeException.NOT_FOUND, "未指定运行节点", "nodeId");
        }
        String trimmed = nodeIdOrName.trim();
        if (SERVER_NODE_ID.equalsIgnoreCase(trimmed) || "服务器".equals(trimmed)
                || SERVER_NODE_NAME.equals(trimmed)) {
            return new NodeRef(SERVER_NODE_ID, SERVER_NODE_NAME, true, NodeStatus.ONLINE, null);
        }
        Node node = findOwnedByNameOrId(tenantId, principalId, trimmed);
        if (node == null) {
            throw new NodeException(NodeException.NOT_FOUND, "找不到节点「" + trimmed + "」", "nodeId");
        }
        NodeStatus status = statusOf(node);
        switch (status) {
            case REVOKED -> throw new NodeException(NodeException.REVOKED, "节点已撤销，无法创建项目。");
            case INCOMPATIBLE -> throw new NodeException(NodeException.INCOMPATIBLE,
                    "节点版本不兼容，请先升级 moss node 后重试。");
            case OFFLINE, UNKNOWN -> throw new NodeException(NodeException.OFFLINE,
                    "节点离线，暂时无法创建本地项目。请确认 Mac 上的 moss node 正在运行后重试。");
            case ONLINE -> {
                return new NodeRef(node.nodeId(), node.nodeName(), false, NodeStatus.ONLINE,
                        node.mossHome());
            }
        }
        throw new NodeException(NodeException.OFFLINE, "节点不可用");
    }

    public Node findOwnedByNameOrId(String tenantId, String principalId, String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String trimmed = key.trim();
        Node byId = nodes.find(trimmed).orElse(null);
        if (byId != null) {
            NodeBinding binding = bindings.findByNodeId(byId.nodeId()).orElse(null);
            if (binding != null && binding.tenantId().equals(tenantId)
                    && binding.principalId().equals(principalId)) {
                return byId;
            }
            return null;
        }
        for (NodeBinding binding : bindings.listByPrincipal(tenantId, principalId)) {
            Node node = nodes.find(binding.nodeId()).orElse(null);
            if (node != null && node.nodeName().equals(trimmed)) {
                return node;
            }
        }
        return null;
    }

    public String reason(NodeStatus status) {
        return switch (status) {
            case INCOMPATIBLE -> "版本不兼容，请升级 moss node 后重试。";
            case REVOKED -> "已撤销";
            default -> null;
        };
    }

    public NodePolicy policy() {
        return policy;
    }

    public boolean compatible(Node node) {
        return compareSemver(node.agentVersion(), policy.minAgentVersion()) >= 0
                && compareSemver(node.dshVersion(), policy.minDshVersion()) >= 0
                && policy.protocols().contains(node.protocolVersion());
    }

    public static int compareSemver(String left, String right) {
        Matcher l = left == null ? null : SEMVER.matcher(left.trim());
        Matcher r = right == null ? null : SEMVER.matcher(right.trim());
        if (l == null || r == null || !l.matches() || !r.matches()) {
            return -1;
        }
        for (int i = 1; i <= 3; i++) {
            int compare = Long.compare(Long.parseLong(l.group(i)), Long.parseLong(r.group(i)));
            if (compare != 0) {
                return compare;
            }
        }
        String lp = l.group(4);
        String rp = r.group(4);
        if (lp == null && rp == null) {
            return 0;
        }
        if (lp == null) {
            return 1;
        }
        if (rp == null) {
            return -1;
        }
        String[] lt = lp.split("\\.");
        String[] rt = rp.split("\\.");
        for (int i = 0; i < Math.max(lt.length, rt.length); i++) {
            if (i >= lt.length) {
                return -1;
            }
            if (i >= rt.length) {
                return 1;
            }
            int nl = parseIntOrNull(lt[i]);
            int nr = parseIntOrNull(rt[i]);
            if (nl >= 0 && nr >= 0) {
                int c = Integer.compare(nl, nr);
                if (c != 0) {
                    return c;
                }
            } else {
                int c = lt[i].compareTo(rt[i]);
                if (c != 0) {
                    return c;
                }
            }
        }
        return 0;
    }

    private static int parseIntOrNull(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException notNumeric) {
            return -1;
        }
    }

    public static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(
                    value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String generatePairingCode() {
        StringBuilder out = new StringBuilder("MOSS-");
        for (int i = 0; i < 10; i++) {
            out.append(CROCKFORD.charAt(random.nextInt(CROCKFORD.length())));
        }
        return out.toString();
    }

    private static String normalizePairingCode(String code) {
        return code == null ? "" : code.trim().toUpperCase().replace(" ", "");
    }

    private String generateNodeId() {
        byte[] bytes = new byte[6];
        random.nextBytes(bytes);
        return "nd-" + HexFormat.of().formatHex(bytes);
    }

    private String generateToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private NodeHandshakeException deny(String code, String message, String minAgent, String minDsh) {
        return new NodeHandshakeException(code, message, minAgent, minDsh);
    }

    private static boolean constantTimeEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8),
                right.getBytes(StandardCharsets.UTF_8));
    }

    private void record(String tenantId, String principalId, String nodeId,
                        PortalEventType type, String detail) {
        if (audit == null || tenantId == null) {
            return;
        }
        audit.record(tenantId, principalId, "moss-node", nodeId, type, detail);
    }

    private String bindingTenant(String nodeId) {
        return bindings.findByNodeId(nodeId).map(NodeBinding::tenantId).orElse(null);
    }

    private String bindingPrincipal(String nodeId) {
        return bindings.findByNodeId(nodeId).map(NodeBinding::principalId).orElse(null);
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String jsonEscape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
