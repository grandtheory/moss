package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.github.grandtheory.moss.application.NotificationMessage;
import io.github.grandtheory.moss.application.port.NotificationStore;
import io.github.grandtheory.moss.domain.NotificationDelivery;
import io.github.grandtheory.moss.domain.NotificationDeliveryState;
import io.github.grandtheory.moss.domain.NotificationDevice;
import io.github.grandtheory.moss.domain.NotificationEvent;
import io.github.grandtheory.moss.domain.NotificationPairing;

/** 契约测试与无数据库模式用的通知表；行为与 PG 实现一致。 */
public final class InMemoryNotificationStore implements NotificationStore {

    private record DeliveryKey(String eventId, String deviceId) {
    }

    private final Map<String, NotificationPairing> pairings = new LinkedHashMap<>();
    private final Map<String, NotificationDevice> devices = new LinkedHashMap<>();
    private final Map<String, NotificationEvent> events = new LinkedHashMap<>();
    private final Map<DeliveryKey, NotificationDelivery> deliveries = new HashMap<>();

    @Override
    public synchronized void savePairing(NotificationPairing pairing) {
        NotificationPairing existing = pairings.get(pairing.pairingId());
        if (existing != null && existing.status()
                == io.github.grandtheory.moss.domain.NotificationPairingStatus.PAIRED) {
            return;
        }
        pairings.put(pairing.pairingId(), pairing);
    }

    @Override
    public synchronized Optional<NotificationPairing> findPairing(String pairingId) {
        return Optional.ofNullable(pairings.get(pairingId));
    }

    @Override
    public synchronized Optional<NotificationPairing> findPairingByCodeHash(String codeHash) {
        return pairings.values().stream()
                .filter(pairing -> pairing.codeHash().equals(codeHash))
                .findFirst();
    }

    @Override
    public synchronized void saveDevice(NotificationDevice device) {
        devices.put(device.deviceId(), device);
    }

    @Override
    public synchronized Optional<NotificationDevice> findDevice(String deviceId) {
        return Optional.ofNullable(devices.get(deviceId));
    }

    @Override
    public synchronized Optional<NotificationDevice> findDeviceByTokenHash(String tokenHash) {
        return devices.values().stream()
                .filter(device -> device.tokenHash().equals(tokenHash))
                .findFirst();
    }

    @Override
    public synchronized List<NotificationDevice> listDevices(
            String tenantId, String principalId) {
        return devices.values().stream()
                .filter(device -> device.tenantId().equals(tenantId)
                        && device.principalId().equals(principalId))
                .sorted(Comparator.comparing(NotificationDevice::createdAt)
                        .thenComparing(NotificationDevice::deviceId))
                .toList();
    }

    @Override
    public synchronized boolean deleteDevice(
            String tenantId, String principalId, String deviceId) {
        NotificationDevice device = devices.get(deviceId);
        if (device == null || !device.tenantId().equals(tenantId)
                || !device.principalId().equals(principalId)) {
            return false;
        }
        devices.remove(deviceId);
        deliveries.keySet().removeIf(key -> key.deviceId().equals(deviceId));
        return true;
    }

    @Override
    public synchronized PairOutcome pairDevice(
            NotificationDevice device, NotificationPairing pairing, Instant now) {
        NotificationPairing existing = pairings.get(pairing.pairingId());
        if (existing == null) {
            return PairOutcome.NOT_PENDING;
        }
        if (existing.status() != io.github.grandtheory.moss.domain.NotificationPairingStatus.PENDING
                && existing.status() != io.github.grandtheory.moss.domain.NotificationPairingStatus.DENIED) {
            return PairOutcome.NOT_PENDING;
        }
        if (!now.isBefore(existing.expiresAt())) {
            return PairOutcome.EXPIRED;
        }
        devices.put(device.deviceId(), device);
        pairings.put(pairing.pairingId(), pairing);
        return PairOutcome.PAIRED;
    }

