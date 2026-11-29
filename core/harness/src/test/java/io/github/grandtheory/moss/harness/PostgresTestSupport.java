package io.github.grandtheory.moss.harness;

import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.grandtheory.moss.adapter.postgres.PostgresDatabase;
import io.github.grandtheory.moss.adapter.postgres.PostgresSettings;

/** PG 用例的共享容器；本机没有 Docker 时整类记为未执行。 */
@Testcontainers(disabledWithoutDocker = true)
abstract class PostgresTestSupport {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16")
                    .withDatabaseName("moss")
                    .withUsername("moss")
                    .withPassword("moss");

    static PostgresSettings settings() {
        return new PostgresSettings(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4);
    }

    static PostgresDatabase open() {
        return PostgresDatabase.open(settings());
    }
}
