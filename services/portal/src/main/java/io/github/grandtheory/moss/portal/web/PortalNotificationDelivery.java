package io.github.grandtheory.moss.portal.web;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import io.github.grandtheory.moss.application.NotificationMessage;
import io.github.grandtheory.moss.application.port.NotificationDeliveryPort;

/** 设备 SSE 长连接、Web 前台 presence 与在线状态的内存实现。 */
@Component
public class PortalNotificationDelivery implements NotificationDeliveryPort {

    private static final Logger log =
            LoggerFactory.getLogger(PortalNotificationDelivery.class);
    private static final Duration WEB_FOREGROUND_TTL = Duration.ofSeconds(15);

    private static final int RECENT_SENT_LIMIT = 200;

    private record Connection(SseEmitter emitter, Runnable onDisconnected,
                              AtomicBoolean suppressCallback, Set<String> recentSent) {
    }

    private record Presence(boolean visible, Instant at) {
    }

    private static final int LOCK_STRIPES = 64;

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();
    private final Object[] deviceLocks = new Object[LOCK_STRIPES];
    private final Map<String, Presence> webPresence = new ConcurrentHashMap<>();

    public PortalNotificationDelivery() {
        for (int i = 0; i < deviceLocks.length; i++) {
            deviceLocks[i] = new Object();
        }
    }

    private Object lockOf(String deviceId) {
        int index = (deviceId == null ? 0 : deviceId.hashCode() & 0x7fffffff)
                % LOCK_STRIPES;
        return deviceLocks[index];
    }

    /**
     * 绑定新的 SSE 连接：同一把设备锁内注册连接、读取补发队列并发送，
     * 再把已写入的 eventId 标记为 SENT；随后释放锁接受实时投递。
     * 并发的新事件要么进入补发查询，要么等待锁释放后走 deliver。
     */
    public void attach(String deviceId, SseEmitter emitter,
                       Supplier<List<NotificationMessage>> pendingSource,
                       Consumer<List<String>> sentSink,
                       Runnable onDisconnected) {
        Object lock = lockOf(deviceId);
        synchronized (lock) {
            Connection previous = connections.remove(deviceId);
            if (previous != null) {
                previous.suppressCallback().set(true);
                quietlyComplete(previous.emitter());
            }
            Connection current = new Connection(
                    emitter, onDisconnected, new AtomicBoolean(false),
                    new LinkedHashSet<>());
            connections.put(deviceId, current);
            emitter.onCompletion(() -> detach(deviceId, current));
            emitter.onTimeout(() -> detach(deviceId, current));
            emitter.onError(failure -> detach(deviceId, current));
            try {
                emitter.send(SseEmitter.event().comment("connected"));
                List<NotificationMessage> pending = pendingSource.get();
                List<String> sent = new ArrayList<>();
                for (NotificationMessage message : pending) {
                    emitter.send(frame(message));
                    sent.add(message.eventId());
                    rememberSent(current, message.eventId());
                }
                if (!sent.isEmpty()) {
                    sentSink.accept(sent);
                }
                log.info("moss notifications sse connected device={} replay={}",
                        deviceId, sent.size());
            } catch (IOException | RuntimeException failure) {
                connections.remove(deviceId, current);
                current.suppressCallback().set(true);
                try {
                    emitter.completeWithError(failure);
                } catch (RuntimeException ignored) {
                    // 连接已断，忽略二次关闭失败。
                }
                log.info("moss notifications sse connect failed device={} reason=write",
                        deviceId);
            }
        }
    }

