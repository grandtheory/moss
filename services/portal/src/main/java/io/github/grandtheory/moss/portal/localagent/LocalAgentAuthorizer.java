package io.github.grandtheory.moss.portal.localagent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import cn.grandtheory.lattice.sdk.model.AgentDescriptor;
import cn.grandtheory.lattice.sdk.model.AgentRelation;
import cn.grandtheory.lattice.sdk.model.RelationType;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;

/**
 * 按当前 Principal 的 Main Agent 有效 PEER 边做可见性/在线校验。
 *
 * <p>Lattice 命令路由不校验 relation、事件 SSE 不按 sourceRef 过滤，因此每次列表、
 * 详情、只读调用、SSE 订阅与生命周期复检都必须经过这里；拒绝写审计。
 */
public final class LocalAgentAuthorizer {

    static final Pattern AGENT_ID = Pattern.compile("[A-Za-z0-9_.@-]{1,128}");
    private static final String HEALTH_ONLINE = "ONLINE";

    private final LocalAgentProperties properties;
    private final LocalAgentCaller caller;
    private final LocalAgentAudit audit;
    private final MainAgentNodeManager nodeManager;
    private final MainAgentProfileFactory profiles = new MainAgentProfileFactory();

    public LocalAgentAuthorizer(LocalAgentProperties properties, LocalAgentCaller caller,
                                LocalAgentAudit audit, MainAgentNodeManager nodeManager) {
        this.properties = properties;
        this.caller = caller;
        this.audit = audit;
        this.nodeManager = nodeManager;
    }

    public record VisibleAgent(String agentId, String agentName, LocalAgentStatus status,
                               AgentDescriptor descriptor) {
    }

    public record TargetAccess(AgentDescriptor descriptor, LocalAgentStatus status) {
        public String agentId() {
            return descriptor.agentId();
        }
    }

    public enum LifecycleOutcome {
        AVAILABLE,
        OFFLINE,
        FORBIDDEN,
        UNAVAILABLE
    }

    /** 列表用：只读当前 Main Agent 的 ACTIVE PEER 边并过滤 Project Agent。 */
    public List<VisibleAgent> visibleTargets(String tenantId, String principalId) {
        if (!properties.usable()) {
            throw LocalAgentException.disabled();
        }
        List<AgentRelation> relations = relations(principalId);
        Set<String> peers = peerIds(relations, mainAgentId(principalId));
        List<VisibleAgent> visible = new ArrayList<>();
        for (String peer : peers) {
            if (!AGENT_ID.matcher(peer).matches()) {
                continue;
            }
            AgentDescriptor descriptor;
            try {
                descriptor = caller.describe(peer);
            } catch (LocalAgentException failure) {
                if (failure.code() == LocalAgentErrorCode.NOT_FOUND) {
                    continue;
                }
                visible.add(new VisibleAgent(peer, "本地 Agent",
                        LocalAgentStatus.UNAVAILABLE, null));
                continue;
            }
            if (descriptor.revokedAt() != null
                    || !MainAgentProfileFactory.PROJECT_AGENT_TYPE.equals(descriptor.agentType())) {
                continue;
            }
            LocalAgentStatus status = online(descriptor)
                    ? LocalAgentStatus.CONNECTED : LocalAgentStatus.OFFLINE;
            visible.add(new VisibleAgent(peer, agentName(descriptor), status, descriptor));
        }
        visible.sort(Comparator
                .comparing(VisibleAgent::agentName, Comparator.nullsLast(String::compareTo))
                .thenComparing(VisibleAgent::agentId));
        return List.copyOf(visible);
    }

    public TargetAccess requireVisibleTarget(String tenantId, String principalId, String agentId) {
        if (!properties.usable()) {
            throw LocalAgentException.disabled();
        }
        validateAgentId(agentId);
        TargetAccess target = resolveTarget(tenantId, principalId, agentId, true);
        if (target == null) {
            throw LocalAgentException.forbidden();
        }
        return target;
    }

    public TargetAccess requireOnlineTarget(String tenantId, String principalId, String agentId) {
        TargetAccess target = requireVisibleTarget(tenantId, principalId, agentId);
        if (target.status() != LocalAgentStatus.CONNECTED) {
            throw new LocalAgentException(LocalAgentErrorCode.OFFLINE,
                    "本地 Agent 当前离线，暂时无法读取项目和会话。", true,
                    Map.of("agent", agentSummary(
                            target.descriptor().agentId(), agentName(target.descriptor()),
                            LocalAgentStatus.OFFLINE)));
        }
        return target;
    }

