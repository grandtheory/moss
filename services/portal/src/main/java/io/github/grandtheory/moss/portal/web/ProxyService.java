package io.github.grandtheory.moss.portal.web;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Service;

import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.host.HostManager;
import io.github.grandtheory.moss.portal.host.ProxyTarget;

/** `/workbench/**` → Host `/...`；流式复制，DSH Cookie 只在这里注入。 */
@Service
public class ProxyService {

    static final String PREFIX = "/workbench";
    private static final int BUFFER = 8192;

    private final HostManager hosts;
    private final MossPortalProperties properties;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    public ProxyService(HostManager hosts, MossPortalProperties properties) {
        this.hosts = hosts;
        this.properties = properties;
    }

    public void forward(
            String principalId, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        forwardTo(hosts.requireReady(principalId), request, response);
        hosts.touch(principalId);
    }

    void forwardTo(
            ProxyTarget host, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        String path = upstreamPath(request);
        String query = request.getQueryString();
        URI uri = URI.create(host.baseUrl() + path
                + (query == null || query.isBlank() ? "" : "?" + query));
        HttpResponse<InputStream> upstream = send(host, request, uri);
        if (upstream.statusCode() == 401 && noBody(request.getMethod())) {
            upstream.body().close();
            host.cookies().refresh();
            upstream = send(host, request, uri);
        }
        if (upstream.statusCode() == 401) {
            upstream.body().close();
            if (!noBody(request.getMethod())) {
                // body 已消费，不能重放；至少换新 Cookie，让后续请求恢复。
                try {
                    host.cookies().refresh();
                } catch (RuntimeException ignored) {
                    // 刷新失败就按 401 处理，下一次请求再试。
                }
            }
            throw new IllegalStateException("DSH upstream rejected the server Cookie");
        }

        response.setStatus(upstream.statusCode());
        ProxyHeaders.copyResponse(upstream, response);
        String publicBase = properties.baseUrl();
        String location = upstream.headers().firstValue("location").orElse(null);
        if (location != null) {
            response.setHeader(
                    "Location",
                    ProxyHeaders.rewriteLocation(location, host.baseUrl(), publicBase));
        }
        String contentType = upstream.headers().firstValue("content-type").orElse(null);
        if (contentType != null && contentType.startsWith("text/event-stream")) {
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Accel-Buffering", "no");
        }

        if (!"HEAD".equalsIgnoreCase(request.getMethod())) {
            try (InputStream body = upstream.body();
                 OutputStream out = response.getOutputStream()) {
                byte[] buffer = new byte[BUFFER];
                int read;
                while ((read = body.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            }
        } else {
            upstream.body().close();
        }
    }

    private HttpResponse<InputStream> send(
            ProxyTarget host, HttpServletRequest request, URI uri) throws IOException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(30));
        ProxyHeaders.copyRequest(request, builder);
        builder.header("Cookie", host.cookies().cookieHeader());
        builder.header("Origin", host.baseUrl());
        builder.header("X-Forwarded-Host", authority(properties.baseUrl()));
        builder.header("X-Forwarded-Proto", URI.create(properties.baseUrl()).getScheme());
        builder.header("X-Forwarded-For", request.getRemoteAddr());
        HttpRequest.BodyPublisher body = noBody(request.getMethod())
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofInputStream(() -> {
                    try {
                        return request.getInputStream();
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                });
        builder.method(request.getMethod().toUpperCase(Locale.ROOT), body);
        try {
            return client.send(
                    builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("proxy interrupted", interrupted);
        }
    }

    private static boolean noBody(String method) {
        return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
    }

    private static String authority(String baseUrl) {
        URI uri = URI.create(baseUrl);
        return uri.getPort() == -1 ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
    }

    static String upstreamPath(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String rest = path.length() <= PREFIX.length() ? "/" : path.substring(PREFIX.length());
        return rest.isEmpty() ? "/" : rest;
    }
}