    @Override
    public synchronized Optional<NotificationPairing> findLatestPairing(
            String tenantId, String principalId) {
        return pairings.values().stream()
                .filter(pairing -> pairing.tenantId().equals(tenantId)
                        && pairing.principalId().equals(principalId))
                .max(Comparator.comparing(NotificationPairing::createdAt)
                        .thenComparing(NotificationPairing::pairingId));
    }

    @Override
    public synchronized boolean createEvent(
            NotificationEvent event, List<NotificationDelivery> rows) {
        boolean duplicate = events.values().stream()
                .anyMatch(existing -> existing.tenantId().equals(event.tenantId())
                        && existing.principalId().equals(event.principalId())
                        && existing.sourceKey().equals(event.sourceKey()));
        if (duplicate) {
            return false;
        }
        events.put(event.eventId(), event);
        for (NotificationDelivery row : rows) {
            deliveries.put(new DeliveryKey(row.eventId(), row.deviceId()), row);
        }
        return true;
    }

    @Override
    public synchronized List<NotificationMessage> pendingForDevice(
            String deviceId, Instant createdAfter) {
        List<NotificationMessage> result = new ArrayList<>();
        deliveries.forEach((key, row) -> {
            if (!key.deviceId().equals(deviceId)
                    || (row.state() != NotificationDeliveryState.PENDING
                            && row.state() != NotificationDeliveryState.SENT)) {
                return;
            }
            NotificationEvent event = events.get(row.eventId());
            if (event == null || event.createdAt().isBefore(createdAfter)) {
                return;
            }
            result.add(NotificationMessage.from(event));
        });
        result.sort(Comparator.comparing((NotificationMessage message) ->
                        events.get(message.eventId()).createdAt())
                .thenComparing(NotificationMessage::eventId));
        return result;
    }

    @Override
    public synchronized void markSent(String deviceId, List<String> eventIds, Instant at) {
        for (String eventId : eventIds) {
            DeliveryKey key = new DeliveryKey(eventId, deviceId);
            NotificationDelivery row = deliveries.get(key);
            if (row != null && row.state() == NotificationDeliveryState.PENDING) {
                deliveries.put(key, new NotificationDelivery(
                        row.eventId(), row.deviceId(), NotificationDeliveryState.SENT,
                        row.reason(), row.createdAt(), at, row.ackedAt()));
            }
        }
    }

    @Override
    public synchronized void markAcked(String deviceId, List<String> eventIds, Instant at) {
        for (String eventId : eventIds) {
            DeliveryKey key = new DeliveryKey(eventId, deviceId);
            NotificationDelivery row = deliveries.get(key);
            if (row != null && (row.state() == NotificationDeliveryState.PENDING
                    || row.state() == NotificationDeliveryState.SENT)) {
                deliveries.put(key, new NotificationDelivery(
                        row.eventId(), row.deviceId(), NotificationDeliveryState.ACKED,
                        row.reason(), row.createdAt(), row.sentAt(), at));
            }
        }
    }

    @Override
    public synchronized void markSkipped(
            String eventId, String deviceId, String reason, Instant at) {
        DeliveryKey key = new DeliveryKey(eventId, deviceId);
        NotificationDelivery row = deliveries.get(key);
        if (row != null && row.state() == NotificationDeliveryState.PENDING) {
            deliveries.put(key, new NotificationDelivery(
                    row.eventId(), row.deviceId(), NotificationDeliveryState.SKIPPED,
                    reason, row.createdAt(), row.sentAt(), row.ackedAt()));
        }
    }

    @Override
    public synchronized void prune(Instant eventBefore, Instant pairingBefore) {
        List<String> expiredEvents = new ArrayList<>();
        events.forEach((id, event) -> {
            if (event.createdAt().isBefore(eventBefore)) {
                expiredEvents.add(id);
            }
        });
        for (String eventId : expiredEvents) {
            events.remove(eventId);
            deliveries.keySet().removeIf(key -> key.eventId().equals(eventId));
        }
        pairings.values().removeIf(pairing -> pairing.expiresAt().isBefore(pairingBefore));
    }
}
