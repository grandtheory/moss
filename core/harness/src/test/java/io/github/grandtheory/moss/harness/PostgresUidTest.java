package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.JdbcPrincipalStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcTenantStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcUidAllocator;
import io.github.grandtheory.moss.adapter.postgres.PersistenceException;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;

/** A5：UID 跨重启唯一、稳定；重复 UID 被数据库拒绝。 */
class PostgresUidTest extends PostgresTestSupport {

    @Test
    void uidsAreUniqueAndStableAcrossRestarts() {
        Set<Integer> uids = new HashSet<>();
        int storedUid;
        try (var first = open()) {
            var connections = first.connections();
            new JdbcTenantStore(connections).ensure(
                    new Tenant("t_uid_restart", "UidRestart", TenantStatus.ACTIVE));
            var allocator = new JdbcUidAllocator(connections);
            var principals = new JdbcPrincipalStore(connections);
            storedUid = allocator.allocate();
            principals.save(new Principal(
                    "p_uid_restart", "t_uid_restart", PrincipalKind.HUMAN, null, "Restart",
                    storedUid, PrincipalStatus.ACTIVE));
            uids.add(storedUid);
            for (int i = 0; i < 2; i++) {
                uids.add(allocator.allocate());
            }
        }
        try (var second = open()) {
            var connections = second.connections();
            assertThat(new JdbcPrincipalStore(connections)
                    .find("t_uid_restart", "p_uid_restart"))
                    .get()
                    .extracting(Principal::osUid)
                    .isEqualTo(storedUid);

            var allocator = new JdbcUidAllocator(connections);
            for (int i = 0; i < 3; i++) {
                uids.add(allocator.allocate());
            }
        }
        assertThat(uids).hasSize(6).allMatch(uid -> uid > 0);
    }

    @Test
    void duplicateUidIsRejected() {
        try (var database = open()) {
            var connections = database.connections();
            var tenants = new JdbcTenantStore(connections);
            var principals = new JdbcPrincipalStore(connections);
            var uids = new JdbcUidAllocator(connections);
            tenants.ensure(new Tenant("t_uid", "Uid", TenantStatus.ACTIVE));

            int uid = uids.allocate();
            principals.save(new Principal(
                    "p_uid_1", "t_uid", PrincipalKind.HUMAN, null, "One",
                    uid, PrincipalStatus.ACTIVE));

            assertThatThrownBy(() -> principals.save(new Principal(
                    "p_uid_2", "t_uid", PrincipalKind.HUMAN, null, "Two",
                    uid, PrincipalStatus.ACTIVE)))
                    .isInstanceOf(PersistenceException.class)
                    .satisfies(failure -> assertThat(
                            ((SQLException) failure.getCause()).getSQLState())
                            .isEqualTo("23505"));
        }
    }
}
