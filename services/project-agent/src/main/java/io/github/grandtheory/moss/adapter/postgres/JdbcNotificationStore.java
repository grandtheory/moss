package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.NotificationMessage;
import io.github.grandtheory.moss.application.port.NotificationStore;
import io.github.grandtheory.moss.domain.NotificationDelivery;
import io.github.grandtheory.moss.domain.NotificationDeliveryState;
import io.github.grandtheory.moss.domain.NotificationDevice;
import io.github.grandtheory.moss.domain.NotificationEvent;
import io.github.grandtheory.moss.domain.NotificationEventKind;
import io.github.grandtheory.moss.domain.NotificationPairing;
import io.github.grandtheory.moss.domain.NotificationPairingStatus;
import io.github.grandtheory.moss.domain.NotificationTargetType;

/** 通知四表的 JDBC 实现；事件写入与投递行在同一事务里。 */
public final class JdbcNotificationStore implements NotificationStore {

    private static final String PAIRING_COLUMNS = """
            pairing_id, tenant_id, principal_id, code_hash, status, device_id,
            created_at, expires_at, completed_at
            """;
    private static final String DEVICE_COLUMNS = """
            device_id, tenant_id, principal_id, name, token_hash, notifications_enabled,
            last_seen_at, last_disconnected_at, created_at
            """;

    private final JdbcConnections connections;

