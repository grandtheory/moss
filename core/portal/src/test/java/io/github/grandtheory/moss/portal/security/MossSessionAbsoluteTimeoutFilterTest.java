package io.github.grandtheory.moss.portal.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** T4：7 天绝对超时；HTML 回登录入口，API 401，均清会话。 */
class MossSessionAbsoluteTimeoutFilterTest {

    private final MossSessionAbsoluteTimeoutFilter filter = new MossSessionAbsoluteTimeoutFilter(
            properties(Duration.ofSeconds(1)));

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void invalidatesAnExpiredSessionAndRedirects() throws Exception {
        login();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/workbench");
        AgedSession session = new AgedSession(10_000);
        request.setSession(session);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean();

        filter.doFilter(request, response, (req, res) -> chained.set(true));

        assertThat(chained).isFalse();
        assertThat(session.isInvalid()).isTrue();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl())
                .isEqualTo("/oauth2/authorization/grandtheory");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isEqualTo("/");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isEqualTo(Boolean.TRUE);
    }

    @Test
    void returns401JsonForApiRequests() throws Exception {
        login();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/workbench/api/echo");
        request.setSession(new AgedSession(10_000));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
        });

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("session_expired");
    }

    @Test
    void letsAFreshSessionThrough() throws Exception {
        login();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/workbench");
        request.setSession(new AgedSession(100));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean();

        filter.doFilter(request, response, (req, res) -> chained.set(true));

        assertThat(chained).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void ignoresAnonymousRequests() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/403");
        request.setSession(new AgedSession(10_000));
        AtomicBoolean chained = new AtomicBoolean();

        filter.doFilter(request, new MockHttpServletResponse(),
                (req, res) -> chained.set(true));

        assertThat(chained).isTrue();
    }

    private static void login() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("someone", "n/a", List.of()));
    }

    private static MossPortalProperties properties(Duration absolute) {
        Path tmp = Path.of("/tmp");
        return new MossPortalProperties(
                "t_default", "Default", "prn_test", "moss", "moss",
                "http://localhost:8080", absolute,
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

    /** MockHttpSession 的创建时间不可写，用子类把时钟拨到过去。 */
    private static final class AgedSession extends MockHttpSession {

        private final long createdAt;

        private AgedSession(long ageMillis) {
            this.createdAt = System.currentTimeMillis() - ageMillis;
        }

        @Override
        public long getCreationTime() {
            return createdAt;
        }
    }
}
