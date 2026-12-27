package io.github.grandtheory.moss.domain;

/** 设备配对状态；DENIED 仍可在过期前重试，PAIRED 为单次消耗。 */
public enum NotificationPairingStatus {
    PENDING,
    PAIRED,
    DENIED,
    EXPIRED
}
