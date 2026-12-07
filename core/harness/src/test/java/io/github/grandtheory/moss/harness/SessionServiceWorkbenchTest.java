package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.TaskStatus;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTaskStore;
import io.github.grandtheory.moss.harness.support.FixedClock;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

class SessionServiceWorkbenchTest {

    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");

    @Test
    void adoptsMainEntryAndWorker() {
        var sessions = new InMemorySessionStore();
        var tasks = new InMemoryTaskStore();
        var service = new SessionService(sessions, tasks,
                new SequentialIdGenerator(), new FixedClock(NOW));
        SessionScope scope = new SessionScope("t_1", "p_1", "ws_1", "main@p_1");
        tasks.create(new Task("t_1", "t_1", "p_1", "ws_1", "Task", null, null,
                TaskStatus.INBOX, "tasks/t_1", NOW, NOW, null));

        Session main = service.adoptRoot(scope, "s_main", NOW);
        assertThat(main.role()).isEqualTo(SessionRole.MAIN);
        assertThat(service.findMain("t_1", "p_1")).contains(main);

        Session entry = service.adoptRoot(scope, "s_entry", NOW.plusSeconds(1));
        assertThat(entry.role()).isEqualTo(SessionRole.WORKER);
        assertThat(entry.taskId()).isNull();
        assertThat(service.findMain("t_1", "p_1")).contains(main);

        Session worker = service.adoptWorker(
                scope, "s_worker", "t_1", "s_main", "定价收集", NOW.plusSeconds(2));
        assertThat(worker.role()).isEqualTo(SessionRole.WORKER);
        assertThat(worker.taskId()).isEqualTo("t_1");
        assertThat(sessions.listByTask("t_1", "p_1", "t_1")).containsExactly(worker);
    }

    @Test
    void rejectsWorkerWithNonMainParent() {
        var sessions = new InMemorySessionStore();
        var tasks = new InMemoryTaskStore();
        var service = new SessionService(sessions, tasks,
                new SequentialIdGenerator(), new FixedClock(NOW));
        SessionScope scope = new SessionScope("t_1", "p_1", "ws_1", "main@p_1");
        tasks.create(new Task("t_1", "t_1", "p_1", "ws_1", "Task", null, null,
                TaskStatus.INBOX, "tasks/t_1", NOW, NOW, null));
        service.adoptRoot(scope, "s_main", NOW);
        service.adoptRoot(scope, "s_entry", NOW.plusSeconds(1));

        assertThatThrownBy(() -> service.adoptWorker(
                scope, "s_worker", "t_1", "s_entry", "label", NOW.plusSeconds(2)))
                .isInstanceOf(RuntimeException.class);
    }
}
