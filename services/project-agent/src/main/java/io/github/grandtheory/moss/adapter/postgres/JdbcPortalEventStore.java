package io.github.grandtheory.moss.adapter.postgres;

import java.sql.PreparedStatement;
import java.sql.Timestamp;

import io.github.grandtheory.moss.application.audit.PortalEvent;
import io.github.grandtheory.moss.application.port.PortalEventStore;

/** PG 的门户审计事实；追加型。 */
public final class JdbcPortalEventStore implements PortalEventStore {

    private final JdbcConnections connections;

    public JdbcPortalEventStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public void append(PortalEvent event) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO portal_events (id, tenant_id, principal_id, provider, "
                            + "subject, event, detail, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                statement.setString(1, event.eventId());
                statement.setString(2, event.tenantId());
                statement.setString(3, event.principalId());
                statement.setString(4, event.provider());
                statement.setString(5, event.subject());
                statement.setString(6, event.type().name());
                statement.setString(7, event.detail());
                statement.setTimestamp(8, Timestamp.from(event.at()));
                statement.executeUpdate();
                return null;
            }
        });
    }
}