    /** SSE 生命周期复检；不抛给浏览器，由 SSE 服务转成控制事件。 */
    public LifecycleOutcome lifecycleCheck(String tenantId, String principalId, String agentId) {
        if (!properties.usable() || agentId == null
                || !AGENT_ID.matcher(agentId).matches()) {
            return LifecycleOutcome.UNAVAILABLE;
        }
        try {
            TargetAccess target = resolveTarget(tenantId, principalId, agentId, false);
            if (target == null) {
                audit.denied(tenantId, principalId, agentId, "EDGE_REVOKED");
                return LifecycleOutcome.FORBIDDEN;
            }
            return target.status() == LocalAgentStatus.CONNECTED
                    ? LifecycleOutcome.AVAILABLE : LifecycleOutcome.OFFLINE;
        } catch (LocalAgentException failure) {
            if (failure.code() == LocalAgentErrorCode.FORBIDDEN) {
                audit.denied(tenantId, principalId, agentId, "EDGE_REVOKED");
                return LifecycleOutcome.FORBIDDEN;
            }
            return LifecycleOutcome.UNAVAILABLE;
        } catch (RuntimeException failure) {
            return LifecycleOutcome.UNAVAILABLE;
        }
    }

    private TargetAccess resolveTarget(String tenantId, String principalId, String agentId,
                                       boolean auditDenial) {
        List<AgentRelation> relations = relations(principalId);
        if (!hasActiveEdge(relations, mainAgentId(principalId), agentId)) {
            if (auditDenial) {
                audit.denied(tenantId, principalId, agentId, "NO_EDGE");
            }
            return null;
        }
        AgentDescriptor descriptor;
        try {
            descriptor = caller.describe(agentId);
        } catch (LocalAgentException failure) {
            if (failure.code() == LocalAgentErrorCode.NOT_FOUND) {
                if (auditDenial) {
                    audit.denied(tenantId, principalId, agentId, "TARGET_REVOKED");
                }
                return null;
            }
            throw failure;
        }
        if (descriptor.revokedAt() != null) {
            if (auditDenial) {
                audit.denied(tenantId, principalId, agentId, "TARGET_REVOKED");
            }
            return null;
        }
        if (!MainAgentProfileFactory.PROJECT_AGENT_TYPE.equals(descriptor.agentType())) {
            if (auditDenial) {
                audit.denied(tenantId, principalId, agentId, "TARGET_NOT_PROJECT_AGENT");
            }
            return null;
        }
        LocalAgentStatus status = online(descriptor)
                ? LocalAgentStatus.CONNECTED : LocalAgentStatus.OFFLINE;
        return new TargetAccess(descriptor, status);
    }

    private List<AgentRelation> relations(String principalId) {
        String mainId = mainAgentId(principalId);
        try {
            return caller.relations(mainId, RelationType.PEER);
        } catch (LocalAgentException failure) {
            if (failure.code() != LocalAgentErrorCode.NOT_FOUND) {
                throw failure;
            }
            // 真实 Lattice 在 main@<principalId> 实例尚未创建时对 relations 返回 404；
            // 先通过 admin API 确保实例，再重试一次。若仍 404 则按 Lattice 不可用降级。
            nodeManager.ensureInstance(principalId);
            try {
                return caller.relations(mainId, RelationType.PEER);
            } catch (LocalAgentException retry) {
                if (retry.code() == LocalAgentErrorCode.NOT_FOUND) {
                    throw LocalAgentException.unavailable("本地 Agent 暂不可用");
                }
                throw retry;
            }
        }
    }

    private String mainAgentId(String principalId) {
        try {
            return profiles.agentId(principalId);
        } catch (RuntimeException invalid) {
            throw LocalAgentException.forbidden();
        }
    }

    static Set<String> peerIds(List<AgentRelation> relations, String mainAgentId) {
        Set<String> peers = new LinkedHashSet<>();
        for (AgentRelation relation : relations) {
            if (relation == null || !relation.active()
                    || relation.relationType() != RelationType.PEER) {
                continue;
            }
            String from = relation.fromAgentId();
            String to = relation.toAgentId();
            if (mainAgentId.equals(from) && to != null && !to.equals(mainAgentId)) {
                peers.add(to);
            } else if (mainAgentId.equals(to) && from != null && !from.equals(mainAgentId)) {
                peers.add(from);
            }
        }
        return peers;
    }

    static boolean hasActiveEdge(List<AgentRelation> relations, String mainAgentId,
                                 String targetAgentId) {
        return peerIds(relations, mainAgentId).contains(targetAgentId);
    }

    static String agentName(AgentDescriptor descriptor) {
        String displayName = descriptor == null ? null : descriptor.displayName();
        return displayName == null || displayName.isBlank() ? "本地 Agent" : displayName;
    }

    static Map<String, Object> agentSummary(String agentId, String agentName,
                                            LocalAgentStatus status) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("agentId", agentId);
        map.put("agentName", agentName);
        map.put("status", status.wire());
        return map;
    }

    private static boolean online(AgentDescriptor descriptor) {
        return HEALTH_ONLINE.equalsIgnoreCase(descriptor.health());
    }

    private static void validateAgentId(String agentId) {
        if (agentId == null || !AGENT_ID.matcher(agentId).matches()) {
            throw LocalAgentException.validation("本地 Agent 标识不合法");
        }
    }
}
