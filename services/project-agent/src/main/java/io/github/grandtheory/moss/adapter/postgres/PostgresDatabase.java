package io.github.grandtheory.moss.adapter.postgres;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 一个 PostgreSQL 连接池 + 已跑完迁移的 schema。
 *
 * <p>打开即迁移；迁移失败直接抛错，不允许带着半套 schema 启动。
 */
public final class PostgresDatabase implements AutoCloseable {

    private final HikariDataSource dataSource;
    private final JdbcConnections connections;
    private final JdbcTransactions transactions;

    private PostgresDatabase(HikariDataSource dataSource) {
        this.dataSource = dataSource;
        this.connections = new JdbcConnections(dataSource);
        this.transactions = new JdbcTransactions(connections);
    }

    public static PostgresDatabase open(PostgresSettings settings) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(settings.jdbcUrl());
        config.setUsername(settings.user());
        config.setPassword(settings.password());
        config.setMaximumPoolSize(settings.poolSize());
        config.setPoolName("moss-postgres");
        HikariDataSource dataSource = new HikariDataSource(config);
        try {
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();
        } catch (FlywayException failure) {
            dataSource.close();
            throw new IllegalStateException("数据库迁移失败", failure);
        } catch (RuntimeException | Error failure) {
            dataSource.close();
            throw failure;
        }
        return new PostgresDatabase(dataSource);
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public JdbcConnections connections() {
        return connections;
    }

    public JdbcTransactions transactions() {
        return transactions;
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
