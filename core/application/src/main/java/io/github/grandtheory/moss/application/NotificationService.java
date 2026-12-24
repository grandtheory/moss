package io.github.grandtheory.moss.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.NotificationDeliveryPort;
import io.github.grandtheory.moss.application.port.NotificationStore;
import io.github.grandtheory.moss.domain.NotificationDelivery;
import io.github.grandtheory.moss.domain.NotificationDevice;
import io.github.grandtheory.moss.domain.NotificationDeviceStatus;
import io.github.grandtheory.moss.domain.NotificationEvent;
import io.github.grandtheory.moss.domain.NotificationEventKind;
import io.github.grandtheory.moss.domain.NotificationPairing;
import io.github.grandtheory.moss.domain.NotificationPairingStatus;
import io.github.grandtheory.moss.domain.NotificationTargetType;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.ResultPack;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.Task;

/**
 * 通知能力应用服务：设备配对/解绑、完成事件入库与投递、设备状态派生。
 *
 * <p>明文配对码与设备 token 只在创建时返回一次，库里只存 SHA-256。
 */
public final class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    public static final Duration PAIRING_TTL = Duration.ofMinutes(5);
    public static final Duration EVENT_RETENTION = Duration.ofHours(24);
    public static final Duration RECONNECT_GRACE = Duration.ofMinutes(2);
    public static final int SUMMARY_MAX_CODE_POINTS = 120;
    public static final int DEVICE_NAME_MAX_CODE_POINTS = 80;
    private static final Duration PAIRING_RETENTION = Duration.ofHours(24);
    private static final String DEFAULT_SUMMARY = "本轮已完成。";
    private static final String DEFAULT_DEVICE_NAME = "Android 手机";

    private final NotificationStore store;
    private final ResultPackService results;
    private final NotificationDeliveryPort delivery;
    private final IdGenerator ids;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public NotificationService(NotificationStore store, ResultPackService results,
                               NotificationDeliveryPort delivery, IdGenerator ids, Clock clock) {
        this.store = store;
        this.results = results;
        this.delivery = delivery;
        this.ids = ids;
        this.clock = clock;
    }

    public record PairingStart(String pairingId, String code, Instant expiresAt) {
    }

    public record PairingView(String pairingId, NotificationPairingStatus status,
                              String deviceId, DeviceView device, Instant expiresAt) {
    }

    public record PairedDevice(String deviceId, String deviceToken) {
    }

    public record DeviceView(String deviceId, String name, NotificationDeviceStatus status,
                             Instant lastSeenAt, Instant lastDisconnectedAt, Instant createdAt) {
    }

    // ---- 配对 ----

    public PairingStart startPairing(Principal principal) {
        prune();
        Instant now = clock.now();
        String code = randomToken(24);
        NotificationPairing pairing = new NotificationPairing(
                ids.next("pr_"), principal.tenantId(), principal.principalId(),
                sha256(code), NotificationPairingStatus.PENDING, null,
                now, now.plus(PAIRING_TTL), null);
        store.savePairing(pairing);
        log.info("moss notifications pairing created pairing={}", pairing.pairingId());
        return new PairingStart(pairing.pairingId(), code, pairing.expiresAt());
    }

    public PairingView pairingStatus(Principal principal, String pairingId) {
        prune();
        return pairingView(expirePairingIfNeeded(
                requireOwnedPairing(principal, pairingId)));
    }

    /** 该 Principal 最近一次配对（含 DENIED/EXPIRED），供内部查询；设置页恢复态改用客户端 claim 校验。 */
    public Optional<PairingView> latestPairing(Principal principal) {
        prune();
        return store.findLatestPairing(principal.tenantId(), principal.principalId())
                .map(this::expirePairingIfNeeded)
                .map(this::pairingView);
    }

    /** 只有创建该配对的浏览器持有原始配对码；轮询/领取 cookie 前校验该凭证。 */
    public boolean verifyPairingClaim(Principal principal, String pairingId, String code) {
        NotificationPairing pairing = requireOwnedPairing(principal, pairingId);
        if (code == null || code.isBlank()) {
            return false;
        }
        byte[] expected = pairing.codeHash().getBytes(StandardCharsets.UTF_8);
        byte[] actual = sha256(code).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    private NotificationPairing expirePairingIfNeeded(NotificationPairing pairing) {
        if (pairing.status() == NotificationPairingStatus.PAIRED
                || pairing.status() == NotificationPairingStatus.EXPIRED) {
            return pairing;
        }
        Instant now = clock.now();
        if (now.isBefore(pairing.expiresAt())) {
            return pairing;
        }
        NotificationPairing expired = pairing.withStatus(
                NotificationPairingStatus.EXPIRED, null, now);
        store.savePairing(expired);
        return store.findPairing(pairing.pairingId())
                .filter(current -> current.status() == NotificationPairingStatus.PAIRED)
                .orElse(expired);
    }

    private PairingView pairingView(NotificationPairing pairing) {
        DeviceView device = null;
        if (pairing.status() == NotificationPairingStatus.PAIRED
                && pairing.deviceId() != null) {
            device = store.findDevice(pairing.deviceId())
                    .map(this::view)
                    .orElse(null);
        }
        return new PairingView(pairing.pairingId(), pairing.status(),
                pairing.deviceId(), device, pairing.expiresAt());
    }

    public PairedDevice pairDevice(String code, String deviceName) {
        String trimmedCode = trimToNull(code);
        if (trimmedCode == null) {
            throw new NotificationException("E_BAD_ARGS", "缺少配对码");
        }
        prune();
        Instant now = clock.now();
        NotificationPairing pairing = store.findPairingByCodeHash(sha256(trimmedCode))
                .orElseThrow(() -> new NotificationException(
                        "E_PAIRING_NOT_FOUND", "配对码不存在"));
        if (pairing.status() == NotificationPairingStatus.PAIRED) {
            throw new NotificationException("E_PAIRING_NOT_PENDING", "配对码已使用");
        }
        if (pairing.status() == NotificationPairingStatus.EXPIRED
                || (pairing.status() != NotificationPairingStatus.PAIRED
                        && !now.isBefore(pairing.expiresAt()))) {
            if (pairing.status() != NotificationPairingStatus.EXPIRED) {
                store.savePairing(pairing.withStatus(
                        NotificationPairingStatus.EXPIRED, null, now));
            }
            throw new NotificationException("E_PAIRING_EXPIRED", "配对码已过期");
        }
        if (pairing.status() != NotificationPairingStatus.PENDING
                && pairing.status() != NotificationPairingStatus.DENIED) {
            throw new NotificationException("E_PAIRING_NOT_PENDING", "配对码不可用");
        }
        String deviceId = ids.next("dev_");
        String token = randomToken(32);
        NotificationDevice device = new NotificationDevice(
                deviceId, pairing.tenantId(), pairing.principalId(),
                normalizeDeviceName(deviceName), sha256(token), true,
                null, null, now);
        NotificationPairing paired = pairing.withStatus(
                NotificationPairingStatus.PAIRED, deviceId, now);
        NotificationStore.PairOutcome outcome = store.pairDevice(device, paired, now);
        if (outcome == NotificationStore.PairOutcome.EXPIRED) {
            store.savePairing(pairing.withStatus(
                    NotificationPairingStatus.EXPIRED, null, now));
            throw new NotificationException("E_PAIRING_EXPIRED", "配对码已过期");
        }
        if (outcome != NotificationStore.PairOutcome.PAIRED) {
            throw new NotificationException("E_PAIRING_NOT_PENDING", "配对码不可用");
        }
        log.info("moss notifications device paired device={} principal={}",
                deviceId, pairing.principalId());
        return new PairedDevice(deviceId, token);
    }

    public void denyPairing(String code, String reason) {
        String trimmedCode = trimToNull(code);
        if (trimmedCode == null) {
            throw new NotificationException("E_BAD_ARGS", "缺少配对码");
        }
        Instant now = clock.now();
        NotificationPairing pairing = store.findPairingByCodeHash(sha256(trimmedCode))
                .orElseThrow(() -> new NotificationException(
                        "E_PAIRING_NOT_FOUND", "配对码不存在"));
        if (pairing.status() != NotificationPairingStatus.PENDING
                && pairing.status() != NotificationPairingStatus.DENIED) {
            return;
        }
        if (!now.isBefore(pairing.expiresAt())) {
            store.savePairing(pairing.withStatus(
                    NotificationPairingStatus.EXPIRED, null, now));
            return;
        }
        store.savePairing(pairing.withStatus(NotificationPairingStatus.DENIED, null, now));
    }

    private NotificationPairing requireOwnedPairing(Principal principal, String pairingId) {
        NotificationPairing pairing = store.findPairing(pairingId)
                .orElseThrow(() -> new NotificationException(
                        "E_PAIRING_NOT_FOUND", "配对不存在"));
        if (!pairing.tenantId().equals(principal.tenantId())
                || !pairing.principalId().equals(principal.principalId())) {
            throw new NotificationException("E_FORBIDDEN", "无权访问该配对");
        }
        return pairing;
    }

    // ---- 设备 ----

    public Optional<NotificationDevice> authenticateDevice(String token) {
        String trimmed = trimToNull(token);
        if (trimmed == null) {
            return Optional.empty();
        }
        return store.findDeviceByTokenHash(sha256(trimmed));
    }

    public Optional<NotificationDevice> findOwnedDevice(
            Principal principal, String deviceId) {
        return store.findDevice(deviceId)
                .filter(device -> device.tenantId().equals(principal.tenantId())
                        && device.principalId().equals(principal.principalId()));
    }

    public List<DeviceView> listDevices(Principal principal) {
        return store.listDevices(principal.tenantId(), principal.principalId())
                .stream().map(this::view).toList();
    }

    public Optional<DeviceView> localDevice(Principal principal, String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return Optional.empty();
        }
        return findOwnedDevice(principal, deviceId).map(this::view);
    }

    public boolean unbind(Principal principal, String deviceId) {
        return unbind(principal.tenantId(), principal.principalId(), deviceId);
    }

    public boolean unbind(String tenantId, String principalId, String deviceId) {
        boolean deleted = store.deleteDevice(tenantId, principalId, deviceId);
        if (deleted) {
            delivery.close(deviceId);
            log.info("moss notifications device unbound device={} principal={}",
                    deviceId, principalId);
        }
        return deleted;
    }

    public NotificationDevice deviceConnected(String deviceId) {
        Instant now = clock.now();
        prune();
        NotificationDevice device = store.findDevice(deviceId)
                .orElseThrow(() -> new NotificationException(
                        "E_DEVICE_NOT_FOUND", "设备不存在"));
        NotificationDevice next = device.connected(now);
        store.saveDevice(next);
        log.info("moss notifications device connected device={}", deviceId);
        return next;
    }

    public void deviceDisconnected(String deviceId) {
        Instant now = clock.now();
        store.findDevice(deviceId).ifPresent(device -> {
            store.saveDevice(device.disconnected(now));
            log.info("moss notifications device disconnected device={}", deviceId);
        });
    }

    public NotificationDevice setNotificationsEnabled(String deviceId, boolean enabled) {
        NotificationDevice device = store.findDevice(deviceId)
                .orElseThrow(() -> new NotificationException(
                        "E_DEVICE_NOT_FOUND", "设备不存在"));
        NotificationDevice next = device.withNotificationsEnabled(enabled);
        store.saveDevice(next);
        if (!enabled) {
            delivery.close(deviceId);
        }
        log.info("moss notifications device enabled={} device={}", enabled, deviceId);
        return next;
    }

    public NotificationDeviceStatus statusOf(NotificationDevice device) {
        if (!device.notificationsEnabled()) {
            return NotificationDeviceStatus.PERMISSION_DENIED;
        }
        if (delivery.isConnected(device.deviceId())) {
            return NotificationDeviceStatus.CONNECTED;
        }
        Instant now = clock.now();
        Instant since = device.lastDisconnectedAt() != null
                ? device.lastDisconnectedAt()
                : device.lastSeenAt() != null ? device.lastSeenAt() : device.createdAt();
        if (since != null && !now.isAfter(since.plus(RECONNECT_GRACE))) {
            return NotificationDeviceStatus.RECONNECTING;
        }
        return NotificationDeviceStatus.OFFLINE;
    }

    public DeviceView view(NotificationDevice device) {
        return new DeviceView(device.deviceId(), device.name(), statusOf(device),
                device.lastSeenAt(), device.lastDisconnectedAt(), device.createdAt());
    }

    // ---- 事件与投递 ----

    /**
     * 记录一次主会话/项目会话正常完成；重复 sourceKey 或没有绑定设备时返回 false。
     */
    public boolean recordCompletion(Principal principal, Session session, Task task,
                                    String lastAssistantMessage, String sourceKey) {
        if (session == null || sourceKey == null || sourceKey.isBlank()) {
            return false;
        }
        if (!session.scope().tenantId().equals(principal.tenantId())
                || !session.scope().principalId().equals(principal.principalId())) {
            return false;
        }
        NotificationEventKind kind;
        NotificationTargetType targetType;
        String title;
        String taskId = null;
        if (session.role() == SessionRole.MAIN) {
            kind = NotificationEventKind.MAIN_COMPLETED;
            targetType = NotificationTargetType.MAIN;
            title = "主会话已完成";
        } else {
            if (session.taskId() == null || task == null || task.archived()) {
                return false;
            }
            if (!task.tenantId().equals(principal.tenantId())
                    || !task.principalId().equals(principal.principalId())
                    || !task.taskId().equals(session.taskId())) {
                return false;
            }
            kind = NotificationEventKind.PROJECT_COMPLETED;
            targetType = NotificationTargetType.PROJECT;
            taskId = task.taskId();
            String label = session.subagentLabel() == null
                    || session.subagentLabel().isBlank()
                    ? session.sessionId() : session.subagentLabel();
            title = "《" + task.title() + "》/《" + label + "》已完成";
        }
        List<NotificationDevice> devices = store.listDevices(
                principal.tenantId(), principal.principalId());
        if (devices.isEmpty()) {
            return false;
        }
        String rawSummary = lastAssistantMessage;
        if (kind == NotificationEventKind.PROJECT_COMPLETED) {
            Optional<ResultPack> pack = results.findBySession(session.sessionId());
            if (pack.isPresent()) {
                rawSummary = pack.get().summary();
            }
        }
        String body = normalizeSummary(rawSummary);
        return createAndDeliver(principal, sourceKey, kind, title, body,
                targetType, session.sessionId(), taskId, devices, false);
    }

    public boolean sendTest(Principal principal, String deviceId, String mainSessionId) {
        NotificationDevice device = findOwnedDevice(principal, deviceId)
                .orElseThrow(() -> new NotificationException(
                        "E_DEVICE_NOT_FOUND", "设备不存在"));
        if (!delivery.isConnected(deviceId)) {
            throw new NotificationException("E_DEVICE_OFFLINE", "设备不在线");
        }
        prune();
        String eventId = ids.next("ntf_");
        String sourceKey = "test_" + eventId;
        Instant now = clock.now();
        NotificationEvent event = new NotificationEvent(
                eventId, principal.tenantId(), principal.principalId(), sourceKey,
                NotificationEventKind.TEST, "测试通知",
                "Moss 完成通知已开启，主会话或项目会话完成后会在这里提醒你。",
                NotificationTargetType.MAIN, mainSessionId, null, now);
        NotificationDelivery row = NotificationDelivery.pending(
                eventId, device.deviceId(), now);
        if (!store.createEvent(event, List.of(row))) {
            return false;
        }
        NotificationMessage message = NotificationMessage.from(event);
        if (!deliverQuietly(device.deviceId(), message)) {
            store.markSkipped(eventId, device.deviceId(), "OFFLINE", clock.now());
            log.info("moss notifications test skipped event={} device={} reason=OFFLINE",
                    eventId, device.deviceId());
            throw new NotificationException("E_DEVICE_OFFLINE", "设备不在线");
        }
        store.markSent(device.deviceId(), List.of(eventId), clock.now());
        log.info("moss notifications test sent event={} device={}",
                eventId, device.deviceId());
        return true;
    }

    private boolean createAndDeliver(Principal principal, String sourceKey,
                                     NotificationEventKind kind, String title, String body,
                                     NotificationTargetType targetType, String sessionId,
                                     String taskId, List<NotificationDevice> devices,
                                     boolean bypassForeground) {
        prune();
        Instant now = clock.now();
        String eventId = ids.next("ntf_");
        NotificationEvent event = new NotificationEvent(
                eventId, principal.tenantId(), principal.principalId(), sourceKey,
                kind, title, body, targetType, sessionId, taskId, now);
        List<NotificationDelivery> rows = new ArrayList<>();
        List<String> deliverable = new ArrayList<>();
        for (NotificationDevice device : devices) {
            if (!bypassForeground && delivery.isWebForeground(device.deviceId())) {
                rows.add(NotificationDelivery.skipped(
                        eventId, device.deviceId(), "FOREGROUND", now));
            } else {
                rows.add(NotificationDelivery.pending(eventId, device.deviceId(), now));
                deliverable.add(device.deviceId());
            }
        }
        if (!store.createEvent(event, rows)) {
            return false;
        }
        log.info("moss notifications event enqueued event={} kind={} devices={} pending={} skipped={} skippedReason={}",
                eventId, kind, rows.size(), deliverable.size(),
                rows.size() - deliverable.size(),
                deliverable.size() < rows.size() ? "FOREGROUND" : "NONE");
        NotificationMessage message = NotificationMessage.from(event);
        for (String deviceId : deliverable) {
            if (deliverQuietly(deviceId, message)) {
                store.markSent(deviceId, List.of(eventId), clock.now());
                log.info("moss notifications event sent event={} device={}",
                        eventId, deviceId);
            } else {
                log.info("moss notifications event queued event={} device={} reason=OFFLINE",
                        eventId, deviceId);
            }
        }
        return true;
    }

    private boolean deliverQuietly(String deviceId, NotificationMessage message) {
        try {
            return delivery.deliver(deviceId, message);
        } catch (RuntimeException failure) {
            return false;
        }
    }

    public List<NotificationMessage> pendingForDevice(String deviceId) {
        prune();
        return store.pendingForDevice(deviceId,
                clock.now().minus(EVENT_RETENTION));
    }

    public void markSent(String deviceId, List<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) {
            return;
        }
        store.markSent(deviceId, eventIds, clock.now());
    }

    public int markAcked(String deviceId, List<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) {
            throw new NotificationException("E_BAD_ARGS", "eventIds 不能为空");
        }
        if (eventIds.size() > 50) {
            throw new NotificationException("E_BAD_ARGS", "eventIds 最多 50 个");
        }
        for (String id : eventIds) {
            if (id == null || id.isBlank()) {
                throw new NotificationException("E_BAD_ARGS", "eventId 不能为空");
            }
        }
        store.markAcked(deviceId, eventIds, clock.now());
        log.info("moss notifications ack device={} count={}", deviceId, eventIds.size());
        return eventIds.size();
    }

    public void prune() {
        Instant now = clock.now();
        store.prune(now.minus(EVENT_RETENTION), now.minus(PAIRING_RETENTION));
    }

    // ---- 规则辅助 ----

    public static String normalizeSummary(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_SUMMARY;
        }
        String collapsed = raw.strip().replaceAll("\\s+", " ");
        if (collapsed.codePointCount(0, collapsed.length()) <= SUMMARY_MAX_CODE_POINTS) {
            return collapsed;
        }
        int end = collapsed.offsetByCodePoints(0, SUMMARY_MAX_CODE_POINTS);
        return collapsed.substring(0, end) + "…";
    }

    public static String normalizeDeviceName(String raw) {
        String collapsed = raw == null ? "" : raw.strip().replaceAll("\\s+", " ");
        if (collapsed.isEmpty()) {
            return DEFAULT_DEVICE_NAME;
        }
        if (collapsed.codePointCount(0, collapsed.length())
                <= DEVICE_NAME_MAX_CODE_POINTS) {
            return collapsed;
        }
        int end = collapsed.offsetByCodePoints(0, DEVICE_NAME_MAX_CODE_POINTS);
        return collapsed.substring(0, end).strip();
    }

    private String randomToken(int bytes) {
        byte[] buffer = new byte[bytes];
        random.nextBytes(buffer);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buffer);
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

}
