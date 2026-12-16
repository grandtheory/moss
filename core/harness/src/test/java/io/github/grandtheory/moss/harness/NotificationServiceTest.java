package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.NotificationException;
import io.github.grandtheory.moss.application.NotificationMessage;
import io.github.grandtheory.moss.application.NotificationService;
import io.github.grandtheory.moss.application.ResultPackService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.NotificationDeliveryPort;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.NotificationDeviceStatus;
import io.github.grandtheory.moss.domain.NotificationEventKind;
import io.github.grandtheory.moss.domain.NotificationPairingStatus;
import io.github.grandtheory.moss.domain.NotificationTargetType;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryNotificationStore;
import io.github.grandtheory.moss.harness.memory.InMemoryResultPackStore;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

class NotificationServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-16T00:00:00Z");

    private static final class MutableClock implements Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public Instant now() {
            return now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }
    }

    private static final class FakeDelivery implements NotificationDeliveryPort {
        final Set<String> connected = new HashSet<>();
        final Set<String> foreground = new HashSet<>();
        final List<NotificationMessage> delivered = new ArrayList<>();
        final List<String> closed = new ArrayList<>();

        @Override
        public boolean deliver(String deviceId, NotificationMessage message) {
            if (!connected.contains(deviceId)) {
                return false;
            }
            delivered.add(message);
            return true;
        }

        @Override
        public boolean isConnected(String deviceId) {
            return connected.contains(deviceId);
        }

        @Override
        public boolean isWebForeground(String deviceId) {
            return foreground.contains(deviceId);
        }

        @Override
        public void close(String deviceId) {
            closed.add(deviceId);
            connected.remove(deviceId);
        }
    }

    private final MutableClock clock = new MutableClock(NOW);
    private final InMemoryNotificationStore store = new InMemoryNotificationStore();
    private final InMemoryResultPackStore resultPacks = new InMemoryResultPackStore();
    private final SequentialIdGenerator ids = new SequentialIdGenerator();
    private final FakeDelivery delivery = new FakeDelivery();
    private final ResultPackService results = new ResultPackService(resultPacks, ids, clock);
    private final NotificationService service =
            new NotificationService(store, results, delivery, ids, clock);

    private final Tenant tenant = new Tenant("t_notify", "Notify", TenantStatus.ACTIVE);
    private final Principal principal = new Principal(
            "p_notify", "t_notify", PrincipalKind.HUMAN, null, "Notify",
            32100, PrincipalStatus.ACTIVE);
    private final Principal other = new Principal(
            "p_other", "t_notify", PrincipalKind.HUMAN, null, "Other",
            32101, PrincipalStatus.ACTIVE);
    private final Workspace workspace = new Workspace(
            "ws_p_notify", "t_notify", "p_notify", Workspace.relativePathFor("t_notify", "p_notify"), WorkspaceStatus.ACTIVE);
    private final Agent agent = new Agent(
            "main@p_notify", "t_notify", "p_notify", AgentKind.MAIN,
            "Moss", AgentStatus.ACTIVE);
    private final SessionScope scope = new SessionScope(
            "t_notify", "p_notify", "ws_p_notify", "main@p_notify");
    private final Session mainSession = new Session(
            "s_main", scope, SessionStatus.ACTIVE, NOW,
            SessionRole.MAIN, null, null, null);
    private final Task task = new Task(
            "t_task", "t_notify", "p_notify", "ws_p_notify", "本地服务验证",
            null, null, "tasks/t_task", NOW, NOW, null);
    private final Session workerSession = new Session(
            "s_worker", scope, SessionStatus.ACTIVE, NOW,
            SessionRole.WORKER, "t_task", "s_main", "本地验证会话");

    private String pairDevice() {
        NotificationService.PairingStart start = service.startPairing(principal);
        NotificationService.PairedDevice paired =
                service.pairDevice(start.code(), "OPPO Find X8");
        delivery.connected.add(paired.deviceId());
        return paired.deviceId();
    }

    @Test
    void projectAndMainCompletionBuildExpectedContentAndDeliveryRows() {
        String deviceId = pairDevice();
        assertThat(service.recordCompletion(principal, workerSession, task,
                "结论：LOCAL_V34_OK。", "evt_1")).isTrue();

        assertThat(delivery.delivered).hasSize(1);
        NotificationMessage project = delivery.delivered.getFirst();
        assertThat(project.kind()).isEqualTo(NotificationEventKind.PROJECT_COMPLETED);
        assertThat(project.title()).isEqualTo("《本地服务验证》/《本地验证会话》已完成");
        assertThat(project.body()).isEqualTo("结论：LOCAL_V34_OK。");
        assertThat(project.target().type()).isEqualTo(NotificationTargetType.PROJECT);
        assertThat(project.target().sessionId()).isEqualTo("s_worker");
        assertThat(project.target().taskId()).isEqualTo("t_task");
        assertThat(service.pendingForDevice(deviceId))
                .extracting(NotificationMessage::eventId)
                .containsExactly(project.eventId());

        String longText = "第一行\n\n  第二行\t" + "字".repeat(150);
        assertThat(service.recordCompletion(principal, mainSession, null,
                longText, "evt_2")).isTrue();
        NotificationMessage main = delivery.delivered.get(1);
        assertThat(main.kind()).isEqualTo(NotificationEventKind.MAIN_COMPLETED);
        assertThat(main.title()).isEqualTo("主会话已完成");
        assertThat(main.body()).doesNotContain("\n", "\t");
        assertThat(main.body().codePointCount(0, main.body().length()))
                .isLessThanOrEqualTo(121);
        assertThat(main.body()).endsWith("…");
        assertThat(main.target().type()).isEqualTo(NotificationTargetType.MAIN);
        assertThat(main.target().sessionId()).isEqualTo("s_main");

        results.record(principal, task, workerSession, "结果包结论", null, null, null, null);
        assertThat(service.recordCompletion(principal, workerSession, task,
                "最后助手消息", "evt_3")).isTrue();
        assertThat(delivery.delivered.get(2).body()).isEqualTo("结果包结论");

        Session blankWorker = new Session(
                "s_worker_blank", scope, SessionStatus.ACTIVE, NOW,
                SessionRole.WORKER, "t_task", "s_main", "空摘要会话");
        assertThat(service.recordCompletion(principal, blankWorker, task,
                null, "evt_4")).isTrue();
        assertThat(delivery.delivered.get(3).body()).isEqualTo("本轮已完成。");
    }

    @Test
    void skipsArchivedEntryDuplicatesAndAppliesForegroundSuppression() {
        String deviceA = pairDevice();
        Task archived = new Task(
                "t_archived", "t_notify", "p_notify", "ws_p_notify", "归档项目",
                null, null, "tasks/t_archived", NOW, NOW, NOW);
        Session archivedSession = new Session(
                "s_archived", scope, SessionStatus.ACTIVE, NOW,
                SessionRole.WORKER, "t_archived", "s_main", "归档会话");
        assertThat(service.recordCompletion(principal, archivedSession, archived,
                "摘要", "evt_a")).isFalse();

        Session entryWorker = new Session(
                "s_entry", scope, SessionStatus.ACTIVE, NOW,
                SessionRole.WORKER, null, null, null);
        assertThat(service.recordCompletion(principal, entryWorker, null,
                "摘要", "evt_b")).isFalse();

        delivery.foreground.add(deviceA);
        assertThat(service.recordCompletion(principal, mainSession, null,
                "前台完成", "evt_c")).isTrue();
        assertThat(delivery.delivered).isEmpty();

        delivery.foreground.remove(deviceA);
        assertThat(service.recordCompletion(principal, mainSession, null,
                "重复提交", "evt_c")).isFalse();
        assertThat(delivery.delivered).isEmpty();

        assertThat(service.recordCompletion(principal, mainSession, null,
                "后台完成", "evt_d")).isTrue();
        assertThat(delivery.delivered).hasSize(1);
        assertThat(delivery.delivered.getFirst().body()).isEqualTo("后台完成");
    }

    @Test
    void foregroundSuppressionIsPerDeviceAndTestBypassesIt() {
        String deviceA = pairDevice();
        NotificationService.PairingStart second = service.startPairing(principal);
        String deviceB = service.pairDevice(second.code(), "小米手机").deviceId();
        delivery.connected.add(deviceB);
        delivery.foreground.add(deviceA);

        assertThat(service.recordCompletion(principal, mainSession, null,
                "新完成", "evt_pair")).isTrue();
        assertThat(delivery.delivered).hasSize(1);
        assertThat(service.pendingForDevice(deviceA)).isEmpty();
        assertThat(service.pendingForDevice(deviceB)).hasSize(1);

        assertThat(service.sendTest(principal, deviceA, null)).isTrue();
        assertThat(delivery.delivered).hasSize(2);
        NotificationMessage test = delivery.delivered.get(1);
        assertThat(test.kind()).isEqualTo(NotificationEventKind.TEST);
        assertThat(test.title()).isEqualTo("测试通知");
        assertThat(test.body())
                .isEqualTo("Moss 完成通知已开启，主会话或项目会话完成后会在这里提醒你。");

        delivery.connected.remove(deviceB);
        assertThatThrownBy(() -> service.sendTest(principal, deviceB, null))
                .isInstanceOf(NotificationException.class)
                .extracting(error -> ((NotificationException) error).code())
                .isEqualTo("E_DEVICE_OFFLINE");
    }

    @Test
    void pendingQueueRetainsFor24HoursAndAckStopsReplay() {
        String deviceId = pairDevice();
        delivery.connected.remove(deviceId);
        assertThat(service.recordCompletion(principal, mainSession, null,
                "第一条", "evt_q1")).isTrue();
        clock.advance(Duration.ofSeconds(5));
        assertThat(service.recordCompletion(principal, mainSession, null,
                "第二条", "evt_q2")).isTrue();
        assertThat(service.pendingForDevice(deviceId))
                .extracting(NotificationMessage::body)
                .containsExactly("第一条", "第二条");

        service.markAcked(deviceId, List.of(
                service.pendingForDevice(deviceId).getFirst().eventId()));
        assertThat(service.pendingForDevice(deviceId))
                .extracting(NotificationMessage::body)
                .containsExactly("第二条");

        clock.advance(Duration.ofHours(24).plusMinutes(1));
        assertThat(service.pendingForDevice(deviceId)).isEmpty();

        assertThat(service.recordCompletion(other, mainSession, null,
                "另一个 Principal", "evt_other")).isFalse();
    }

    @Test
    void pairingRejectsExpiredAndReusedCodesAndAllowsDeniedRetry() {
        NotificationService.PairingStart first = service.startPairing(principal);
        clock.advance(Duration.ofMinutes(6));
        assertThat(service.pairingStatus(principal, first.pairingId()).status())
                .isEqualTo(NotificationPairingStatus.EXPIRED);
        assertThatThrownBy(() -> service.pairDevice(first.code(), "手机"))
                .isInstanceOf(NotificationException.class)
                .extracting(error -> ((NotificationException) error).code())
                .isEqualTo("E_PAIRING_EXPIRED");

        NotificationService.PairingStart second = service.startPairing(principal);
        service.denyPairing(second.code(), "permission-denied");
        assertThat(service.pairingStatus(principal, second.pairingId()).status())
                .isEqualTo(NotificationPairingStatus.DENIED);
        NotificationService.PairedDevice paired =
                service.pairDevice(second.code(), "  OPPO   Find X8  ");
        assertThat(service.findOwnedDevice(principal, paired.deviceId())).isPresent();
        assertThat(service.findOwnedDevice(other, paired.deviceId())).isEmpty();
        assertThatThrownBy(() -> service.pairDevice(second.code(), "手机"))
                .isInstanceOf(NotificationException.class)
                .extracting(error -> ((NotificationException) error).code())
                .isEqualTo("E_PAIRING_NOT_PENDING");
        assertThatThrownBy(() -> service.pairingStatus(other, second.pairingId()))
                .isInstanceOf(NotificationException.class)
                .extracting(error -> ((NotificationException) error).code())
                .isEqualTo("E_FORBIDDEN");
        assertThat(service.verifyPairingClaim(
                principal, second.pairingId(), second.code())).isTrue();
        assertThat(service.verifyPairingClaim(
                principal, second.pairingId(), "wrong-code")).isFalse();
        assertThatThrownBy(() -> service.verifyPairingClaim(
                other, second.pairingId(), second.code()))
                .isInstanceOf(NotificationException.class)
                .extracting(error -> ((NotificationException) error).code())
                .isEqualTo("E_FORBIDDEN");

        NotificationService.PairingStart third = service.startPairing(principal);
        service.denyPairing(third.code(), "permission-denied");
        clock.advance(Duration.ofMinutes(6));
        assertThat(service.pairingStatus(principal, third.pairingId()).status())
                .isEqualTo(NotificationPairingStatus.EXPIRED);
        assertThat(service.latestPairing(principal).orElseThrow().pairingId())
                .isEqualTo(third.pairingId());
    }

    @Test
    void deviceStatusFollowsConnectionReconnectGraceAndPermission() {
        String deviceId = pairDevice();
        NotificationService.DeviceView connected = service.localDevice(principal, deviceId)
                .orElseThrow();
        assertThat(connected.status()).isEqualTo(NotificationDeviceStatus.CONNECTED);

        delivery.connected.remove(deviceId);
        NotificationService.DeviceView reconnect = service.localDevice(principal, deviceId)
                .orElseThrow();
        assertThat(reconnect.status()).isEqualTo(NotificationDeviceStatus.RECONNECTING);
        clock.advance(Duration.ofMinutes(3));
        assertThat(service.localDevice(principal, deviceId).orElseThrow().status())
                .isEqualTo(NotificationDeviceStatus.OFFLINE);
        clock.advance(Duration.ofMinutes(3));
        service.deviceConnected(deviceId);

        service.deviceConnected(deviceId);
        service.deviceDisconnected(deviceId);
        assertThat(service.localDevice(principal, deviceId).orElseThrow().status())
                .isEqualTo(NotificationDeviceStatus.RECONNECTING);
        clock.advance(Duration.ofMinutes(3));
        assertThat(service.localDevice(principal, deviceId).orElseThrow().status())
                .isEqualTo(NotificationDeviceStatus.OFFLINE);

        service.setNotificationsEnabled(deviceId, false);
        assertThat(delivery.closed).contains(deviceId);
        assertThat(service.localDevice(principal, deviceId).orElseThrow().status())
                .isEqualTo(NotificationDeviceStatus.PERMISSION_DENIED);
    }
}
