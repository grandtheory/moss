package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.TaskService;
import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.application.port.TaskFiles;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryTaskStore;
import io.github.grandtheory.moss.harness.support.FixedClock;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

class TaskServiceTest {

    @Test
    void createsUpdatesAndArchivesTask() {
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

        Task created = service.create(principal, workspace, "竞品分析", "做对比",
                "先列来源");
        assertThat(created.taskId()).isEqualTo("t_1");
        assertThat(created.archived()).isFalse();
        assertThat(created.description()).isEqualTo("做对比");
        assertThat(created.instructions()).isEqualTo("先列来源");
        assertThat(created.relativePath()).isEqualTo("tasks/t_1");
        assertThat(locations).singleElement().satisfies(location -> {
            assertThat(location.principalRelativePath()).isEqualTo(workspace.relativePath());
            assertThat(location.taskRelativePath()).isEqualTo("tasks/t_1");
            assertThat(location.osUid()).isEqualTo(31000);
        });
        assertThat(service.list("t_task_service", "p_task_service", ArchivedFilter.ALL))
                .containsExactly(created);

        Task updated = service.update("t_1", "竞品分析（终）", "做对比（终）", "换一条");
        assertThat(updated.title()).isEqualTo("竞品分析（终）");
        assertThat(updated.description()).isEqualTo("做对比（终）");
        assertThat(updated.instructions()).isEqualTo("换一条");
        assertThat(updated.archived()).isFalse();

        Task archived = service.archive("t_1");
        assertThat(archived.archived()).isTrue();
        assertThat(archived.instructions()).isEqualTo("换一条");
        assertThat(archived.archivedAt()).isNotNull();
        assertThat(service.list("t_task_service", "p_task_service", ArchivedFilter.HIDE))
                .isEmpty();
        assertThat(service.list("t_task_service", "p_task_service", ArchivedFilter.ONLY))
                .containsExactly(archived);
        assertThatThrownBy(() -> service.update("t_1", "改不动", null, null))
                .isInstanceOf(IllegalStateException.class);

        Task restored = service.unarchive("t_1");
        assertThat(restored.archived()).isFalse();
        assertThat(restored.archivedAt()).isNull();
        assertThat(service.list("t_task_service", "p_task_service", ArchivedFilter.HIDE))
                .containsExactly(restored);
        assertThat(service.update("t_1", "可以再改", null, null).title())
                .isEqualTo("可以再改");

        assertThatThrownBy(() -> service.update(
                "t_1", "太长", null, "x".repeat(8001)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("8000");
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
