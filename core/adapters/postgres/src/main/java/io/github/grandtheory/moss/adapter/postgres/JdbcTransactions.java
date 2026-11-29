package io.github.grandtheory.moss.adapter.postgres;

import java.util.function.Supplier;

import io.github.grandtheory.moss.application.port.TransactionRunner;

/** 把应用层的一段工作交给 {@link JdbcConnections} 的事务。 */
public final class JdbcTransactions implements TransactionRunner {

    private final JdbcConnections connections;

    public JdbcTransactions(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public <T> T run(Supplier<T> work) {
        return connections.inTransaction(work);
    }
}
