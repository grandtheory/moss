package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** T1：{@code moss web} 的 Web 参数、回环限制与默认值。 */
class MossWebConfigTest {

    @TempDir
    Path tempDir;

    private static final String[] BASE = {
            "--account", "owner",
            "--storage-root", "/tmp/moss-web-test",
            "--dsh-command", "/usr/bin/fake-dsh",
    };

    @Test
    void defaultsBindLoopbackAndGenerateNoTokenHere() {
        MossWebConfig config = MossWebConfig.parse(BASE, Map.of());

        assertThat(config.webHost()).isEqualTo("127.0.0.1");
        assertThat(config.webPort()).isZero();
        assertThat(config.profile()).isEqualTo("moss-web");
        assertThat(config.dshCommand()).containsExactly("dsh");
        assertThat(config.moss().accountId()).isEqualTo("owner");
    }

    @Test
    void explicitWebArgumentsWin() {
        String[] args = {
                "--account", "owner",
                "--web-host", "localhost",
                "--web-port", "4321",
                "--web-profile", "moss-web-dev",
                "--web-dsh-command", "pnpm,dsh",
                "--web-dsh-cwd", tempDir.toString(),
                "--web-dsh-root", tempDir.toString(),
                "--web-module-root", tempDir.toString(),
        };

        MossWebConfig config = MossWebConfig.parse(args, Map.of());

        assertThat(config.webHost()).isEqualTo("localhost");
        assertThat(config.webPort()).isEqualTo(4321);
        assertThat(config.profile()).isEqualTo("moss-web-dev");
        assertThat(config.dshCommand()).containsExactly("pnpm", "dsh");
        assertThat(config.dshCwd()).isEqualTo(tempDir.toAbsolutePath().normalize());
    }

    @Test
    void environmentSuppliesCommandAndRoots() {
        MossWebConfig config = MossWebConfig.parse(
                new String[]{"--account", "owner"},
                Map.of(
                        "MOSS_WEB_DSH_COMMAND", "pnpm,dsh",
                        "MOSS_WEB_DSH_CWD", tempDir.toString(),
                        "MOSS_DSH_ROOT", tempDir.toString(),
                        "MOSS_WEB_MODULE_ROOT", tempDir.toString()));

        assertThat(config.dshCommand()).containsExactly("pnpm", "dsh");
        assertThat(config.dshRoot()).isEqualTo(tempDir.toAbsolutePath().normalize());
        assertThat(config.webModuleRoot()).isEqualTo(tempDir.toAbsolutePath().normalize());
    }

    @Test
    void nonLoopbackHostIsRejected() {
        assertThatThrownBy(() -> MossWebConfig.parse(
                new String[]{"--account", "owner", "--web-host", "0.0.0.0"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("回环");
        assertThatThrownBy(() -> MossWebConfig.parse(
                new String[]{"--account", "owner", "--web-host", "192.168.1.10"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("回环");
    }

    @Test
    void portAndAccountAreValidated() {
        assertThatThrownBy(() -> MossWebConfig.parse(
                new String[]{"--account", "owner", "--web-port", "70000"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("65535");
        assertThatThrownBy(() -> MossWebConfig.parse(
                new String[]{"--account", "owner", "--web-port", "abc"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不是数字");
        assertThatThrownBy(() -> MossWebConfig.parse(new String[0], Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--account");
    }

    @Test
    void nonWebArgumentsReachMossConfig() {
        MossWebConfig config = MossWebConfig.parse(
                new String[]{
                        "--account", "owner",
                        "--tenant", "t_acme",
                        "--tool-guard", "on",
                        "--web-port", "0",
                }, Map.of());

        assertThat(config.moss().tenantId()).isEqualTo("t_acme");
        assertThat(config.moss().toolGuard().enabled()).isTrue();
        assertThat(config.webPort()).isZero();
        assertThat(List.of(config.moss().identityProvider())).containsExactly("cli");
    }
}
