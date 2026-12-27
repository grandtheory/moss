package io.github.grandtheory.moss.application.port;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.NotificationMessage;
import io.github.grandtheory.moss.domain.NotificationDelivery;
import io.github.grandtheory.moss.domain.NotificationDevice;
import io.github.grandtheory.moss.domain.NotificationEvent;
import io.github.grandtheory.moss.domain.NotificationPairing;

/** 设备配对、设备、通知事件与投递状态的持久化端口。 */
public interface NotificationStore {

    /** 写入配对；已 PAIRED 的记录不会被迟到的旧状态覆盖。 */
    void savePairing(NotificationPairing pairing);

    Optional<NotificationPairing> findPairing(String pairingId);

    Optional<NotificationPairing> findPairingByCodeHash(String codeHash);

    void saveDevice(NotificationDevice device);

    Optional<NotificationDevice> findDevice(String deviceId);

    Optional<NotificationDevice> findDeviceByTokenHash(String tokenHash);

    List<NotificationDevice> listDevices(String tenantId, String principalId);

    boolean deleteDevice(String tenantId, String principalId, String deviceId);

    enum PairOutcome { PAIRED, NOT_PENDING, EXPIRED }

    /**
     * 原子消费配对码并创建设备：只有 PENDING/DENIED 且未过期的配对才能成功；
     * 成功时写设备并标记 PAIRED。并发请求只能有一个成功。
     */
    PairOutcome pairDevice(NotificationDevice device, NotificationPairing pairing, Instant now);

    /** 该 Principal 最近创建的一条配对记录（用于恢复未授权/过期状态）。 */
    Optional<NotificationPairing> findLatestPairing(String tenantId, String principalId);

    /** 原子写入事件与投递行；sourceKey 重复时不插入并返回 false。 */
    boolean createEvent(NotificationEvent event, List<NotificationDelivery> deliveries);

    /** 设备未 ACK 且在 createdAfter 之后的事件，按创建顺序返回。 */
    List<NotificationMessage> pendingForDevice(String deviceId, Instant createdAfter);

    void markSent(String deviceId, List<String> eventIds, Instant at);

    void markAcked(String deviceId, List<String> eventIds, Instant at);

    void markSkipped(String eventId, String deviceId, String reason, Instant at);

    void prune(Instant eventBefore, Instant pairingBefore);
}
