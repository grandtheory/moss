package io.github.grandtheory.moss.domain;

/** 设置页展示的设备状态；由 NotificationService 按连接与权限派生。 */
public enum NotificationDeviceStatus {
    CONNECTED,
    RECONNECTING,
    OFFLINE,
    PERMISSION_DENIED
}
