package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.JdbcConfirmationStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcMainWakeupStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodeBindingStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodePairingStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodePreferenceStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodeStore;

/** v38 新增 PG store 的 SQL 冒烟；完整契约仍由既有 StoreContractTest 覆盖旧 store。 */
class PostgresV38StoresTest extends PostgresTestSupport {

    @Test
    void v38StoreQueriesExecuteOnPostgres() {
        try (var database = open()) {
            var connections = database.connections();
            assertThat(new JdbcConfirmationStore(connections)
                    .listByMainSession("t_test", "p_test", "s_test", 10)).isEmpty();
            assertThat(new JdbcNodePairingStore(connections)
                    .listByPrincipal("t_test", "p_test")).isEmpty();
            assertThat(new JdbcMainWakeupStore(connections)
                    .listByMainSession("t_test", "p_test", "s_test", 10)).isEmpty();
            assertThat(new JdbcNodeStore(connections).find("nd_missing")).isEmpty();
            assertThat(new JdbcNodeBindingStore(connections)
                    .findByNodeId("nd_missing")).isEmpty();
            assertThat(new JdbcNodePreferenceStore(connections)
                    .find("t_test", "p_test")).isEmpty();
        }
    }
}
