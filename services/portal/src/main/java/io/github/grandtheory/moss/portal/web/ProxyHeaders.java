package io.github.grandtheory.moss.portal.web;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 反代的头过滤：只转发端到端需要的头，DSH Cookie/Host 不来自浏览器。 */
public final class ProxyHeaders {

    private static final Set<String> REQUEST_ALLOWED = Set.of(
            "accept", "accept-language", "content-type", "range",
            "if-none-match", "if-modified-since", "cache-control", "user-agent");

    private static final Set<String> RESPONSE_SKIP = Set.of(
            "set-cookie", "location", "server", "x-powered-by",
            "connection", "transfer-encoding", "content-length",
            "keep-alive", "proxy-authenticate", "proxy-authorization", "te",
            "trailer", "upgrade", "sec-websocket-accept", "sec-websocket-extensions",
            "sec-websocket-key", "sec-websocket-protocol", "sec-websocket-version");

    private ProxyHeaders() {
    }

    public static void copyRequest(HttpServletRequest request, HttpRequest.Builder builder) {
        for (String name : Collections.list(request.getHeaderNames())) {
            if (REQUEST_ALLOWED.contains(name.toLowerCase(Locale.ROOT))) {
                builder.header(name, request.getHeader(name));
            }
        }
    }

    public static void copyResponse(
            HttpResponse<?> upstream, HttpServletResponse response) {
        upstream.headers().map().forEach((name, values) -> {
            if (RESPONSE_SKIP.contains(name.toLowerCase(Locale.ROOT))) {
                return;
            }
            for (String value : values) {
                response.addHeader(name, value);
            }
        });
    }

    public static String rewriteLocation(
            String location, String upstreamBase, String publicBase) {
        if (location == null || location.isBlank()) {
            return location;
        }
        String publicRoot = publicBase.endsWith("/")
                ? publicBase.substring(0, publicBase.length() - 1) : publicBase;
        if (location.startsWith(upstreamBase)) {
            return publicRoot + location.substring(upstreamBase.length());
        }
        if (location.startsWith("/")) {
            return publicRoot + location;
        }
        return location;
    }
}
