package io.github.grandtheory.moss.portal.localagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.portal.config.LocalAgentProperties;

class LocalAgentPropertiesTest {

    private static LocalAgentProperties.Lattice lattice(String http, String gateway,
                                                        String caller, String admin) {
        return new LocalAgentProperties.Lattice(http, gateway, caller, admin);
    }

    private static LocalAgentProperties props(boolean enabled, LocalAgentProperties.Lattice lattice,
                                              Duration connect) {
        return new LocalAgentProperties(enabled, lattice, connect, Duration.ofSeconds(10),
                Duration.ofMinutes(15), Duration.ofSeconds(30),
                new LocalAgentProperties.Stream(
                        Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofMinutes(30)));
    }

    @Test
    void defaultConfigurationIsDisabled() {
        LocalAgentProperties props = props(false,
                lattice("", "", "", ""), Duration.ofSeconds(5));
        assertThat(props.usable()).isFalse();
        assertThat(props.disabledReason()).isEqualTo("disabled");
    }

    @Test
    void enabledRequiresAllCredentialsAndValidUrls() {
        LocalAgentProperties valid = props(true, lattice(
                "https://lattice.example", "wss://lattice.example/ws/agent-gateway",
                "caller", "admin"), Duration.ofSeconds(5));
        assertThat(valid.usable()).isTrue();

        assertThat(props(true, lattice("", "wss://x/ws", "c", "a"), Duration.ofSeconds(5))
                .disabledReason()).isEqualTo("missing http url");
        assertThat(props(true, lattice("https://x", "", "c", "a"), Duration.ofSeconds(5))
                .disabledReason()).isEqualTo("missing gateway url");
        assertThat(props(true, lattice("https://x", "wss://x/ws", "", "a"), Duration.ofSeconds(5))
                .disabledReason()).isEqualTo("missing caller token");
        assertThat(props(true, lattice("https://x", "wss://x/ws", "c", ""), Duration.ofSeconds(5))
                .disabledReason()).isEqualTo("missing admin token");
        assertThat(props(true, lattice("http://lattice.example", "wss://x/ws", "c", "a"),
                Duration.ofSeconds(5)).disabledReason())
                .isEqualTo("non-loopback http url must use https");
        assertThat(props(true, lattice("https://x", "ws://lattice.example/ws", "c", "a"),
                Duration.ofSeconds(5)).disabledReason())
                .isEqualTo("non-loopback gateway url must use wss");
        assertThat(props(true, lattice("https://x", "wss://x/ws", "c", "a"),
                Duration.ZERO).disabledReason()).isEqualTo("non-positive timeout");
    }

    @Test
    void loopbackHttpAndWsAreAllowedForDevelopment() {
        LocalAgentProperties local = props(true, lattice(
                "http://127.0.0.1:1234", "ws://localhost:1235/ws/agent-gateway",
                "c", "a"), Duration.ofSeconds(5));
        assertThat(local.usable()).isTrue();
        assertThat(props(true, lattice(
                "http://127.0.0.53:1234", "ws://[::1]:1235/ws/agent-gateway",
                "c", "a"), Duration.ofSeconds(5)).usable()).isTrue();
    }

    @Test
    void lookalikeLoopbackHostnamesAreNotTreatedAsLoopback() {
        assertThat(props(true, lattice(
                "http://127.evil.example:1234", "wss://x/ws", "c", "a"),
                Duration.ofSeconds(5)).disabledReason())
                .isEqualTo("non-loopback http url must use https");
        assertThat(props(true, lattice(
                "https://x", "ws://127.evil.example:1235/ws", "c", "a"),
                Duration.ofSeconds(5)).disabledReason())
                .isEqualTo("non-loopback gateway url must use wss");
    }

    @Test
    void invalidTimeoutConfigurationFailsClosedWithoutThrowingOnClientConstruction() {
        LocalAgentProperties badConnect = props(true, lattice(
                "https://lattice.example", "wss://lattice.example/ws", "c", "a"), Duration.ZERO);
        assertThat(badConnect.usable()).isFalse();
        assertThat(badConnect.disabledReason()).isEqualTo("non-positive timeout");
        // 构造本地 Agent 外部客户端不得因非法时长让 Portal 启动失败。
        LocalAgentAdminClient admin = new LocalAgentAdminClient(badConnect);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> admin.registerMainAgent("main@p_alice",
                                new MainAgentProfileFactory().profile("p_alice")))
                .isInstanceOf(LocalAgentException.class)
                .extracting("code")
                .isEqualTo(LocalAgentErrorCode.DISABLED);

        LocalAgentProperties disabledBad = new LocalAgentProperties(false,
                lattice("", "", "", ""), Duration.ZERO, Duration.ofSeconds(10),
                Duration.ofMinutes(15), Duration.ofSeconds(30),
                new LocalAgentProperties.Stream(
                        Duration.ZERO, Duration.ofSeconds(15), Duration.ZERO));
        new LocalAgentAdminClient(disabledBad);
        new SdkLocalAgentCaller(disabledBad);
        new SdkMainAgentNodeFactory(disabledBad);
    }

    @Test
    void toStringRedactsSecrets() {
        LocalAgentProperties props = props(true, lattice(
                "https://lattice.example", "wss://lattice.example/ws",
                "caller-secret", "admin-secret"), Duration.ofSeconds(5));
        assertThat(props.toString())
                .contains("callerToken=***")
                .contains("adminToken=***")
                .doesNotContain("caller-secret")
                .doesNotContain("admin-secret");
    }

    @Test
    void httpUrlWithPathPrefixIsRejected() {
        io.github.grandtheory.moss.portal.config.LocalAgentProperties p =
                new io.github.grandtheory.moss.portal.config.LocalAgentProperties(
                        true,
                        new io.github.grandtheory.moss.portal.config.LocalAgentProperties.Lattice(
                                "https://lattice.example.com/base", "wss://lattice.example.com/ws/agent-gateway",
                                "caller-secret-token", "admin-secret-token"),
                        java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(2),
                        java.time.Duration.ofMinutes(15), java.time.Duration.ofSeconds(30),
                        new io.github.grandtheory.moss.portal.config.LocalAgentProperties.Stream(
                                java.time.Duration.ofSeconds(15), java.time.Duration.ofSeconds(15),
                                java.time.Duration.ofSeconds(30)));
        org.assertj.core.api.Assertions.assertThat(p.usable()).isFalse();
        org.assertj.core.api.Assertions.assertThat(p.disabledReason())
                .isEqualTo("invalid http url path");
    }
}
