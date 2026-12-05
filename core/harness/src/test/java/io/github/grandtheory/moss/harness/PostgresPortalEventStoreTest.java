package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.JdbcPortalEventStore;
import io.github.grandtheory.moss.application.audit.PortalEvent;
import io.github.grandtheory.moss.application.audit.PortalEventType;

/** T8：portal_events 追加、事件类型、可空 principal/subject、detail 只存原因码。 */
class PostgresPortalEventStoreTest extends PostgresTestSupport {

    private static final Instant AT = Instant.parse("2026-12-05T00:00:00Z");

    @Test
    void appendsLoginAndHostEvents() {
        try (var database = open()) {
            JdbcPortalEventStore store = new JdbcPortalEventStore(database.connections());
            store.append(event("pe_1", "t_append", "p_test", "prn_test",
                    PortalEventType.LOGIN_SUCCEEDED, "ok"));
            store.append(event("pe_2", "t_append", "p_test", null,
                    PortalEventType.HOST_STARTED, "ready"));
            store.append(event("pe_3", "t_append", null, null,
                    PortalEventType.LOGIN_DENIED, "access_denied"));

            List<String> rows = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement(
                        "SELECT id, principal_id, subject, event, detail FROM portal_events "
                                + "WHERE tenant_id = ? ORDER BY created_at, id")) {
                    statement.setString(1, "t_append");
                    var result = statement.executeQuery();
                    List<String> values = new ArrayList<>();
                    while (result.next()) {
                        values.add(result.getString(1) + "|"
                                + result.getString(2) + "|"
                                + result.getString(3) + "|"
                                + result.getString(4) + "|"
                                + result.getString(5));
                    }
                    return values;
                }
            });

            assertThat(rows).containsExactly(
                    "pe_1|p_test|prn_test|LOGIN_SUCCEEDED|ok",
                    "pe_2|p_test|null|HOST_STARTED|ready",
                    "pe_3|null|null|LOGIN_DENIED|access_denied");
        }
    }

    @Test
    void rejectsADuplicateEventId() {
        try (var database = open()) {
            JdbcPortalEventStore store = new JdbcPortalEventStore(database.connections());
            store.append(event("pe_dup", "t_dup", "p_test", null,
                    PortalEventType.LOGOUT, "logout"));

            Throwable failure = catchThrowable(() -> store.append(
                    event("pe_dup", "t_dup", "p_test", null,
                            PortalEventType.LOGOUT, "logout")));
            assertThat(failure).hasMessage("数据库操作失败");
            assertThat(failure.getCause().getMessage()).contains("duplicate key");
        }
    }

    private static PortalEvent event(
            String id, String tenantId, String principalId, String subject,
            PortalEventType type, String detail) {
        return new PortalEvent(
                id, tenantId, principalId, "grandtheory", subject, type, detail, AT);
    }
}
