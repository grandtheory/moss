package io.github.grandtheory.moss.adapter.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;

/** sessions 表的 JDBC 实现；正文不在这里。 */
public final class JdbcSessionStore implements SessionStore {

    private static final String COLUMNS = """
            session_id, tenant_id, principal_id, workspace_id, agent_id,
            status, last_active_at, role, task_id, parent_session_id, subagent_label,
            node_id, title, last_read_seq, archived_at
            """;

    private final JdbcConnections connections;

    public JdbcSessionStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Optional<Session> find(String sessionId) {
        return connections.with(connection -> findIn(connection, sessionId));
    }

    @Override
    public Optional<Session> findMain(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + COLUMNS + """
                    FROM sessions
                    WHERE tenant_id = ? AND principal_id = ?
                      AND role = 'MAIN' AND status <> 'ENDED'
                    ORDER BY last_active_at DESC
                    LIMIT 1
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<Session> listByTask(String tenantId, String principalId, String taskId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + COLUMNS + """
                    FROM sessions
                    WHERE tenant_id = ? AND principal_id = ? AND task_id = ?
                    ORDER BY last_active_at DESC, session_id
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, taskId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<Session> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(map(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public Optional<Session> findLatestResumable(SessionScope scope) {
        return connections.with(connection -> findLatestIn(connection, scope, false));
    }

    @Override
    public Optional<Session> findLatestMossResumable(SessionScope scope) {
        return connections.with(connection -> findLatestIn(connection, scope, true));
    }

    @Override
    public Session findOrCreate(SessionScope scope, String candidateSessionId, Instant at) {
        return connections.inTransaction(() -> {
            Optional<Session> existing = findLatestMossResumable(scope);
            if (existing.isPresent()) {
                return existing.get();
            }
            connections.with(connection -> {
                insert(connection, candidateSessionId, scope, at);
                return null;
            });
            Optional<Session> created = find(candidateSessionId)
                    .filter(session -> session.scope().equals(scope) && session.resumable());
            if (created.isPresent()) {
                return created.get();
            }
            return findLatestMossResumable(scope).orElseThrow(() -> new IllegalStateException(
                    "会话插入后既读不到候选 id，也读不到同 scope 的未结束会话"));
        });
    }

    @Override
    public void save(Session session) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO sessions (
                        session_id, tenant_id, principal_id, workspace_id, agent_id,
                        status, created_at, last_active_at, ended_at,
                        role, task_id, parent_session_id, subagent_label, node_id,
                        title, last_read_seq, archived_at)
                    VALUES (?, ?, ?, ?, ?, ?, now(), ?, ?,
                            ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (session_id) DO UPDATE SET
                        status = EXCLUDED.status,
                        last_active_at = EXCLUDED.last_active_at,
                        ended_at = CASE
                            WHEN EXCLUDED.status = 'ENDED'
                                THEN COALESCE(sessions.ended_at, EXCLUDED.last_active_at)
                            ELSE NULL
                        END,
                        node_id = EXCLUDED.node_id,
                        title = COALESCE(EXCLUDED.title, sessions.title),
                        archived_at = COALESCE(EXCLUDED.archived_at, sessions.archived_at)
                    WHERE sessions.status <> 'ENDED'
                    """)) {
                SessionScope scope = session.scope();
                statement.setString(1, session.sessionId());
                statement.setString(2, scope.tenantId());
                statement.setString(3, scope.principalId());
                statement.setString(4, scope.workspaceId());
                statement.setString(5, scope.agentId());
                statement.setString(6, session.status().name());
                statement.setTimestamp(7, Timestamp.from(session.lastActiveAt()));
                statement.setTimestamp(8, session.status() == SessionStatus.ENDED
                        ? Timestamp.from(session.lastActiveAt()) : null);
                statement.setString(9, session.role().name());
                statement.setString(10, session.taskId());
                statement.setString(11, session.parentSessionId());
                statement.setString(12, session.subagentLabel());
                statement.setString(13, session.nodeId());
                statement.setString(14, session.title());
                statement.setLong(15, session.lastReadSeq());
                statement.setTimestamp(16, session.archivedAt() == null ? null
                        : Timestamp.from(session.archivedAt()));
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void adopt(Session session) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO sessions (
                        session_id, tenant_id, principal_id, workspace_id, agent_id,
                        status, created_at, last_active_at, ended_at, source,
                        role, task_id, parent_session_id, subagent_label, node_id, title)
                    VALUES (?, ?, ?, ?, ?, ?, now(), ?, NULL, 'DSH',
                            ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (session_id) DO NOTHING
                    """)) {
                bindAdopted(statement, session);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void adoptRoot(Session session) {
        try {
            adoptWithRole(session, true);
        } catch (PersistenceException failure) {
            // 并发首启抢 sessions_one_open_main：转成与内存实现一致的业务冲突，
            // 上层据此返回 409 pending；其他数据库错误仍然上抛。
            if (failure.getCause() instanceof java.sql.SQLException sql
                    && "23505".equals(sql.getSQLState())) {
                throw new IllegalStateException("同一 Principal 只能有一条未结束 MAIN", failure);
            }
            throw failure;
        }
    }

    @Override
    public void adoptWorker(Session session) {
        adoptWithRole(session, false);
    }

    /**
     * @param keepLinkedWorker 为 true 时，已挂到 Task 的行不被迟到的 root 采纳覆盖
     *                         （session/created 与人工链接可能并发到达）
     */
    private void adoptWithRole(Session session, boolean keepLinkedWorker) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO sessions (
                        session_id, tenant_id, principal_id, workspace_id, agent_id,
                        status, created_at, last_active_at, ended_at, source,
                        role, task_id, parent_session_id, subagent_label, node_id, title)
                    VALUES (?, ?, ?, ?, ?, ?, now(), ?, NULL, 'DSH',
                            ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (session_id) DO UPDATE SET
                        role = EXCLUDED.role,
                        task_id = EXCLUDED.task_id,
                        parent_session_id = EXCLUDED.parent_session_id,
                        subagent_label = EXCLUDED.subagent_label,
                        node_id = EXCLUDED.node_id,
                        title = COALESCE(EXCLUDED.title, sessions.title)
                    """ + (keepLinkedWorker ? " WHERE sessions.task_id IS NULL" : ""))) {
                bindAdopted(statement, session);
                statement.executeUpdate();
                return null;
            }
        });
    }

    private static void bindAdopted(java.sql.PreparedStatement statement, Session session)
            throws SQLException {
        SessionScope scope = session.scope();
        statement.setString(1, session.sessionId());
        statement.setString(2, scope.tenantId());
        statement.setString(3, scope.principalId());
        statement.setString(4, scope.workspaceId());
        statement.setString(5, scope.agentId());
        statement.setString(6, session.status().name());
        statement.setTimestamp(7, Timestamp.from(session.lastActiveAt()));
        statement.setString(8, session.role().name());
        statement.setString(9, session.taskId());
        statement.setString(10, session.parentSessionId());
        statement.setString(11, session.subagentLabel());
        statement.setString(12, session.nodeId());
        statement.setString(13, session.title());
    }

    @Override
    public void revive(String sessionId, Instant at) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE sessions SET status = 'ACTIVE', ended_at = NULL, last_active_at = ?
                    WHERE session_id = ? AND source = 'DSH'
                    """)) {
                statement.setTimestamp(1, Timestamp.from(at));
                statement.setString(2, sessionId);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void touch(String sessionId, Instant at) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE sessions SET last_active_at = ?
                    WHERE session_id = ? AND status <> 'ENDED'
                    """)) {
                statement.setTimestamp(1, Timestamp.from(at));
                statement.setString(2, sessionId);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void updateTitle(String sessionId, String title) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "UPDATE sessions SET title = ? WHERE session_id = ?")) {
                statement.setString(1, title == null || title.isBlank() ? null : title);
                statement.setString(2, sessionId);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void updateLastReadSeq(String sessionId, long lastReadSeq) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "UPDATE sessions SET last_read_seq = GREATEST(last_read_seq, ?) WHERE session_id = ?")) {
                statement.setLong(1, lastReadSeq);
                statement.setString(2, sessionId);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void updateArchivedAt(String sessionId, Instant archivedAt) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "UPDATE sessions SET archived_at = ? WHERE session_id = ?")) {
                statement.setTimestamp(1, archivedAt == null ? null : Timestamp.from(archivedAt));
                statement.setString(2, sessionId);
                statement.executeUpdate();
                return null;
            }
        });
    }

    private static void insert(Connection connection, String sessionId, SessionScope scope,
                               Instant at) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO sessions (
                    session_id, tenant_id, principal_id, workspace_id, agent_id,
                    status, created_at, last_active_at, ended_at,
                    role, task_id, parent_session_id, subagent_label)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?, ?, NULL,
                        'WORKER', NULL, NULL, NULL)
                ON CONFLICT DO NOTHING
                """)) {
            statement.setString(1, sessionId);
            statement.setString(2, scope.tenantId());
            statement.setString(3, scope.principalId());
            statement.setString(4, scope.workspaceId());
            statement.setString(5, scope.agentId());
            statement.setTimestamp(6, Timestamp.from(at));
            statement.setTimestamp(7, Timestamp.from(at));
            statement.executeUpdate();
        }
    }