    public JdbcNotificationStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public void savePairing(NotificationPairing pairing) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO notification_pairings (
                        pairing_id, tenant_id, principal_id, code_hash, status,
                        device_id, created_at, expires_at, completed_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (pairing_id) DO UPDATE SET
                        status = EXCLUDED.status,
                        device_id = EXCLUDED.device_id,
                        completed_at = EXCLUDED.completed_at
                    WHERE notification_pairings.status <> 'PAIRED'
                    """)) {
                bindPairing(statement, pairing);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public Optional<NotificationPairing> findPairing(String pairingId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + PAIRING_COLUMNS
                            + " FROM notification_pairings WHERE pairing_id = ?")) {
                statement.setString(1, pairingId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapPairing(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Optional<NotificationPairing> findPairingByCodeHash(String codeHash) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + PAIRING_COLUMNS
                            + " FROM notification_pairings WHERE code_hash = ?")) {
                statement.setString(1, codeHash);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapPairing(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public void saveDevice(NotificationDevice device) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO notification_devices (
                        device_id, tenant_id, principal_id, name, token_hash,
                        notifications_enabled, last_seen_at, last_disconnected_at, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (device_id) DO UPDATE SET
                        name = EXCLUDED.name,
                        token_hash = EXCLUDED.token_hash,
                        notifications_enabled = EXCLUDED.notifications_enabled,
                        last_seen_at = EXCLUDED.last_seen_at,
                        last_disconnected_at = EXCLUDED.last_disconnected_at
                    """)) {
                bindDevice(statement, device);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public Optional<NotificationDevice> findDevice(String deviceId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + DEVICE_COLUMNS
                            + " FROM notification_devices WHERE device_id = ?")) {
                statement.setString(1, deviceId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapDevice(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Optional<NotificationDevice> findDeviceByTokenHash(String tokenHash) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + DEVICE_COLUMNS
                            + " FROM notification_devices WHERE token_hash = ?")) {
                statement.setString(1, tokenHash);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapDevice(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<NotificationDevice> listDevices(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + DEVICE_COLUMNS + """
                            FROM notification_devices
                            WHERE tenant_id = ? AND principal_id = ?
                            ORDER BY created_at, device_id
                            """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<NotificationDevice> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(mapDevice(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public boolean deleteDevice(String tenantId, String principalId, String deviceId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    DELETE FROM notification_devices
                    WHERE device_id = ? AND tenant_id = ? AND principal_id = ?
                    """)) {
                statement.setString(1, deviceId);
                statement.setString(2, tenantId);
                statement.setString(3, principalId);
                return statement.executeUpdate() > 0;
            }
        });
    }

    @Override
    public PairOutcome pairDevice(
            NotificationDevice device, NotificationPairing pairing, Instant now) {
        return connections.inTransaction(() -> {
            int updated = connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        UPDATE notification_pairings
                        SET status = 'PAIRED', device_id = ?, completed_at = ?
                        WHERE pairing_id = ?
                          AND status IN ('PENDING', 'DENIED')
                          AND expires_at > ?
                        """)) {
                    statement.setString(1, pairing.deviceId());
                    setTimestamp(statement, 2, pairing.completedAt());
                    statement.setString(3, pairing.pairingId());
                    statement.setTimestamp(4, Timestamp.from(now));
                    return statement.executeUpdate();
                }
            });
            if (updated == 1) {
                saveDevice(device);
                return PairOutcome.PAIRED;
            }
            Optional<NotificationPairing> current = findPairing(pairing.pairingId());
            if (current.isPresent()
                    && (current.get().status() == NotificationPairingStatus.PENDING
                        || current.get().status() == NotificationPairingStatus.DENIED)
                    && !now.isBefore(current.get().expiresAt())) {
                return PairOutcome.EXPIRED;
            }
            return PairOutcome.NOT_PENDING;
        });
    }

    @Override
    public Optional<NotificationPairing> findLatestPairing(
            String tenantId, String principalId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + PAIRING_COLUMNS + """
                            FROM notification_pairings
                            WHERE tenant_id = ? AND principal_id = ?
                            ORDER BY created_at DESC, pairing_id DESC
                            LIMIT 1
                            """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapPairing(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public boolean createEvent(
            NotificationEvent event, List<NotificationDelivery> rows) {
        return connections.inTransaction(() -> {
            boolean inserted = connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO notification_events (
                            event_id, tenant_id, principal_id, source_key, kind,
                            title, body, target_type, session_id, task_id, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, principal_id, source_key) DO NOTHING
                        """)) {
                    statement.setString(1, event.eventId());
                    statement.setString(2, event.tenantId());
                    statement.setString(3, event.principalId());
                    statement.setString(4, event.sourceKey());
                    statement.setString(5, event.kind().name());
                    statement.setString(6, event.title());
                    statement.setString(7, event.body());
                    statement.setString(8, event.targetType().name());
                    statement.setString(9, event.sessionId());
                    statement.setString(10, event.taskId());
                    statement.setTimestamp(11, Timestamp.from(event.createdAt()));
                    return statement.executeUpdate() > 0;
                }
            });
            if (!inserted) {
                return false;
            }
            connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO notification_deliveries (
                            event_id, device_id, state, reason, created_at, sent_at, acked_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    for (NotificationDelivery row : rows) {
                        statement.setString(1, row.eventId());
                        statement.setString(2, row.deviceId());
                        statement.setString(3, row.state().name());
                        statement.setString(4, row.reason());
                        statement.setTimestamp(5, Timestamp.from(row.createdAt()));
                        setTimestamp(statement, 6, row.sentAt());
                        setTimestamp(statement, 7, row.ackedAt());
                        statement.addBatch();
                    }
                    statement.executeBatch();
                }
                return null;
            });
            return true;
        });
    }

    @Override
    public List<NotificationMessage> pendingForDevice(
            String deviceId, Instant createdAfter) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT e.event_id, e.kind, e.title, e.body, e.target_type,
                           e.session_id, e.task_id
                    FROM notification_deliveries d
                    JOIN notification_events e ON e.event_id = d.event_id
                    WHERE d.device_id = ?
                      AND d.state IN ('PENDING', 'SENT')
                      AND e.created_at >= ?
                    ORDER BY e.created_at, e.event_id
                    """)) {
                statement.setString(1, deviceId);
                statement.setTimestamp(2, Timestamp.from(createdAfter));
                try (ResultSet rows = statement.executeQuery()) {
                    List<NotificationMessage> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(new NotificationMessage(
                                rows.getString("event_id"),
                                NotificationEventKind.valueOf(rows.getString("kind")),
                                rows.getString("title"),
                                rows.getString("body"),
                                new NotificationMessage.Target(
                                        NotificationTargetType.valueOf(
                                                rows.getString("target_type")),
                                        rows.getString("session_id"),
                                        rows.getString("task_id"))));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public void markSent(String deviceId, List<String> eventIds, Instant at) {
        connections.inTransaction(() -> {
            connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        UPDATE notification_deliveries
                        SET state = 'SENT', sent_at = ?
                        WHERE event_id = ? AND device_id = ? AND state = 'PENDING'
                        """)) {
                    for (String eventId : eventIds) {
                        statement.setTimestamp(1, Timestamp.from(at));
                        statement.setString(2, eventId);
                        statement.setString(3, deviceId);
                        statement.addBatch();
                    }
                    statement.executeBatch();
                }
                return null;
            });
            return null;
        });
    }

    @Override
    public void markAcked(String deviceId, List<String> eventIds, Instant at) {
        connections.inTransaction(() -> {
            connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        UPDATE notification_deliveries
                        SET state = 'ACKED', acked_at = ?
                        WHERE event_id = ? AND device_id = ?
                          AND state IN ('PENDING', 'SENT')
                        """)) {
                    for (String eventId : eventIds) {
                        statement.setTimestamp(1, Timestamp.from(at));
                        statement.setString(2, eventId);
                        statement.setString(3, deviceId);
                        statement.addBatch();
                    }
                    statement.executeBatch();
                }
                return null;
            });
            return null;
        });
    }

    @Override
    public void markSkipped(
            String eventId, String deviceId, String reason, Instant at) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE notification_deliveries
                    SET state = 'SKIPPED', reason = ?
                    WHERE event_id = ? AND device_id = ? AND state = 'PENDING'
                    """)) {
                statement.setString(1, reason);
                statement.setString(2, eventId);
                statement.setString(3, deviceId);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void prune(Instant eventBefore, Instant pairingBefore) {
        connections.inTransaction(() -> {
            connections.with(connection -> {
                try (var statement = connection.prepareStatement(
                        "DELETE FROM notification_events WHERE created_at < ?")) {
                    statement.setTimestamp(1, Timestamp.from(eventBefore));
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement(
                        "DELETE FROM notification_pairings WHERE expires_at < ?")) {
                    statement.setTimestamp(1, Timestamp.from(pairingBefore));
                    statement.executeUpdate();
                }
                return null;
            });
            return null;
        });
    }

    private static void bindPairing(
            java.sql.PreparedStatement statement, NotificationPairing pairing)
            throws SQLException {
        statement.setString(1, pairing.pairingId());
        statement.setString(2, pairing.tenantId());
        statement.setString(3, pairing.principalId());
        statement.setString(4, pairing.codeHash());
        statement.setString(5, pairing.status().name());
        statement.setString(6, pairing.deviceId());
        statement.setTimestamp(7, Timestamp.from(pairing.createdAt()));
        statement.setTimestamp(8, Timestamp.from(pairing.expiresAt()));
        setTimestamp(statement, 9, pairing.completedAt());
    }

    private static void bindDevice(
            java.sql.PreparedStatement statement, NotificationDevice device)
            throws SQLException {
        statement.setString(1, device.deviceId());
        statement.setString(2, device.tenantId());
        statement.setString(3, device.principalId());
        statement.setString(4, device.name());
        statement.setString(5, device.tokenHash());
        statement.setBoolean(6, device.notificationsEnabled());
        setTimestamp(statement, 7, device.lastSeenAt());
        setTimestamp(statement, 8, device.lastDisconnectedAt());
        statement.setTimestamp(9, Timestamp.from(device.createdAt()));
    }

    private static void setTimestamp(
            java.sql.PreparedStatement statement, int index, Instant value)
            throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.TIMESTAMP_WITH_TIMEZONE);
        } else {
            statement.setTimestamp(index, Timestamp.from(value));
        }
    }

    private static Instant instant(ResultSet rows, String column) throws SQLException {
        Timestamp value = rows.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static NotificationPairing mapPairing(ResultSet rows) throws SQLException {
        return new NotificationPairing(
                rows.getString("pairing_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("code_hash"),
                NotificationPairingStatus.valueOf(rows.getString("status")),
                rows.getString("device_id"),
                rows.getTimestamp("created_at").toInstant(),
                rows.getTimestamp("expires_at").toInstant(),
                instant(rows, "completed_at"));
    }

    private static NotificationDevice mapDevice(ResultSet rows) throws SQLException {
        return new NotificationDevice(
                rows.getString("device_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("name"),
                rows.getString("token_hash"),
                rows.getBoolean("notifications_enabled"),
                instant(rows, "last_seen_at"),
                instant(rows, "last_disconnected_at"),
                rows.getTimestamp("created_at").toInstant());
    }
}
