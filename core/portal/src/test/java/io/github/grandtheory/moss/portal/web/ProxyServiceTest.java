package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.host.DshCookieJar;
import io.github.grandtheory.moss.portal.host.ProxyTarget;

/** T6：/workbench 前缀剥离、服务端 Cookie、重定向重写、SSE、401 重新 exchange。 */
class ProxyServiceTest {

    private HttpServer server;
    private final AtomicInteger exchanges = new AtomicInteger();
    private final AtomicInteger accepted = new AtomicInteger(1);
    private ProxyService proxy;
    private int port;

    @BeforeEach
    void startFakeHost() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", this::handle);
        server.start();
        proxy = new ProxyService(null, properties());
    }

    @AfterEach
    void stopFakeHost() {
        server.stop(0);
    }

    @Test
    void stripsThePrefixAndInjectsOnlyTheServerCookie() throws Exception {
        MockHttpServletRequest request = request("GET", "/workbench/api/echo");
        request.addHeader("Cookie", "MOSS_SESSION=browser-secret");
        MockHttpServletResponse response = new MockHttpServletResponse();

        proxy.forwardTo(target(), request, response);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Set-Cookie")).isNull();
        String body = response.getContentAsString();
        assertThat(body).contains("\"path\":\"/api/echo\"");
        assertThat(body).contains("\"host\":\"127.0.0.1:" + port + "\"");
        assertThat(body).contains("dsh_auth=v1");
        assertThat(body).doesNotContain("MOSS_SESSION");
    }

    @Test
    void neverForwardsUpstreamSetCookie() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        proxy.forwardTo(target(), request("GET", "/workbench/set-cookie"), response);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Set-Cookie")).isNull();
        assertThat(response.getContentAsString()).isEqualTo("ok");
    }

    @Test
    void rewritesTheUpstreamOriginInLocation() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        proxy.forwardTo(target(), request("GET", "/workbench/redirect"), response);

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getHeaders("Location"))
                .containsExactly("https://moss.example/target");
    }

    @Test
    void stripsUpstreamServerFingerprints() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        proxy.forwardTo(target(), request("GET", "/workbench/server"), response);

        assertThat(response.getHeader("Server")).isNull();
        assertThat(response.getHeader("X-Powered-By")).isNull();
        assertThat(response.getContentAsString()).isEqualTo("ok");
    }

    @Test
    void streamsServerSentEventsWithoutBufferingHeaders() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        proxy.forwardTo(target(), request("GET", "/workbench/sse"), response);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).isEqualTo("text/event-stream");
        assertThat(response.getHeader("X-Accel-Buffering")).isEqualTo("no");
        assertThat(response.getContentAsString()).isEqualTo("data: one\n\ndata: two\n\n");
    }

    @Test
    void reExchangesTheCookieOnceAfterUpstream401() throws Exception {
        ProxyTarget target = target();
        accepted.set(2);

        MockHttpServletResponse response = new MockHttpServletResponse();
        proxy.forwardTo(target, request("GET", "/workbench/api/echo"), response);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).contains("dsh_auth=v2");
        assertThat(exchanges).hasValue(2);
    }

    @Test
    void givesUpAfterTheSecond401() {
        ProxyTarget target = target();
        accepted.set(99);

        assertThatThrownBy(() -> proxy.forwardTo(
                target, request("GET", "/workbench/api/echo"), new MockHttpServletResponse()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DSH upstream rejected");
    }

    @Test
    void forwardsPostBodies() throws Exception {
        MockHttpServletRequest request = request("POST", "/workbench/api/echo");
        request.setContent("hello body".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();

        proxy.forwardTo(target(), request, response);

        assertThat(response.getContentAsString()).contains("\"body\":\"hello body\"");
    }

    private ProxyTarget target() {
        return new ProxyTarget() {
            private final DshCookieJar jar = DshCookieJar.forLaunchUrl(
                    "http://127.0.0.1:" + port + "/?token=secret");

            @Override
            public String baseUrl() {
                return "http://127.0.0.1:" + port;
            }

            @Override
            public DshCookieJar cookies() {
                return jar;
            }
        };
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            switch (path) {
                case "/" -> {
                    int value = exchanges.incrementAndGet();
                    exchange.getResponseHeaders().add(
                            "Set-Cookie", "dsh_auth=v" + value + "; Path=/; HttpOnly");
                    exchange.sendResponseHeaders(303, -1);
                }
                case "/api/echo" -> echo(exchange);
                case "/redirect" -> {
                    exchange.getResponseHeaders().add(
                            "Location", "http://127.0.0.1:" + port + "/target");
                    exchange.sendResponseHeaders(302, -1);
                }
                case "/sse" -> {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write(
                            "data: one\n\n".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    sleep();
                    exchange.getResponseBody().write(
                            "data: two\n\n".getBytes(StandardCharsets.UTF_8));
                }
                case "/set-cookie" -> {
                    exchange.getResponseHeaders().add("Set-Cookie", "leak=1; Path=/");
                    respond(exchange, 200, "ok");
                }
                case "/server" -> {
                    exchange.getResponseHeaders().add("Server", "dsh");
                    exchange.getResponseHeaders().add("X-Powered-By", "node");
                    respond(exchange, 200, "ok");
                }
                default -> respond(exchange, 404, "missing");
            }
        }
    }

    private void echo(HttpExchange exchange) throws IOException {
        String cookie = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookie == null || !cookie.contains("dsh_auth=v" + accepted.get())) {
            respond(exchange, 401, "unauthorized");
            return;
        }
        String body = new String(
                exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String json = "{\"path\":\"" + exchange.getRequestURI().getPath()
                + "\",\"host\":\"" + exchange.getRequestHeaders().getFirst("Host")
                + "\",\"cookie\":\"" + cookie
                + "\",\"body\":\"" + body + "\"}";
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        respond(exchange, 200, json);
    }

    private static void respond(HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void sleep() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static MockHttpServletRequest request(String method, String uri) {
        return new MockHttpServletRequest(method, uri);
    }

    private static MossPortalProperties properties() {
        Path tmp = Path.of("/tmp");
        return new MossPortalProperties(
                "t_default", "Default", "prn_test", "moss", "moss",
                "https://moss.example", Duration.ofDays(7),
                new MossPortalProperties.Host(
                        "moss-web", List.of("dsh"), tmp, tmp, tmp,
                        "127.0.0.1", 0, Duration.ofMinutes(30), Duration.ofMinutes(1),
                        Duration.ofSeconds(240), List.of(), 5, 2),
                new MossPortalProperties.Storage(tmp, "off"),
                new MossPortalProperties.Dsh(
                        null, null, null, null, tmp, null, null, null, List.of()),
                new MossPortalProperties.Db(null, null, null, 10),
                new MossPortalProperties.Android(null, List.of()),
                new MossPortalProperties.ToolGuard(
                        false, false, Duration.ofMinutes(5), null),
                null
            );
    }
}
