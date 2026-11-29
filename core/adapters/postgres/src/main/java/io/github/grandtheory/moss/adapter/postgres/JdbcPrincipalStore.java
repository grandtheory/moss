package io.github.grandtheory.moss.adapter.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.IdentityAlreadyBoundException;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;

/** principals 与 principal_identities 的 JDBC 实现。 */
public final class JdbcPrincipalStore implements PrincipalStore {

    private static final String COLUMNS = """
            principal_id, tenant_id, kind, owner_principal_id, display_name, os_uid, status
            """;

    private final JdbcConnections connections;

    public JdbcPrincipalStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Optional<Principal> find(String tenantId, String principalId) {
        return connections.with(connection -> findIn(connection, tenantId, principalId));
    }

    @Override
    public Optional<Principal> findByIdentity(
            String tenantId, String provider, String externalId) {
        return connections.with(connection ->
                findByIdentityIn(connection, tenantId, provider, externalId));
    }

    @Override
    public List<Principal> listByTenant(String tenantId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM principals WHERE tenant_id = ? ORDER BY principal_id")) {
                statement.setString(1, tenantId);
                return principals(statement.executeQuery());
            }
        });
    }

    @Override
    public List<PrincipalIdentity> listIdentities(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT tenant_id, principal_id, provider, external_id
                    FROM principal_identities
                    WHERE tenant_id = ? AND principal_id = ?
                    ORDER BY provider, external_id
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                List<PrincipalIdentity> identities = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        identities.add(new PrincipalIdentity(
                                rows.getString("tenant_id"),
                                rows.getString("principal_id"),
                                rows.getString("provider"),
                                rows.getString("external_id")));
                    }
                }
                return identities;
            }
        });
    }

    @Override
    public Principal saveHumanWithIdentity(Principal candidate, PrincipalIdentity identity) {
        return connections.inTransaction(() -> {
            Optional<Principal> existing = connections.with(connection ->
                    findByIdentityIn(connection, identity.tenantId(),
                            identity.provider(), identity.externalId()));
            if (existing.isPresent()) {
                return existing.get();
            }
            return connections.with(connection -> {
                var savepoint = connection.setSavepoint();
                insertPrincipal(connection, candidate);
                int inserted = insertIdentity(connection, identity);
                if (inserted == 0) {
                    connection.rollback(savepoint);
                    return findByIdentityIn(connection, identity.tenantId(),
                                    identity.provider(), identity.externalId())
                            .orElseThrow(() -> new IllegalStateException(
                                    "身份已存在但读不到 Principal: " + identity.provider()
                                            + ":" + identity.externalId()));
                }
                connection.releaseSavepoint(savepoint);
                return candidate;
            });
        });
    }

    @Override
    public void bindIdentity(PrincipalIdentity identity) {
        connections.with(connection -> {
            int inserted = insertIdentity(connection, identity);
            if (inserted == 1) {
                return null;
            }
            String owner = identityOwner(connection, identity);
            if (owner == null) {
                throw new IllegalStateException(
                        "身份绑定冲突但读不到归属: " + identity.provider()
                                + ":" + identity.externalId());
            }
            if (!owner.equals(identity.principalId())) {
                throw new IdentityAlreadyBoundException(
                        "渠道身份已绑定到另一个 Principal: " + identity.provider()
                                + ":" + identity.externalId());
            }
            return null;
        });
    }

    @Override
    public void save(Principal principal) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO principals (
                        principal_id, tenant_id, kind, owner_principal_id,
                        display_name, os_uid, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, now(), now())
                    ON CONFLICT (principal_id) DO UPDATE SET
                        kind = EXCLUDED.kind,
                        owner_principal_id = EXCLUDED.owner_principal_id,
                        display_name = EXCLUDED.display_name,
                        os_uid = EXCLUDED.os_uid,
                        status = EXCLUDED.status,
                        updated_at = now()
                    WHERE principals.tenant_id = EXCLUDED.tenant_id
                    """)) {
                statement.setString(1, principal.principalId());
                statement.setString(2, principal.tenantId());
                statement.setString(3, principal.kind().name());
                statement.setString(4, principal.ownerPrincipalId());
                statement.setString(5, principal.displayName());
                statement.setInt(6, principal.osUid());
                statement.setString(7, principal.status().name());
                int updated = statement.executeUpdate();
                if (updated == 0) {
                    throw new IllegalStateException(
                            "principalId 已属于其他租户: " + principal.principalId());
                }
                return null;
            }
        });
    }

    private static void insertPrincipal(Connection connection, Principal principal)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO principals (
                    principal_id, tenant_id, kind, owner_principal_id,
                    display_name, os_uid, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now(), now())
                """)) {
            statement.setString(1, principal.principalId());
            statement.setString(2, principal.tenantId());
            statement.setString(3, principal.kind().name());
            statement.setString(4, principal.ownerPrincipalId());
            statement.setString(5, principal.displayName());
            statement.setInt(6, principal.osUid());
            statement.setString(7, principal.status().name());
            statement.executeUpdate();
        }
    }

    private static int insertIdentity(Connection connection, PrincipalIdentity identity)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO principal_identities (
                    tenant_id, principal_id, provider, external_id, created_at)
                VALUES (?, ?, ?, ?, now())
                ON CONFLICT (tenant_id, provider, external_id) DO NOTHING
                """)) {
            statement.setString(1, identity.tenantId());
            statement.setString(2, identity.principalId());
            statement.setString(3, identity.provider());
            statement.setString(4, identity.externalId());
            return statement.executeUpdate();
        }
    }

    private static Optional<Principal> findIn(
            Connection connection, String tenantId, String principalId) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM principals WHERE tenant_id = ? AND principal_id = ?")) {
            statement.setString(1, tenantId);
            statement.setString(2, principalId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(map(rows)) : Optional.empty();
            }
        }
    }

    private static Optional<Principal> findByIdentityIn(
            Connection connection, String tenantId, String provider, String externalId)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT p.principal_id, p.tenant_id, p.kind, p.owner_principal_id,
                       p.display_name, p.os_uid, p.status
                FROM principals p
                JOIN principal_identities i
                  ON i.tenant_id = p.tenant_id AND i.principal_id = p.principal_id
                WHERE i.tenant_id = ? AND i.provider = ? AND i.external_id = ?
                """)) {
            statement.setString(1, tenantId);
            statement.setString(2, provider);
            statement.setString(3, externalId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(map(rows)) : Optional.empty();
            }
        }
    }

    private static String identityOwner(Connection connection, PrincipalIdentity identity)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT principal_id FROM principal_identities
                WHERE tenant_id = ? AND provider = ? AND external_id = ?
                """)) {
            statement.setString(1, identity.tenantId());
            statement.setString(2, identity.provider());
            statement.setString(3, identity.externalId());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString("principal_id") : null;
            }
        }
    }

    private static List<Principal> principals(ResultSet rows) throws SQLException {
        List<Principal> principals = new ArrayList<>();
        while (rows.next()) {
            principals.add(map(rows));
        }
        return principals;
    }

    private static Principal map(ResultSet rows) throws SQLException {
        return new Principal(
                rows.getString("principal_id"),
                rows.getString("tenant_id"),
                PrincipalKind.valueOf(rows.getString("kind")),
                rows.getString("owner_principal_id"),
                rows.getString("display_name"),
                rows.getInt("os_uid"),
                PrincipalStatus.valueOf(rows.getString("status")));
    }
}
