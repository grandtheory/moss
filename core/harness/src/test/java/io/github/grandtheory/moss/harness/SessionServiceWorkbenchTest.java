package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.SessionBranchException;
import io.github.grandtheory.moss.application.SessionPendingException;
import io.github.grandtheory.moss.application.SessionProject;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTaskStore;
import io.github.grandtheory.moss.harness.support.FixedClock;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

class SessionServiceWorkbenchTest {

    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");
    private static final SessionScope SCOPE =
            new SessionScope("t_1", "p_1", "ws_1", "main@p_1");

    private final InMemorySessionStore sessions = new InMemorySessionStore();
    private final InMemoryTaskStore tasks = new InMemoryTaskStore();
    private final SessionService service = new SessionService(
            sessions, tasks, new SequentialIdGenerator(), new FixedClock(NOW));

    private void createTask(String taskId, Instant archivedAt) {
        tasks.create(new Task(taskId, "t_1", "p_1", "ws_1", "Task", null, null,
                "tasks/" + taskId, NOW, NOW, archivedAt));
    }

    @Test
    void adoptsMainAndLeavesSecondRootPending() {
        createTask("t_1", null);

        Session main = service.adoptRoot(SCOPE, "s_main", NOW);
        assertThat(main.role()).isEqualTo(SessionRole.MAIN);
        assertThat(service.findMain("t_1", "p_1")).contains(main);

        assertThatThrownBy(() -> service.adoptRoot(SCOPE, "s_entry", NOW.plusSeconds(1)))
                .isInstanceOf(SessionPendingException.class);
        assertThat(sessions.find("s_entry")).isEmpty();

        Session worker = service.adoptWorker(
                SCOPE, "s_worker", "t_1", "s_main", "定价收集", NOW.plusSeconds(2));
        assertThat(worker.role()).isEqualTo(SessionRole.WORKER);
        assertThat(worker.taskId()).isEqualTo("t_1");
        assertThat(sessions.listByTask("t_1", "p_1", "t_1")).containsExactly(worker);
    }

    @Test
    void sourceProjectReadsLedgerAndLinkBranchAttachesChild() {
        createTask("t_1", null);
        service.adoptRoot(SCOPE, "s_main", NOW);
        service.adoptWorker(SCOPE, "s_source", "t_1", "s_main", null, NOW.plusSeconds(1));

        SessionProject source = service.sourceProject(SCOPE, "s_source");
        assertThat(source.hasProject()).isTrue();
        assertThat(source.taskId()).isEqualTo("t_1");
        assertThat(source.taskTitle()).isEqualTo("Task");
        assertThat(source.archived()).isFalse();

        SessionProject mainProject = service.sourceProject(SCOPE, "s_main");
        assertThat(mainProject.hasProject()).isFalse();
        assertThat(mainProject.taskId()).isNull();

        Session child = service.linkBranch(SCOPE, "s_source", "s_child", NOW.plusSeconds(2));
        assertThat(child.role()).isEqualTo(SessionRole.WORKER);
        assertThat(child.taskId()).isEqualTo("t_1");
        assertThat(child.parentSessionId()).isEqualTo("s_main");

        // 幂等：重复 link 返回同一行，不重复挂载。
        Session again = service.linkBranch(SCOPE, "s_source", "s_child", NOW.plusSeconds(3));
        assertThat(again.sessionId()).isEqualTo(child.sessionId());
        assertThat(again.taskId()).isEqualTo("t_1");
    }

    @Test
    void rejectsBranchingMainOrArchivedProject() {
        createTask("t_1", null);
        createTask("t_arch", NOW);
        service.adoptRoot(SCOPE, "s_main", NOW);
        service.adoptWorker(SCOPE, "s_arch_source", "t_arch", "s_main", null, NOW.plusSeconds(1));

        assertThatThrownBy(() -> service.linkBranch(SCOPE, "s_main", "s_child", NOW.plusSeconds(2)))
                .isInstanceOf(SessionBranchException.class)
                .hasFieldOrPropertyWithValue("code", "E_SESSION_IS_MAIN");

        assertThat(service.sourceProject(SCOPE, "s_arch_source").archived()).isTrue();
        assertThatThrownBy(() -> service.linkBranch(
                SCOPE, "s_arch_source", "s_child", NOW.plusSeconds(2)))
                .isInstanceOf(SessionBranchException.class)
                .hasFieldOrPropertyWithValue("code", "E_TASK_ARCHIVED");
    }

