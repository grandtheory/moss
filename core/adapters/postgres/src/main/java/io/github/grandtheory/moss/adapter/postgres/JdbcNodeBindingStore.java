package io.github.grandtheory.moss.adapter.postgres;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.NodeBindingStore;
import io.github.grandtheory.moss.domain.NodeBinding;

public final class JdbcNodeBindingStore implements NodeBindingStore {

    private final JdbcConnections connections;

    public JdbcNodeBindingStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public NodeBinding create(NodeBinding binding) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO node_bindings (node_id, tenant_id, principal_id, workspace_id, bound_at)
                    VALUES (?, ?, ?, ?, ?)
                    """)) {
                statement.setString(1, binding.nodeId());
                statement.setString(2, binding.tenantId());
                statement.setString(3, binding.principalId());
                statement.setString(4, binding.workspaceId());
                statement.setTimestamp(5, Timestamp.from(binding.boundAt()));
                statement.executeUpdate();
                return binding;
            }
        });
    }

    @Override
    public Optional<NodeBinding> findByNodeId(String nodeId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT node_id, tenant_id, principal_id, workspace_id, bound_at
                    FROM node_bindings WHERE node_id = ?
                    """)) {
                statement.setString(1, nodeId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new NodeBinding(
                            rows.getString("node_id"), rows.getString("tenant_id"),
                            rows.getString("principal_id"), rows.getString("workspace_id"),
                            rows.getTimestamp("bound_at").toInstant()));
                }
            }
        });
    }

    @Override
    public List<NodeBinding> listByPrincipal(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT node_id, tenant_id, principal_id, workspace_id, bound_at
                    FROM node_bindings WHERE tenant_id = ? AND principal_id = ?
                    ORDER BY bound_at, node_id
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<NodeBinding> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(new NodeBinding(rows.getString("node_id"),
                                rows.getString("tenant_id"), rows.getString("principal_id"),
                                rows.getString("workspace_id"),
                                rows.getTimestamp("bound_at").toInstant()));
                    }
                    return result;
                }
            }
        });
    }
}