    private static Optional<Session> findIn(Connection connection, String sessionId)
            throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM sessions WHERE session_id = ?")) {
            statement.setString(1, sessionId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(map(rows)) : Optional.empty();
            }
        }
    }

    private static Optional<Session> findLatestIn(Connection connection, SessionScope scope,
                                                   boolean mossOnly) throws SQLException {
        String sourceFilter = mossOnly ? " AND source = 'MOSS'" : "";
        try (var statement = connection.prepareStatement("""
                SELECT
                    """ + COLUMNS + """
                FROM sessions
                WHERE tenant_id = ? AND principal_id = ? AND workspace_id = ? AND agent_id = ?
                  AND status <> 'ENDED'""" + sourceFilter + """
                ORDER BY last_active_at DESC
                LIMIT 1
                """)) {
            statement.setString(1, scope.tenantId());
            statement.setString(2, scope.principalId());
            statement.setString(3, scope.workspaceId());
            statement.setString(4, scope.agentId());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(map(rows)) : Optional.empty();
            }
        }
    }

    private static Session map(ResultSet rows) throws SQLException {
        return new Session(
                rows.getString("session_id"),
                new SessionScope(
                        rows.getString("tenant_id"),
                        rows.getString("principal_id"),
                        rows.getString("workspace_id"),
                        rows.getString("agent_id")),
                SessionStatus.valueOf(rows.getString("status")),
                rows.getTimestamp("last_active_at").toInstant(),
                SessionRole.valueOf(rows.getString("role")),
                rows.getString("task_id"),
                rows.getString("parent_session_id"),
                rows.getString("subagent_label"),
                rows.getString("node_id"),
                rows.getString("title"),
                rows.getLong("last_read_seq"),
                rows.getTimestamp("archived_at") == null ? null
                        : rows.getTimestamp("archived_at").toInstant());
    }
}
