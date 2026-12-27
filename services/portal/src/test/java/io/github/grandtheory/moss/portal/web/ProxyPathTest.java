package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ProxyPathTest {

    @Test
    void stripsTheWorkbenchPrefix() {
        assertThat(path("/workbench/")).isEqualTo("/");
        assertThat(path("/workbench/assets/workbench.js")).isEqualTo("/assets/workbench.js");
        assertThat(path("/workbench/api/remote.mux")).isEqualTo("/api/remote.mux");
    }

    @Test
    void rewritesOnlyTheUpstreamOrigin() {
        assertThat(ProxyHeaders.rewriteLocation(
                "http://127.0.0.1:3000/foo", "http://127.0.0.1:3000", "https://moss.example"))
                .isEqualTo("https://moss.example/foo");
        assertThat(ProxyHeaders.rewriteLocation(
                "/foo", "http://127.0.0.1:3000", "https://moss.example"))
                .isEqualTo("https://moss.example/foo");
        assertThat(ProxyHeaders.rewriteLocation(
                "https://id.example/oauth", "http://127.0.0.1:3000", "https://moss.example"))
                .isEqualTo("https://id.example/oauth");
    }

    private static String path(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        return ProxyService.upstreamPath(request);
    }
}
