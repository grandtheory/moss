package io.github.grandtheory.moss.portal.localagent;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.grandtheory.lattice.sdk.model.AgentDescriptor;
import cn.grandtheory.lattice.sdk.model.AgentProfile;
import cn.grandtheory.lattice.sdk.node.NodeState;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;

/**
 * 每个 Principal 一个 Main Agent Lattice 节点：懒建立、复用、空闲回收，凭据只在内存。
 *
 * <p>不保存任何本地项目/会话/待办元数据。单活部署假设；节点致命停止后有限重建，
 * 30 秒冷却避免 4409 双实例互踢。
 */
public final class MainAgentNodeManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MainAgentNodeManager.class);
    private static final long STOP_COOLDOWN_MS = 30_000L;

    private final LocalAgentProperties properties;
    private final LocalAgentAdminClient admin;
    private final LocalAgentCaller caller;
    private final MainAgentNodeFactory nodeFactory;
    private final MainAgentProfileFactory profiles = new MainAgentProfileFactory();
    private final Map<String, NodeEntry> entries = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaper;

    public MainAgentNodeManager(LocalAgentProperties properties,
                                LocalAgentAdminClient admin,
                                LocalAgentCaller caller,
                                MainAgentNodeFactory nodeFactory) {
        this.properties = properties;
        this.admin = admin;
        this.caller = caller;
        this.nodeFactory = nodeFactory;
        this.reaper = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "moss-local-agent-reaper");
            thread.setDaemon(true);
            return thread;
        });
        long interval = Math.max(1000L, properties.nodeReapInterval().toMillis());
        reaper.scheduleWithFixedDelay(this::reapIdle, interval, interval, TimeUnit.MILLISECONDS);
    }

    /**
     * 确保当前 Principal 的 Main Agent 实例存在（仅 admin 注册/409 后 describe 校验，
     * 不轮换凭据、不建立节点）。用于读取 Lattice relations 前，避免尚未启用节点的
     * Principal 因实例缺失拿到 404。
     */
    public void ensureInstance(String principalId) {
        if (!properties.usable()) {
            throw LocalAgentException.disabled();
        }
        PrincipalProfile target = principalProfile(principalId);
        try {
            boolean created = admin.registerMainAgent(target.agentId(), target.profile());
            if (!created) {
                verifyExisting(target.agentId());
            }
        } catch (LocalAgentException failure) {
            if (failure.code() == LocalAgentErrorCode.DISABLED) {
                throw failure;
            }
            throw LocalAgentException.unavailable("Main Agent 实例暂不可用");
        } catch (RuntimeException failure) {
            throw LocalAgentException.unavailable("Main Agent 实例暂不可用");
        }
    }

    /** 获取当前 Principal 的可用节点租约；调用方必须 try-with-resources。 */
    public NodeLease acquire(String principalId) {
        if (!properties.usable()) {
            throw LocalAgentException.disabled();
        }
        if (principalId == null || principalId.isBlank()) {
            throw LocalAgentException.forbidden();
        }
        while (true) {
            NodeEntry entry = entries.computeIfAbsent(principalId, NodeEntry::new);
            synchronized (entry) {
                // reaper 可能在 computeIfAbsent 与加锁之间移除 entry；确认仍在地图中再使用，
                // 避免在孤儿 entry 上建节点导致重复轮换/凭据泄漏。
                if (entries.get(principalId) != entry) {
                    continue;
                }
                long now = System.currentTimeMillis();
                entry.lastUsed.set(now);
                MainAgentNode node = ensureConnected(entry);
                entry.lastUsed.set(System.currentTimeMillis());
                entry.inFlight.incrementAndGet();
                return new NodeLease(entry, node);
            }
        }
    }

    private MainAgentNode ensureConnected(NodeEntry entry) {
        long now = System.currentTimeMillis();
        if (entry.node != null) {
            if (entry.node.state() != NodeState.STOPPED) {
                if (entry.node.isEstablished()) {
                    return entry.node;
                }
                try {
                    entry.node.start();
                    if (waitEstablished(entry.node)) {
                        return entry.node;
                    }
                } catch (RuntimeException failure) {
                    throw LocalAgentException.unavailable("Main Agent 节点尚未连接");
                }
                throw LocalAgentException.unavailable("Main Agent 节点尚未连接");
            }
            closeEntry(entry);
            if (now < entry.cooldownUntil) {
                throw LocalAgentException.unavailable("Main Agent 节点暂时不可用");
            }
            if (entry.lastStopAt > 0 && now - entry.lastStopAt < STOP_COOLDOWN_MS) {
                entry.cooldownUntil = now + STOP_COOLDOWN_MS;
                throw LocalAgentException.unavailable("Main Agent 节点暂时不可用");
            }
            entry.lastStopAt = now;
            return buildAndConnect(entry, now);
        }
        if (now < entry.cooldownUntil) {
            throw LocalAgentException.unavailable("Main Agent 节点暂时不可用");
        }
        if (entry.lastStopAt > 0 && now - entry.lastStopAt < STOP_COOLDOWN_MS) {
            // STOPPED 后重建失败（如 admin/工厂异常）也会清空 node；这里仍按 lastStopAt 冷却。
            entry.cooldownUntil = now + STOP_COOLDOWN_MS;
            throw LocalAgentException.unavailable("Main Agent 节点暂时不可用");
        }
        return buildAndConnect(entry, now);
    }

    private MainAgentNode buildAndConnect(NodeEntry entry, long now) {
        PrincipalProfile target = principalProfile(entry.principalId);
        String token;
        try {
            boolean created = admin.registerMainAgent(target.agentId(), target.profile());
            if (!created) {
                verifyExisting(target.agentId());
            }
            token = admin.rotateCredential(target.agentId());
            if (token == null || token.isBlank()) {
                throw LocalAgentException.unavailable("Main Agent 凭据不可用");
            }
        } catch (LocalAgentException failure) {
            closeEntry(entry);
            if (failure.code() == LocalAgentErrorCode.DISABLED) {
                throw failure;
            }
            markCooldown(entry);
            throw failure.code() == LocalAgentErrorCode.UNAVAILABLE
                    ? failure : LocalAgentException.unavailable("Main Agent 节点建立失败");
        } catch (RuntimeException failure) {
            closeEntry(entry);
            markCooldown(entry);
            throw LocalAgentException.unavailable("Main Agent 节点建立失败");
        }
        entry.credentialToken = token;
        int attempt = 0;
        while (true) {
            MainAgentNode node;
            try {
                node = nodeFactory.create(target.profile(), () -> entry.credentialToken);
                entry.node = node;
                entry.builtAt = attempt == 0 ? now : System.currentTimeMillis();
                node.start();
            } catch (RuntimeException failure) {
                closeEntry(entry);
                markCooldown(entry);
                if (failure instanceof LocalAgentException local) {
                    throw local;
                }
                throw LocalAgentException.unavailable("Main Agent 节点建立失败");
            }
            if (waitEstablished(node)) {
                entry.cooldownUntil = 0;
                return node;
            }
            boolean stopped = node.state() == NodeState.STOPPED;
            if (stopped && attempt == 0) {
                // 等待建立期间被 4409 SUPERSEDED 等致命停止：丢弃并按规格最多重建一次（复用同一 token）。
                closeNodeOnly(entry);
                entry.lastStopAt = System.currentTimeMillis();
                attempt += 1;
                continue;
            }
            closeEntry(entry);
            // 最终失败（含建节点超时与第二次 STOPPED）统一进入 30 秒冷却，避免重复轮换凭据/抖振。
            markCooldown(entry);
            throw LocalAgentException.unavailable("Main Agent 节点尚未连接");
        }
    }

    private PrincipalProfile principalProfile(String principalId) {
        if (principalId == null || principalId.isBlank()) {
            throw LocalAgentException.forbidden();
        }
        try {
            String agentId = profiles.agentId(principalId);
            return new PrincipalProfile(agentId, profiles.profile(principalId));
        } catch (RuntimeException invalid) {
            throw LocalAgentException.unavailable("Main Agent 身份不可用");
        }
    }

    private void verifyExisting(String agentId) {
        AgentDescriptor existing;
        try {
            existing = caller.describe(agentId);
        } catch (LocalAgentException failure) {
            if (failure.code() == LocalAgentErrorCode.DISABLED) {
                throw failure;
            }
            throw LocalAgentException.unavailable("Main Agent 实例不可用");
        } catch (RuntimeException failure) {
            throw LocalAgentException.unavailable("Main Agent 实例不可用");
        }
        if (existing == null || existing.revokedAt() != null
                || !MainAgentProfileFactory.AGENT_TYPE.equals(existing.agentType())) {
            throw LocalAgentException.unavailable("Main Agent 实例不可用");
        }
    }

    private boolean waitEstablished(MainAgentNode node) {
        long deadline = System.currentTimeMillis() + properties.connectTimeout().toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (node.isEstablished()) {
                return true;
            }
            if (node.state() == NodeState.STOPPED) {
                return false;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return node.isEstablished();
    }

    private static void markCooldown(NodeEntry entry) {
        entry.lastStopAt = System.currentTimeMillis();
        entry.cooldownUntil = entry.lastStopAt + STOP_COOLDOWN_MS;
    }

    private void reapIdle() {
        long now = System.currentTimeMillis();
        Duration idle = properties.nodeIdle();
        for (Map.Entry<String, NodeEntry> item : entries.entrySet()) {
            NodeEntry entry = item.getValue();
            try {
                synchronized (entry) {
                    if (entries.get(item.getKey()) != entry
                            || entry.inFlight.get() > 0
                            || entry.cooldownUntil > now
                            || now - entry.lastUsed.get() < idle.toMillis()) {
                        continue;
                    }
                    closeEntry(entry);
                    entries.remove(item.getKey(), entry);
                }
            } catch (RuntimeException failure) {
                log.warn("local agent node reap failed: {}", failure.getClass().getSimpleName());
            }
        }
    }

    private static void closeEntry(NodeEntry entry) {
        MainAgentNode node = entry.node;
        entry.node = null;
        entry.credentialToken = null;
        closeNode(node);
    }

    private static void closeNodeOnly(NodeEntry entry) {
        MainAgentNode node = entry.node;
        entry.node = null;
        closeNode(node);
    }

    private static void closeNode(MainAgentNode node) {
        if (node != null) {
            try {
                node.close();
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
    }

    @PreDestroy
    @Override
    public void close() {
        reaper.shutdownNow();
        List.copyOf(entries.values()).forEach(entry -> {
            synchronized (entry) {
                closeEntry(entry);
            }
        });
        entries.clear();
    }

    /** 管理面/测试观察：当前保留的节点条目数（不含任何业务元数据）。 */
    int entryCount() {
        return entries.size();
    }

    private record PrincipalProfile(String agentId, AgentProfile profile) {
    }

    public final class NodeLease implements AutoCloseable {

        private final NodeEntry entry;
        private final MainAgentNode node;
        private final AtomicBoolean closed = new AtomicBoolean();

        private NodeLease(NodeEntry entry, MainAgentNode node) {
            this.entry = entry;
            this.node = node;
        }

        public MainAgentNode node() {
            return node;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                entry.lastUsed.set(System.currentTimeMillis());
                entry.inFlight.decrementAndGet();
            }
        }
    }

    private static final class NodeEntry {

        private final String principalId;
        private final AtomicLong lastUsed = new AtomicLong(System.currentTimeMillis());
        private final AtomicInteger inFlight = new AtomicInteger();
        private volatile MainAgentNode node;
        private volatile String credentialToken;
        private volatile long builtAt;
        private volatile long lastStopAt;
        private volatile long cooldownUntil;

        private NodeEntry(String principalId) {
            this.principalId = principalId;
        }
    }
}
