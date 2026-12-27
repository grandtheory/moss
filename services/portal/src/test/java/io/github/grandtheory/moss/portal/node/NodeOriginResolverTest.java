package io.github.grandtheory.moss.portal.node;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.portal.config.MossPortalProperties;

class NodeOriginResolverTest {

    private static MossPortalProperties props(String template) {
        return new MossPortalProperties(
                "t_default", "Default", null, "moss", "moss",
                "https://moss.example.com", Duration.ofDays(7),
                null, null, null, null,
                new MossPortalProperties.Android(null, List.of()), null,
                new MossPortalProperties.Nodes(template, 1_048_576, 67_108_864L));
    }

    @Test
    void resolvesNodeSubdomainAndBuildsOrigin() {
        NodeOriginResolver resolver = new NodeOriginResolver(
                props("https://node-{nodeKey}.{baseHost}"));
        assertThat(resolver.originFor("nd-abcdef123456"))
                .isEqualTo("https://node-nd-abcdef123456.moss.example.com");
        NodeOriginResolver.Origin origin =
                resolver.resolveHost("node-nd-abcdef123456.moss.example.com");
        assertThat(origin.nodeOrigin()).isTrue();
        assertThat(origin.nodeIdOrNull()).isEqualTo("nd-abcdef123456");
        assertThat(resolver.resolveHost("moss.example.com").nodeOrigin()).isFalse();
        assertThat(resolver.resolveHost("evil.example.com").nodeOrigin()).isFalse();
    }

    @Test
    void supportsSharedLocalOriginWithoutNodeKey() {
        MossPortalProperties properties = new MossPortalProperties(
                "t_default", "Default", null, "moss", "moss",
                "http://localhost:8080", Duration.ofDays(7),
                null, null, null, null,
                new MossPortalProperties.Android(null, List.of()), null,
                new MossPortalProperties.Nodes("http://127.0.0.1:18081", 1_048_576, 67_108_864L));
        NodeOriginResolver resolver = new NodeOriginResolver(properties);
        NodeOriginResolver.Origin origin = resolver.resolveHost("127.0.0.1:18081");
        assertThat(origin.nodeOrigin()).isTrue();
        assertThat(origin.nodeIdOrNull()).isNull();
        assertThat(resolver.originFor("nd-1")).isEqualTo("http://127.0.0.1:18081");
        assertThat(resolver.resolveHost("localhost:8080").nodeOrigin()).isFalse();
    }
}
