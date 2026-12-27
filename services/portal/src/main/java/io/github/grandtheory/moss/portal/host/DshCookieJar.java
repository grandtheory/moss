package io.github.grandtheory.moss.portal.host;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import io.github.grandtheory.moss.harness.DshWebHost;

/**
 * 服务端的 DSH Cookie jar。
 *
 * <p>BFF 用 Host 的 launch token 换一次 DSH Cookie，之后所有上游请求都注入它；
 * 浏览器永远看不到 launch token 或 DSH Cookie。Cookie 不写日志、不写审计。
 */
public final class DshCookieJar {

    private final String launchUrl;
    private final AtomicReference<String> cookieHeader;

    private DshCookieJar(String launchUrl, String cookieHeader) {
        this.launchUrl = launchUrl;
        this.cookieHeader = new AtomicReference<>(cookieHeader);
    }

    public static DshCookieJar exchange(DshWebHost host) {
        return forLaunchUrl(host.launchUrl());
    }

    /** 直接用 launch URL 建 jar；测试与内部装配用，调用方负责不记录 URL。 */
    public static DshCookieJar forLaunchUrl(String launchUrl) {
        return new DshCookieJar(launchUrl, exchange(launchUrl));
    }

    public String cookieHeader() {
        String current = cookieHeader.get();
        if (current == null) {
            throw new IllegalStateException("DSH Cookie 尚未建立");
        }
        return current;
    }

    /** 上游 401 时重新 exchange 一次；launch token 仍由同一 Host 进程持有。 */
    public synchronized String refresh() {
        String fresh = exchange(launchUrl);
        cookieHeader.set(fresh);
        return fresh;
    }

    private static String exchange(String launchUrl) {
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(launchUrl))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        try {
            HttpResponse<Void> response = client.send(
                    request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() < 200 || response.statusCode() >= 400) {
                throw new IllegalStateException(
                        "DSH launch token exchange failed: HTTP " + response.statusCode());
            }
            List<String> cookies = new ArrayList<>();
            for (String setCookie : response.headers().allValues("set-cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
                if (!pair.isEmpty()) {
                    cookies.add(pair);
                }
            }
            if (cookies.isEmpty()) {
                throw new IllegalStateException("DSH launch token exchange returned no Cookie");
            }
            return String.join("; ", cookies);
        } catch (IOException failure) {
            throw new IllegalStateException(
                    "DSH launch token exchange failed: " + failure.getMessage(), failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("DSH launch token exchange interrupted");
        }
    }
}
