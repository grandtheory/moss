package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.dsh.DshRuntime;
import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/** 子进程环境：白名单继承、HOME/TMPDIR 重定向、密钥只按名字注入。 */
class DshEnvironmentTest {

    @TempDir
    Path tempDir;

    @Test
    void inheritsOnlyAllowlistedVariablesAndInjectsTheKey() {
        DshSettings settings = settings("XIAOMI_API_KEY");
        Map<String, String> source = Map.of(
                "PATH", "/usr/bin",
                "HOME", "/original/home",
                "LANG", "en_US.UTF-8",
                "HTTPS_PROXY", "http://127.0.0.1:7890",
                "SECRET_OTHER", "must-not-leak",
                "XIAOMI_API_KEY", "key-value");

        Map<String, String> environment = DshRuntime.environment(settings, location(), source);

        assertThat(environment).containsEntry("PATH", "/usr/bin");
        assertThat(environment).containsEntry("LANG", "en_US.UTF-8");
        assertThat(environment).containsEntry("XIAOMI_API_KEY", "key-value");
        assertThat(environment).doesNotContainKey("SECRET_OTHER");
        assertThat(environment.get("HOME")).isEqualTo(location().homeRoot().toString());
        assertThat(environment.get("TMPDIR")).isEqualTo(location().tmpRoot().toString());
        assertThat(environment.get("DSH_HOME")).isEqualTo(location().dshHome().toString());
        assertThat(environment).containsEntry("HTTPS_PROXY", "http://127.0.0.1:7890");
        assertThat(environment.get("npm_config_cache"))
                .isEqualTo(location().dshHome().resolve("npm-cache").toString());
    }

    @Test
    void noKeyNameMeansNoKeyInjection() {
        DshSettings settings = settings(null);
        Map<String, String> source = Map.of("PATH", "/usr/bin", "XIAOMI_API_KEY", "key-value");

        Map<String, String> environment = DshRuntime.environment(settings, location(), source);

        assertThat(environment).doesNotContainKey("XIAOMI_API_KEY");
    }

    @Test
    void userEnvOverridesKeysButNotRuntimeBoundaries() throws Exception {
        DshSettings settings = settings("XIAOMI_API_KEY");
        Path workspace = location().workspaceRoot();
        Files.createDirectories(workspace);
        Path env = workspace.resolve(".env");
        Files.writeString(env, """
                MY_USER_KEY=user-value
                XIAOMI_API_KEY=user-key
                HOME=/tmp/escape
                """);
        Files.setPosixFilePermissions(env, PosixFilePermissions.fromString("rw-------"));

        Map<String, String> environment = DshRuntime.environment(
                settings, location(), Map.of("XIAOMI_API_KEY", "platform-key"));

        assertThat(environment).containsEntry("MY_USER_KEY", "user-value");
        assertThat(environment).containsEntry("XIAOMI_API_KEY", "user-key");
        assertThat(environment.get("HOME")).isEqualTo(location().homeRoot().toString());
    }

    @Test
    void userEnvMustNotBeWorldReadable() throws Exception {
        Path workspace = location().workspaceRoot();
        Files.createDirectories(workspace);
        Path env = workspace.resolve(".env");
        Files.writeString(env, "MY_USER_KEY=user-value\n");
        Files.setPosixFilePermissions(env, PosixFilePermissions.fromString("rw-r--r--"));

        assertThatThrownBy(() -> DshRuntime.environment(
                settings("XIAOMI_API_KEY"), location(), Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("600");
    }

    private DshSettings settings(String keyName) {
        return new DshSettings(
                "0.2.3-alpha.2", "moss-poc", "xiaomi", "mimo-v2.6-flash",
                tempDir.resolve("dsh-base").toAbsolutePath(), keyName,
                Duration.ofSeconds(5), Duration.ofSeconds(2), List.of());
    }

    private RuntimeLocation location() {
        Path root = tempDir.resolve("tenants/t_default/principals/p_1").toAbsolutePath();
        return new RuntimeLocation(
                "t_default", "p_1", "ws_p_1", 30000, root,
                root.resolve("workspace"),
                root.resolve("sessions"),
                root.resolve("tmp"),
                root.resolve("home"),
                root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
    }
}
