package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.IdentityAlreadyBoundException;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;

/** 身份与 Principal 的并发收敛、跨渠道绑定与冲突拒绝。 */
class InMemoryPrincipalStoreTest {

    @Test
    void concurrentSavesForOneIdentityKeepOnePrincipal() throws Exception {
        InMemoryPrincipalStore store = new InMemoryPrincipalStore();
        int threads = 16;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Principal>> saves = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                int n = i;
                saves.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    Principal candidate = principal("p_" + n, 30000 + n);
                    return store.saveHumanWithIdentity(candidate, identity("p_" + n, "cli", "acct_race"));
                }));
            }

            Set<String> winnerIds = new HashSet<>();
            for (Future<Principal> save : saves) {
                winnerIds.add(save.get(10, TimeUnit.SECONDS).principalId());
            }
            assertThat(winnerIds).hasSize(1);
        } finally {
            pool.shutdownNow();
        }

        assertThat(store.listByTenant("t_default")).hasSize(1);
        assertThat(store.listIdentities("t_default", winnerId(store))).hasSize(1);
    }

    @Test
    void samePrincipalCanBindTwoProviders() {
        InMemoryPrincipalStore store = new InMemoryPrincipalStore();
        Principal alice = store.saveHumanWithIdentity(
                principal("p_1", 30000), identity("p_1", "cli", "acct_alice"));

        store.bindIdentity(identity("p_1", "feishu", "on_alice"));

        assertThat(store.findByIdentity("t_default", "cli", "acct_alice")).contains(alice);
        assertThat(store.findByIdentity("t_default", "feishu", "on_alice")).contains(alice);
        assertThat(store.listIdentities("t_default", "p_1")).hasSize(2);
    }

    @Test
    void identityOwnedByAnotherPrincipalIsRejected() {
        InMemoryPrincipalStore store = new InMemoryPrincipalStore();
        store.saveHumanWithIdentity(
                principal("p_1", 30000), identity("p_1", "feishu", "on_shared"));
        store.saveHumanWithIdentity(
                principal("p_2", 30001), identity("p_2", "cli", "acct_bob"));

        assertThatThrownBy(() -> store.bindIdentity(identity("p_2", "feishu", "on_shared")))
                .isInstanceOf(IdentityAlreadyBoundException.class);
        assertThat(store.findByIdentity("t_default", "feishu", "on_shared"))
                .map(Principal::principalId).contains("p_1");
    }

    @Test
    void rebindingSameIdentityIsIdempotent() {
        InMemoryPrincipalStore store = new InMemoryPrincipalStore();
        store.saveHumanWithIdentity(
                principal("p_1", 30000), identity("p_1", "cli", "acct_alice"));

        store.bindIdentity(identity("p_1", "cli", "acct_alice"));

        assertThat(store.listIdentities("t_default", "p_1")).hasSize(1);
    }

    private static String winnerId(InMemoryPrincipalStore store) {
        return store.listByTenant("t_default").get(0).principalId();
    }

    private static Principal principal(String id, int uid) {
        return new Principal(
                id, "t_default", PrincipalKind.HUMAN, null, "Alice",
                uid, PrincipalStatus.ACTIVE);
    }

    private static PrincipalIdentity identity(String principalId, String provider, String externalId) {
        return new PrincipalIdentity("t_default", principalId, provider, externalId);
    }
}
