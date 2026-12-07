package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.TaskService;
import io.github.grandtheory.moss.application.port.TaskFiles;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.TaskStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryTaskStore;
import io.github.grandtheory.moss.harness.support.FixedClock;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

class TaskServiceTest {

    @Test
    void createsDirectoriesAndEnforcesStatusTransitions() {
        var store = new InMemoryTaskStore();
        List<TaskFiles.TaskLocation> locations = new ArrayList<>();
        TaskFiles files = locations::add;
        var clock = new FixedClock(Instant.parse("2026-12-07T00:00:00Z"));
        var service = new TaskService(store, files, new SequentialIdGenerator(), clock);
        Principal principal = new Principal("p_task_service", "t_task_service",
                PrincipalKind.HUMAN, null, "Task", 31000, PrincipalStatus.ACTIVE);
        Workspace workspace = new Workspace("ws_task_service", "t_task_service",
                "p_task_service", Workspace.relativePathFor("t_task_service", "p_task_service"),
                WorkspaceStatus.ACTIVE);

        Task created = service.create(principal, workspace, "竞品分析", "做对比", "两张表");
        assertThat(created.taskId()).isEqualTo("t_1");
        assertThat(created.status()).isEqualTo(TaskStatus.INBOX);
        assertThat(created.relativePath()).isEqualTo("tasks/t_1");
        assertThat(locations).singleElement().satisfies(location -> {
            assertThat(location.principalRelativePath()).isEqualTo(workspace.relativePath());
            assertThat(location.taskRelativePath()).isEqualTo("tasks/t_1");
            assertThat(location.osUid()).isEqualTo(31000);
        });
        assertThat(service.list("t_task_service", "p_task_service", null)).containsExactly(created);

        Task active = service.markActive("t_1");
        assertThat(active.status()).isEqualTo(TaskStatus.ACTIVE);
        assertThat(service.markWaiting("t_1").status()).isEqualTo(TaskStatus.WAITING);
        assertThat(service.markDone("t_1").status()).isEqualTo(TaskStatus.DONE);
        assertThat(service.archive("t_1").status()).isEqualTo(TaskStatus.ARCHIVED);
        assertThatThrownBy(() -> service.markActive("t_1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(service.transition("t_1", TaskStatus.INBOX).status())
                .isEqualTo(TaskStatus.INBOX);
        assertThat(service.markActive("t_1").status()).isEqualTo(TaskStatus.ACTIVE);
    }

    @Test
    void rejectsWorkspaceNotOwnedByPrincipal() {
        var service = new TaskService(new InMemoryTaskStore(), location -> { },
                new SequentialIdGenerator(), new FixedClock(Instant.now()));
        Principal principal = new Principal("p_task_owner", "t_task_owner",
                PrincipalKind.HUMAN, null, "Task", 31001, PrincipalStatus.ACTIVE);
        Workspace other = new Workspace("ws_other", "t_task_owner", "p_other",
                Workspace.relativePathFor("t_task_owner", "p_other"), WorkspaceStatus.ACTIVE);

        assertThatThrownBy(() -> service.create(principal, other, "x", null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
