package io.github.grandtheory.moss.domain;

/** 每台设备的投递状态；PENDING/SENT 参与补发，ACKED/SKIPPED 不再发送。 */
public enum NotificationDeliveryState {
    PENDING,
    SENT,
    ACKED,
    SKIPPED
}
