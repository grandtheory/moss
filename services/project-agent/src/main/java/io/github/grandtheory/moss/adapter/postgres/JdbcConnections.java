package io.github.grandtheory.moss.adapter.postgres;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;

import javax.sql.DataSource;

/**
 * 连接获取与线程绑定：事务内所有 store 复用同一条连接。
 *
 * <p>没有事务时每次操作借用并归还连接；进入事务后绑定到当前线程，嵌套调用复用。
 */
public final class JdbcConnections {

    @FunctionalInterface
    public interface SqlWork<T> {
        T apply(Connection connection) throws SQLException;
    }

    private final DataSource dataSource;
    private final ThreadLocal<Connection> bound = new ThreadLocal<>();

    public JdbcConnections(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public <T> T with(SqlWork<T> work) {
        Connection current = bound.get();
        if (current != null) {
            return apply(work, current);
        }
        try (Connection connection = dataSource.getConnection()) {
            return apply(work, connection);
        } catch (SQLException failure) {
            throw new PersistenceException("数据库操作失败", failure);
        }
    }

    public <T> T inTransaction(Supplier<T> work) {
        if (bound.get() != null) {
            return work.get();
        }
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            Throwable primary = null;
            try {
                connection.setAutoCommit(false);
                connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                bound.set(connection);
                T result = work.get();
                connection.commit();
                return result;
            } catch (SQLException failure) {
                primary = failure;
                rollback(connection, failure);
                throw new PersistenceException("事务失败", failure);
            } catch (RuntimeException | Error failure) {
                primary = failure;
                rollback(connection, failure);
                throw failure;
            } finally {
                bound.remove();
                try {
                    connection.setAutoCommit(autoCommit);
                } catch (SQLException restoreFailure) {
                    if (primary != null) {
                        primary.addSuppressed(restoreFailure);
                    }
                }
            }
        } catch (SQLException failure) {
            throw new PersistenceException("事务失败", failure);
        }
    }

    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private static <T> T apply(SqlWork<T> work, Connection connection) {
        try {
            return work.apply(connection);
        } catch (SQLException failure) {
            throw new PersistenceException("数据库操作失败", failure);
        }
    }
}
