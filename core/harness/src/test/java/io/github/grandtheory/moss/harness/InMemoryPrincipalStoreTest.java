package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;

/** 并发首次进入同一账号时，内存表也必须只保留一个 human Principal。 */
class InMemoryPrincipalStoreTest {

    @Test
    void concurrentSavesForOneAccountKeepOnePrincipal() throws Exception {
        InMemoryPrincipalStore store = new InMemoryPrincipalStore();
        int threads = 16;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> saves = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                int n = i;
                saves.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    store.save(new Principal(
                            "p_" + n, "t_default", PrincipalKind.HUMAN, "acct_race", null,
                            "Race", 30000 + n, PrincipalStatus.ACTIVE));
                    return null;
                }));
            }
            for (Future<?> save : saves) {
                save.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(store.findByAccount("t_default", "acct_race")).isPresent();
        assertThat(store.listByTenant("t_default")).hasSize(1);
    }
}