    @Override
    public boolean deliver(String deviceId, NotificationMessage message) {
        Object lock = lockOf(deviceId);
        Connection connection;
        synchronized (lock) {
            connection = connections.get(deviceId);
            if (connection == null) {
                return false;
            }
            if (connection.recentSent().contains(message.eventId())) {
                log.info("moss notifications sse duplicate skipped device={} event={}",
                        deviceId, message.eventId());
                return true;
            }
            try {
                connection.emitter().send(frame(message));
                rememberSent(connection, message.eventId());
                log.info("moss notifications sse delivered device={} event={}",
                        deviceId, message.eventId());
                return true;
            } catch (IOException | RuntimeException failure) {
                connections.remove(deviceId, connection);
                quietlyComplete(connection.emitter());
                notifyDisconnected(connection);
                log.info("moss notifications sse deliver failed device={} event={}",
                        deviceId, message.eventId());
                return false;
            }
        }
    }

    @Override
    public boolean isConnected(String deviceId) {
        return connections.containsKey(deviceId);
    }

    @Override
    public void close(String deviceId) {
        webPresence.remove(deviceId);
        Object lock = lockOf(deviceId);
        synchronized (lock) {
            Connection connection = connections.remove(deviceId);
            if (connection != null) {
                connection.suppressCallback().set(true);
                quietlyComplete(connection.emitter());
            }
        }
    }

    public void markWebPresent(String deviceId, boolean visible) {
        if (visible) {
            webPresence.put(deviceId, new Presence(true, Instant.now()));
        } else {
            webPresence.remove(deviceId);
        }
    }

    @Override
    public boolean isWebForeground(String deviceId) {
        Presence presence = webPresence.get(deviceId);
        if (presence == null || !presence.visible()) {
            return false;
        }
        if (Duration.between(presence.at(), Instant.now())
                .compareTo(WEB_FOREGROUND_TTL) > 0) {
            if (webPresence.remove(deviceId, presence)) {
                log.info("moss notifications presence expired device={}", deviceId);
            }
            return false;
        }
        return true;
    }

    @Scheduled(fixedDelay = 15000)
    public void pingAll() {
        for (String deviceId : List.copyOf(connections.keySet())) {
            Object lock = lockOf(deviceId);
            synchronized (lock) {
                Connection connection = connections.get(deviceId);
                if (connection == null) {
                    continue;
                }
                try {
                    connection.emitter().send(SseEmitter.event().comment("ping"));
                } catch (IOException | RuntimeException failure) {
                    connections.remove(deviceId, connection);
                    quietlyComplete(connection.emitter());
                    notifyDisconnected(connection);
                }
            }
        }
    }

    private void detach(String deviceId, Connection connection) {
        boolean removed;
        synchronized (lockOf(deviceId)) {
            removed = connections.remove(deviceId, connection);
        }
        if (removed) {
            log.info("moss notifications sse disconnected device={}", deviceId);
            notifyDisconnected(connection);
        }
    }

    private void notifyDisconnected(Connection connection) {
        if (connection.suppressCallback().get()) {
            return;
        }
        try {
            connection.onDisconnected().run();
        } catch (RuntimeException failure) {
            log.warn("moss notifications SSE disconnect callback failed", failure);
        }
    }

    private static void rememberSent(Connection connection, String eventId) {
        Set<String> recent = connection.recentSent();
        recent.add(eventId);
        while (recent.size() > RECENT_SENT_LIMIT) {
            var iterator = recent.iterator();
            iterator.next();
            iterator.remove();
        }
    }

    private SseEmitter.SseEventBuilder frame(NotificationMessage message) {
        ObjectNode root = mapper.createObjectNode();
        root.put("eventId", message.eventId());
        root.put("kind", message.kind().name());
        root.put("title", message.title());
        root.put("body", message.body());
        ObjectNode target = root.putObject("target");
        target.put("type", message.target().type().name());
        if (message.target().sessionId() != null) {
            target.put("sessionId", message.target().sessionId());
        } else {
            target.putNull("sessionId");
        }
        if (message.target().taskId() != null) {
            target.put("taskId", message.target().taskId());
        } else {
            target.putNull("taskId");
        }
        return SseEmitter.event()
                .name("notification")
                .id(message.eventId())
                .data(mapper.writeValueAsString(root));
    }

    private static void quietlyComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (RuntimeException ignored) {
            // 已经结束的连接无需再处理。
        }
    }
}
