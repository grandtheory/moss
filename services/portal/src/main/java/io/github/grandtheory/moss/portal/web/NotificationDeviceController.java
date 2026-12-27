package io.github.grandtheory.moss.portal.web;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import io.github.grandtheory.moss.application.NotificationException;
import io.github.grandtheory.moss.application.NotificationService;
import io.github.grandtheory.moss.domain.NotificationDevice;

/** Android 原生壳使用的设备 API（Bearer token，由控制器解析校验）。 */
@RestController
@RequestMapping("/portal/notifications/device")
public class NotificationDeviceController {

    private static final Logger log =
            LoggerFactory.getLogger(NotificationDeviceController.class);

    private final NotificationService notifications;
    private final PortalNotificationDelivery delivery;

    public NotificationDeviceController(NotificationService notifications,
                                        PortalNotificationDelivery delivery) {
        this.notifications = notifications;
        this.delivery = delivery;
    }

    @PostMapping("/pair")
    public Map<String, Object> pair(@RequestBody(required = false) Map<String, Object> body) {
        NotificationService.PairedDevice paired = notifications.pairDevice(
                text(body, "code"), text(body, "deviceName"));
        return Map.of(
                "deviceId", paired.deviceId(),
                "deviceToken", paired.deviceToken());
    }

    @PostMapping("/pair-denied")
    public Map<String, Object> pairDenied(
            @RequestBody(required = false) Map<String, Object> body) {
        notifications.denyPairing(text(body, "code"), text(body, "reason"));
        return Map.of("denied", true);
    }

    @PostMapping("/status")
    public Map<String, Object> status(
            HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body) {
        NotificationDevice device = requireDevice(request);
        if (body == null || !(body.get("notificationsEnabled") instanceof Boolean enabled)) {
            throw new NotificationException("E_BAD_ARGS", "notificationsEnabled 必须是布尔值");
        }
        notifications.setNotificationsEnabled(device.deviceId(), enabled);
        log.info("moss notifications device status device={} enabled={}",
                device.deviceId(), enabled);
        return Map.of("notificationsEnabled", enabled);
    }

    @PostMapping("/ack")
    public Map<String, Object> ack(
            HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body) {
        NotificationDevice device = requireDevice(request);
        Object raw = body == null ? null : body.get("eventIds");
        if (!(raw instanceof List<?> items) || items.isEmpty()) {
            throw new NotificationException("E_BAD_ARGS", "eventIds 不能为空");
        }
        List<String> eventIds = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof String id) || id.isBlank()) {
                throw new NotificationException("E_BAD_ARGS", "eventId 必须是字符串");
            }
            eventIds.add(id);
        }
        int acked = notifications.markAcked(device.deviceId(), eventIds);
        return Map.of("acked", acked);
    }

    @GetMapping("/stream")
    public SseEmitter stream(HttpServletRequest request, HttpServletResponse response) {
        NotificationDevice device = requireDevice(request);
        if (!"1".equals(request.getHeader("X-Moss-Notifications-Enabled"))) {
            throw new NotificationException(
                    "E_NOTIFICATIONS_DISABLED", "通知未开启");
        }
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        String deviceId = device.deviceId();
        notifications.deviceConnected(deviceId);
        SseEmitter emitter = new SseEmitter(0L);
        delivery.attach(deviceId, emitter,
                () -> notifications.pendingForDevice(deviceId),
                sent -> notifications.markSent(deviceId, sent),
                () -> notifications.deviceDisconnected(deviceId));
        return emitter;
    }

    private NotificationDevice requireDevice(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw new NotificationException("E_DEVICE_UNAUTHORIZED", "缺少设备令牌");
        }
        return notifications.authenticateDevice(header.substring("Bearer ".length()))
                .orElseThrow(() -> new NotificationException(
                        "E_DEVICE_UNAUTHORIZED", "设备令牌无效"));
    }

    private static String text(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        return value instanceof String text ? text : null;
    }
}
