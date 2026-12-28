package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.LocalSessionService;
import io.github.grandtheory.moss.application.NodeAssignmentService;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.NodeRegistryService.NodeView;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;

/** 本地会话 catalog：空白判定与未命名标题回退。 */
class LocalSessionCatalogTest {

    @Test
    @SuppressWarnings("unchecked")
    void catalogMarksBlankSessionsAndFallsBackUntitledTitle() {
        SessionStore sessions = mock(SessionStore.class);
        TaskStore tasks = mock(TaskStore.class);
        NodeRegistryService registry = mock(NodeRegistryService.class);
        NodeConnectionPort connections = mock(NodeConnectionPort.class);
        SessionEventStore events = mock(SessionEventStore.class);
        NodeAssignmentService assignments = mock(NodeAssignmentService.class);
        IdGenerator ids = mock(IdGenerator.class);
        Clock clock = mock(Clock.class);
        PortalAuditService audit = mock(PortalAuditService.class);
        LocalSessionService service = new LocalSessionService(sessions, tasks, registry,
                connections, events, assignments, ids, clock, null, audit);

        Instant now = Instant.parse("2026-12-28T12:00:00Z");
        Task task = new Task("t_local", "t_default", "p_test", "ws_p_test",
                "本地项目", null, null, "tasks/t_local", now, now, null,
                "nd_local", "projects/demo");
        SessionScope scope = new SessionScope("t_default", "p_test", "ws_p_test", "main@p_test");
        Session blank = new Session("s_blank", scope, SessionStatus.ACTIVE, now,
                SessionRole.WORKER, "t_local", "s_main", null, "nd_local", null, 0L, null);
        Session nonBlank = new Session("s_nonblank", scope, SessionStatus.ACTIVE, now,
                SessionRole.WORKER, "t_local", "s_main", null, "nd_local", "已有标题", 0L, null);

        when(clock.now()).thenReturn(now);
        when(registry.listNodes("t_default", "p_test")).thenReturn(List.of());
        when(tasks.list(eq("t_default"), eq("p_test"), eq(ArchivedFilter.ALL)))
                .thenReturn(List.of(task));
        when(sessions.listByTask("t_default", "p_test", "t_local"))
                .thenReturn(List.of(blank, nonBlank));
        when(registry.nodeName("t_default", "p_test", "nd_local")).thenReturn("我的 Mac");
        when(registry.statusOfNode("t_default", "p_test", "nd_local")).thenReturn(NodeStatus.ONLINE);
        when(assignments.localSessionRunning("s_blank")).thenReturn(true);
        when(events.latestOfType("s_blank", SessionEventType.TURN_STARTED)).thenReturn(Optional.empty());
        when(events.latestOfType("s_blank", SessionEventType.TURN_ENDED)).thenReturn(Optional.empty());
        when(events.latestOfType("s_blank", SessionEventType.SESSION_READ)).thenReturn(Optional.empty());
        when(events.latestOfType("s_nonblank", SessionEventType.TURN_STARTED))
                .thenReturn(Optional.of(mock(SessionEvent.class)));
        when(events.latestOfType("s_nonblank", SessionEventType.TURN_ENDED)).thenReturn(Optional.empty());
        when(events.latestOfType("s_nonblank", SessionEventType.SESSION_READ)).thenReturn(Optional.empty());

        Map<String, Object> response = service.catalog("t_default", "p_test");
        List<Map<String, Object>> list = (List<Map<String, Object>>) response.get("sessions");
        assertThat(list).hasSize(2);
        Map<String, Object> blankSummary = list.get(0);
        assertThat(blankSummary).containsEntry("blank", true);
        assertThat(blankSummary).containsEntry("displayTitle", "新会话");
        assertThat(blankSummary).containsEntry("running", true);
        assertThat(blankSummary).containsEntry("nodeName", "我的 Mac");
        Map<String, Object> nonBlankSummary = list.get(1);
        assertThat(nonBlankSummary).containsEntry("blank", false);
        assertThat(nonBlankSummary).containsEntry("displayTitle", "已有标题");
    }

    @Test
    void localSessionPortIsConnectedForOnlineLocalNode() {
        SessionStore sessions = mock(SessionStore.class);
        TaskStore tasks = mock(TaskStore.class);
        NodeRegistryService registry = mock(NodeRegistryService.class);
        NodeConnectionPort connections = mock(NodeConnectionPort.class);
        SessionEventStore events = mock(SessionEventStore.class);
        NodeAssignmentService assignments = mock(NodeAssignmentService.class);
        IdGenerator ids = mock(IdGenerator.class);
        Clock clock = mock(Clock.class);
        PortalAuditService audit = mock(PortalAuditService.class);
        LocalSessionService service = new LocalSessionService(sessions, tasks, registry,
                connections, events, assignments, ids, clock, null, audit);
        Instant now = Instant.parse("2026-12-28T12:00:00Z");
        Task task = new Task("t_local", "t_default", "p_test", "ws_p_test",
                "本地项目", null, null, "tasks/t_local", now, now, null,
                "nd_local", "projects/demo");
        Session session = new Session("s_local", new SessionScope(
                "t_default", "p_test", "ws_p_test", "main@p_test"), SessionStatus.ACTIVE, now,
                SessionRole.WORKER, "t_local", "s_main", null, "nd_local", "标题", 0L, null);
        when(sessions.find("s_local")).thenReturn(Optional.of(session));
        when(tasks.find("t_local")).thenReturn(Optional.of(task));
        when(registry.findOwnedByNameOrId("t_default", "p_test", "nd_local"))
                .thenReturn(mock(io.github.grandtheory.moss.domain.Node.class));
        when(registry.statusOf(any())).thenReturn(NodeStatus.ONLINE);
        when(connections.isConnected("nd_local")).thenReturn(true);
        assertThat(service.authorize("t_default", "p_test", "s_local").status())
                .isEqualTo(NodeStatus.ONLINE);
        when(connections.isConnected("nd_local")).thenReturn(false);
        assertThatThrownByOnline(service);
    }

    private static void assertThatThrownByOnline(LocalSessionService service) {
        LocalSessionService.LocalRef ref = service.authorize("t_default", "p_test", "s_local");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.requireOnline(ref))
                .isInstanceOf(io.github.grandtheory.moss.application.NodeException.class)
                .hasMessageContaining("节点离线");
    }
}
