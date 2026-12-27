package io.github.grandtheory.moss.portal.web;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseCookie;

import io.github.grandtheory.moss.application.NotificationException;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** 通知 Web API 共用的同源校验、代理 cookie 与 intent URI 生成。 */
public final class NotificationHttp {

    public static final String DEVICE_COOKIE = "MOSS_NOTIFY_DEVICE";
    private static final String COOKIE_PATH = "/";

    private NotificationHttp() {
    }

    static void requireOrigin(HttpServletRequest request, MossPortalProperties properties) {
        String method = request.getMethod().toUpperCase(Locale.ROOT);
        if ("GET".equals(method) || "HEAD".equals(method)) {
            return;
        }
        String origin = request.getHeader("Origin");
        String base = properties.baseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (origin == null || !origin.equals(base)) {
            throw new NotificationException("E_ORIGIN_DENIED", "跨源请求被拒绝");
        }
    }

    public static String deviceCookie(MossPortalProperties properties, String deviceId) {
        return ResponseCookie.from(DEVICE_COOKIE, deviceId)
                .httpOnly(true)
                .secure(properties.baseUrl().startsWith("https://"))
                .sameSite("Lax")
                .path(COOKIE_PATH)
                .maxAge(Duration.ofDays(365))
                .build().toString();
    }

    public static String clearDeviceCookie(MossPortalProperties properties) {
        return ResponseCookie.from(DEVICE_COOKIE, "")
                .httpOnly(true)
                .secure(properties.baseUrl().startsWith("https://"))
                .sameSite("Lax")
                .path(COOKIE_PATH)
                .maxAge(Duration.ZERO)
                .build().toString();
    }

    static String intentUri(MossPortalProperties properties, String action, String query) {
        String pkg = properties.android().packageName();
        String encodedPkg = URLEncoder.encode(pkg, StandardCharsets.UTF_8);
        String path = query == null ? action : action + "?" + query;
        return "intent://notifications/" + path
                + "#Intent;scheme=mossnotify;package=" + encodedPkg + ";end";
    }

    public static String cookie(HttpServletRequest request, String name) {
        if (request.getCookies() == null) {
            return null;
        }
        for (var cookie : request.getCookies()) {
            if (name.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    public static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static String packageName(MossPortalProperties properties) {
        String pkg = properties.android().packageName();
        if (pkg == null || pkg.isBlank()) {
            throw new NotificationException("E_NOTIFICATIONS_UNSUPPORTED",
                    "当前环境未配置 Android App 包名");
        }
        return pkg;
    }
}
