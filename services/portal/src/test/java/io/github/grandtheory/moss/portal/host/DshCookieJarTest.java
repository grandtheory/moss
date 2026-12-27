package io.github.grandtheory.moss.portal.host;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;

class DshCookieJarTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void exchangesTheLaunchTokenForEveryCookiePair() throws IOException {
        server = server(exchange -> {
            exchange.getResponseHeaders().add(
                    "Set-Cookie", "dsh_session=abc; Path=/; HttpOnly");
            exchange.getResponseHeaders().add(
                    "Set-Cookie", "dsh_scope=global; Path=/");
            respond(exchange, 200);
        });

        DshCookieJar jar = DshCookieJar.forLaunchUrl(launchUrl());

        assertThat(jar.cookieHeader())
                .isEqualTo("dsh_session=abc; dsh_scope=global");
    }

    @Test
    void refreshReplacesTheCookie() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        server = server(exchange -> {
            int hit = hits.incrementAndGet();
            exchange.getResponseHeaders().add(
                    "Set-Cookie", "dsh_session=value-" + hit + "; Path=/");
            respond(exchange, 200);
        });

        DshCookieJar jar = DshCookieJar.forLaunchUrl(launchUrl());
        assertThat(jar.cookieHeader()).isEqualTo("dsh_session=value-1");

        assertThat(jar.refresh()).isEqualTo("dsh_session=value-2");
        assertThat(jar.cookieHeader()).isEqualTo("dsh_session=value-2");
        assertThat(hits).hasValue(2);
    }

    @Test
    void exchangesWithPlainHttp11WithoutAnH2cUpgrade() throws IOException {
        AtomicReference<Headers> seen = new AtomicReference<>();
        server = server(exchange -> {
            seen.set(exchange.getRequestHeaders());
            exchange.getResponseHeaders().add("Set-Cookie", "dsh_session=abc");
            respond(exchange, 200);
        });

        DshCookieJar.forLaunchUrl(launchUrl());

        assertThat(seen.get().getFirst("Upgrade")).isNull();
        assertThat(String.join(",", seen.get().getOrDefault("Connection", List.of())))
                .doesNotContainIgnoringCase("upgrade");
    }

    @Test
    void rejectsARejectedLaunchToken() throws IOException {
        server = server(exchange -> respond(exchange, 401));

        assertThatThrownBy(() -> DshCookieJar.forLaunchUrl(launchUrl()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTP 401");
    }

    @Test
    void rejectsAnExchangeWithoutACookie() throws IOException {
        server = server(exchange -> respond(exchange, 200));

        assertThatThrownBy(() -> DshCookieJar.forLaunchUrl(launchUrl()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no Cookie");
    }

    private String launchUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/?token=secret";
    }

    private static HttpServer server(Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                handler.handle(exchange);
            }
        });
        server.start();
        return server;
    }

    private static void respond(
            com.sun.net.httpserver.HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    @FunctionalInterface
    private interface Handler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException;
    }
}
