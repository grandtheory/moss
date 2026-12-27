package io.github.grandtheory.moss.application.port;

import io.github.grandtheory.moss.application.NotificationMessage;

/** 通知投递与在线/前台状态端口；Portal 实现 SSE 连接，CLI/Harness 默认 NOOP。 */
public interface NotificationDeliveryPort {

    /** 向设备在线连接发送一条通知；离线/发送失败返回 false，由 PENDING 队列补发。 */
    boolean deliver(String deviceId, NotificationMessage message);

    /** 设备是否有活跃的认证长连接。 */
    boolean isConnected(String deviceId);

    /** 设备对应的 standalone 页面是否在前台（用于抑制完成通知）。 */
    boolean isWebForeground(String deviceId);

    /** 强制关闭设备的在线连接（解绑、权限关闭、退出登录）。 */
    void close(String deviceId);

    NotificationDeliveryPort NOOP = new NotificationDeliveryPort() {
        @Override
        public boolean deliver(String deviceId, NotificationMessage message) {
            return false;
        }

        @Override
        public boolean isConnected(String deviceId) {
            return false;
        }

        @Override
        public boolean isWebForeground(String deviceId) {
            return false;
        }

        @Override
        public void close(String deviceId) {
        }
    };
}
