package io.github.grandtheory.moss.portal.web;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.grandtheory.moss.application.NotificationException;
import io.github.grandtheory.moss.application.NotificationService;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

/** 浏览器设置页使用的通知 API（Moss 会话 cookie 鉴权 + 同源 Origin）。 */
@RestController
@RequestMapping("/portal/notifications/api")
public class NotificationApiController {

    private static final Logger log = LoggerFactory.getLogger(NotificationApiController.class);

    private final NotificationService notifications;
    private final PortalNotificationDelivery delivery;
    private final SessionService sessions;
    private final MossPortalProperties properties;

    public NotificationApiController(NotificationService notifications,
                                     PortalNotificationDelivery delivery,
                                     SessionService sessions,
                                     MossPortalProperties properties) {
        this.notifications = notifications;
        this.delivery = delivery;
        this.sessions = sessions;
        this.properties = properties;
    }

    @GetMapping("/state")
    public Map<String, Object> state(
            @AuthenticationPrincipal MossOidcUser user,
            @CookieValue(value = NotificationHttp.DEVICE_COOKIE, required = false)
            String localDeviceId) {
        Principal principal = principal(user);
        String pkg = properties.android().packageName();
        boolean supported = pkg != null && !pkg.isBlank();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("supported", supported);
        response.put("localDevice",
                notifications.localDevice(principal, localDeviceId).orElse(null));
        response.put("devices", notifications.listDevices(principal));
        Map<String, Object> actions = new LinkedHashMap<>();
        if (supported) {
            actions.put("requestPermission",
                    NotificationHttp.intentUri(properties, "permission", null));
            actions.put("openSystemSettings",
                    NotificationHttp.intentUri(properties, "settings", null));
            actions.put("resumeService",
                    NotificationHttp.intentUri(properties, "resume", null));
        }
        response.put("actions", actions);
        return response;
    }

    @GetMapping("/devices")
    public Map<String, Object> devices(@AuthenticationPrincipal MossOidcUser user) {
        return Map.of("devices", notifications.listDevices(principal(user)));
    }

    @PostMapping("/pairings")
    public Map<String, Object> startPairing(
            @AuthenticationPrincipal MossOidcUser user,
            HttpServletRequest request) {
        NotificationHttp.packageName(properties);
        NotificationHttp.requireOrigin(request, properties);
        NotificationService.PairingStart pairing =
                notifications.startPairing(principal(user));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("pairingId", pairing.pairingId());
        response.put("code", pairing.code());
        response.put("expiresAt", pairing.expiresAt());
        response.put("intentUri", NotificationHttp.intentUri(
                properties, "pair", "code=" + NotificationHttp.encode(pairing.code())));
        return response;
    }

    @GetMapping("/pairings/{pairingId}")
    public ResponseEntity<NotificationService.PairingView> pairingStatus(
            @AuthenticationPrincipal MossOidcUser user,
            @PathVariable String pairingId,
            @RequestHeader(value = "X-Moss-Pairing-Code", required = false)
            String pairingCode) {
        NotificationHttp.packageName(properties);
        Principal principal = principal(user);
        if (!notifications.verifyPairingClaim(principal, pairingId, pairingCode)) {
            throw new NotificationException("E_FORBIDDEN", "无权访问该配对");
        }
        NotificationService.PairingView view =
                notifications.pairingStatus(principal, pairingId);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        if (view.deviceId() != null && view.device() != null) {
            builder.header(HttpHeaders.SET_COOKIE,
                    NotificationHttp.deviceCookie(properties, view.deviceId()));
        }
        return builder.body(view);
    }

    @DeleteMapping("/devices/{deviceId}")
    public ResponseEntity<Map<String, Object>> unbind(
            @AuthenticationPrincipal MossOidcUser user,
            @PathVariable String deviceId,
            @CookieValue(value = NotificationHttp.DEVICE_COOKIE, required = false)
            String localDeviceId,
            HttpServletRequest request) {
        NotificationHttp.requireOrigin(request, properties);
        Principal principal = principal(user);
        notifications.findOwnedDevice(principal, deviceId)
                .orElseThrow(() -> new NotificationException(
                        "E_DEVICE_NOT_FOUND", "设备不存在"));
        notifications.unbind(principal, deviceId);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        if (deviceId.equals(localDeviceId)) {
            builder.header(HttpHeaders.SET_COOKIE,
                    NotificationHttp.clearDeviceCookie(properties));
        }
        return builder.body(Map.of("unbound", true));
    }

    @PostMapping("/devices/{deviceId}/test")
    public ResponseEntity<Map<String, Object>> test(
            @AuthenticationPrincipal MossOidcUser user,
            @PathVariable String deviceId,
            HttpServletRequest request) {
        NotificationHttp.requireOrigin(request, properties);
        Principal principal = principal(user);
        String mainSessionId = sessions.findMain(
                        principal.tenantId(), principal.principalId())
                .map(session -> session.sessionId())
                .orElse(null);
        notifications.sendTest(principal, deviceId, mainSessionId);
        log.info("moss notifications test requested device={}", deviceId);
        return ResponseEntity.status(202).body(Map.of("accepted", true));
    }

    @PostMapping("/presence")
    public ResponseEntity<Void> presence(
            @AuthenticationPrincipal MossOidcUser user,
            @CookieValue(value = NotificationHttp.DEVICE_COOKIE, required = false)
            String localDeviceId,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        NotificationHttp.requireOrigin(request, properties);
        if (body == null || !(body.get("visible") instanceof Boolean visible)) {
            throw new NotificationException("E_BAD_ARGS", "visible 必须是布尔值");
        }
        Principal principal = principal(user);
        Optional<String> deviceId = notifications.findOwnedDevice(
                        principal, localDeviceId)
                .map(device -> device.deviceId());
        if (deviceId.isPresent()) {
            delivery.markWebPresent(deviceId.get(), visible);
        }
        return ResponseEntity.noContent().build();
    }

    private static Principal principal(MossOidcUser user) {
        if (user == null) {
            throw new NotificationException("E_FORBIDDEN", "未登录");
        }
        return user.identity().principal();
    }
}
