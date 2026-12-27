package io.github.grandtheory.moss.adapter.postgres;

import io.github.grandtheory.moss.application.port.UidAllocator;

/**
 * 从 PG sequence 分配系统 UID。
 *
 * <p>事务回滚会留下空号（sequence 不参与回滚），但不会重号；空号可以接受。
 */
public final class JdbcUidAllocator implements UidAllocator {

    private final JdbcConnections connections;

    public JdbcUidAllocator(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public int allocate() {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT nextval('principal_uid_seq')")) {
                try (var rows = statement.executeQuery()) {
                    rows.next();
                    return Math.toIntExact(rows.getLong(1));
                }
            }
        });
    }
}