    @Test
    void concurrentFirstRootsLeaveOneMainAndOnePending() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (String sessionId : List.of("s_root_a", "s_root_b")) {
                results.add(pool.submit(() -> {
                    start.await(2, TimeUnit.SECONDS);
                    try {
                        service.adoptRoot(SCOPE, sessionId, NOW);
                        return "MAIN";
                    } catch (SessionPendingException pending) {
                        return "PENDING";
                    }
                }));
            }
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> result : results) outcomes.add(result.get(5, TimeUnit.SECONDS));
            assertThat(outcomes).containsExactlyInAnyOrder("MAIN", "PENDING");
            long mains = outcomes.stream().filter("MAIN"::equals).count();
            assertThat(mains).isEqualTo(1);
            assertThat(service.findMain("t_1", "p_1")).isPresent();
            assertThat(sessions.find("s_root_a").isPresent()
                    ^ sessions.find("s_root_b").isPresent()).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sourceProjectRejectsMissingTaskAndForeignScope() {
        createTask("t_1", null);
        service.adoptRoot(SCOPE, "s_main", NOW);
        // 直接写一条指向已消失项目的旧行，模拟数据残留。
        sessions.adoptWorker(new Session("s_orphan", SCOPE, SessionStatus.ACTIVE, NOW,
                SessionRole.WORKER, "t_missing", "s_main", null));

        assertThatThrownBy(() -> service.sourceProject(SCOPE, "s_orphan"))
                .isInstanceOf(SessionBranchException.class)
                .hasFieldOrPropertyWithValue("code", "E_SESSION_NOT_FOUND");

        SessionScope other = new SessionScope("t_1", "p_other", "ws_1", "main@p_other");
        assertThatThrownBy(() -> service.sourceProject(other, "s_main"))
                .isInstanceOf(SessionBranchException.class)
                .hasFieldOrPropertyWithValue("code", "E_SESSION_NOT_FOUND");
    }

    @Test
    void linkBranchRejectsChildInAnotherProjectAndSurvivesSourceEnd() {
        createTask("t_1", null);
        createTask("t_2", null);
        service.adoptRoot(SCOPE, "s_main", NOW);
        service.adoptWorker(SCOPE, "s_source", "t_1", "s_main", null, NOW.plusSeconds(1));
        service.adoptWorker(SCOPE, "s_other", "t_2", "s_main", null, NOW.plusSeconds(2));

        assertThatThrownBy(() -> service.linkBranch(
                SCOPE, "s_source", "s_other", NOW.plusSeconds(3)))
                .isInstanceOf(SessionBranchException.class)
                .hasFieldOrPropertyWithValue("code", "E_SESSION_LINKED_OTHER");

        Session child = service.linkBranch(
                SCOPE, "s_source", "s_child", NOW.plusSeconds(4));
        service.end("s_source");
        Session reloaded = service.find("s_child").orElseThrow();
        assertThat(reloaded.taskId()).isEqualTo("t_1");
        assertThat(reloaded.parentSessionId()).isEqualTo(child.parentSessionId());
    }

    @Test
    void markDormantIsResumableAndReAdoptionRevives() {
        createTask("t_1", null);
        service.adoptRoot(SCOPE, "s_main", NOW);
        service.adoptWorker(SCOPE, "s_worker", "t_1", "s_main", "定价收集", NOW.plusSeconds(1));

        assertThat(service.markDormant("s_worker")).get()
                .extracting(Session::status).isEqualTo(SessionStatus.DORMANT);
        Session dormant = service.find("s_worker").orElseThrow();
        assertThat(dormant.status()).isEqualTo(SessionStatus.DORMANT);
        assertThat(dormant.resumable()).isTrue();
        // 幂等：重复 markDormant 不改变状态和 lastActiveAt。
        assertThat(service.markDormant("s_worker")).get()
                .extracting(Session::status).isEqualTo(SessionStatus.DORMANT);
        assertThat(service.markDormant("s_worker").orElseThrow().lastActiveAt())
                .isEqualTo(dormant.lastActiveAt());

        Session revived = service.adoptWorker(
                SCOPE, "s_worker", "t_1", "s_main", null, NOW.plusSeconds(5));
        assertThat(revived.status()).isEqualTo(SessionStatus.ACTIVE);
        assertThat(revived.subagentLabel()).isEqualTo("定价收集");

        assertThat(service.markDormant("s_main")).get()
                .extracting(Session::status).isEqualTo(SessionStatus.DORMANT);
        Session mainRevived = service.adoptRoot(SCOPE, "s_main", NOW.plusSeconds(6));
        assertThat(mainRevived.status()).isEqualTo(SessionStatus.ACTIVE);
        assertThat(mainRevived.role()).isEqualTo(SessionRole.MAIN);
    }

    @Test
    void markDormantKeepsEndedTerminal() {
        createTask("t_1", null);
        service.adoptRoot(SCOPE, "s_main", NOW);
        service.adoptWorker(SCOPE, "s_worker", "t_1", "s_main", null, NOW.plusSeconds(1));
        service.end("s_worker");
        assertThat(service.find("s_worker").orElseThrow().status())
                .isEqualTo(SessionStatus.ENDED);
        assertThat(service.markDormant("s_worker")).get()
                .extracting(Session::status).isEqualTo(SessionStatus.ENDED);
        assertThat(service.find("s_worker").orElseThrow().resumable()).isFalse();
    }

    @Test
    void rejectsWorkerWithNonMainParent() {
        createTask("t_1", null);
        service.adoptRoot(SCOPE, "s_main", NOW);
        service.adoptWorker(SCOPE, "s_source", "t_1", "s_main", null, NOW.plusSeconds(1));

        assertThatThrownBy(() -> service.adoptWorker(
                SCOPE, "s_worker", "t_1", "s_source", "label", NOW.plusSeconds(2)))
                .isInstanceOf(RuntimeException.class);
    }
}
