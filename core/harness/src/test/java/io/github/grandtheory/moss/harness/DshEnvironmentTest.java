package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.dsh.DshRuntime;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/** 子进程环境：白名单继承、HOME/TMPDIR 重定向、密钥只按名字注入。 */
class DshEnvironmentTest {

    @TempDir
    Path tempDir;

    @Test
    void inheritsOnlyAllowlistedVariablesAndInjectsTheKey() {
        Map<String, String> source = Map.of(
                "PATH", "/usr/bin",
                "HOME", "/original/home",
                "LANG", "en_US.UTF-8",
                "HTTPS_PROXY", "http://127.0.0.1:7890",
                "SECRET_OTHER", "must-not-leak",
                "XIAOMI_API_KEY", "key-value");

        Map<String, String> environment = DshRuntime.environment(
                location(), TestAgentRuntimes.provider("XIAOMI_API_KEY"), source);

        assertThat(environment).containsEntry("PATH", "/usr/bin");
        assertThat(environment).containsEntry("LANG", "en_US.UTF-8");
        assertThat(environment).containsEntry("XIAOMI_API_KEY", "key-value");
        assertThat(environment).doesNotContainKey("SECRET_OTHER");
        // `~` 是 Principal 自己的 workspace，与 shell 的 cwd 一致。
        assertThat(environment.get("HOME")).isEqualTo(location().workspaceRoot().toString());
        assertThat(environment.get("XDG_CONFIG_HOME"))
                .isEqualTo(location().homeRoot().resolve(".config").toString());
        assertThat(environment.get("XDG_CACHE_HOME"))
                .isEqualTo(location().homeRoot().resolve(".cache").toString());
        assertThat(environment.get("XDG_DATA_HOME"))
                .isEqualTo(location().homeRoot().resolve(".local/share").toString());
        assertThat(environment.get("XDG_STATE_HOME"))
                .isEqualTo(location().homeRoot().resolve(".local/state").toString());
        assertThat(environment.get("DSH_AGENTS_HOME"))
                .isEqualTo(location().homeRoot().resolve(".agents").toString());
        assertThat(environment.get("MOSS_WORKSPACE_PATH"))
                .isEqualTo(location().workspaceRoot().toString());
        assertThat(environment.get("TMPDIR")).isEqualTo(location().tmpRoot().toString());
        assertThat(environment.get("DSH_HOME")).isEqualTo(location().dshHome().toString());
        assertThat(environment).containsEntry("HTTPS_PROXY", "http://127.0.0.1:7890");
        assertThat(environment.get("npm_config_cache"))
                .isEqualTo(location().dshHome().resolve("npm-cache").toString());
    }

    @Test
    void noKeyNameMeansNoKeyInjection() {
        Map<String, String> source = Map.of("PATH", "/usr/bin", "XIAOMI_API_KEY", "key-value");

        Map<String, String> environment = DshRuntime.environment(
                location(), TestAgentRuntimes.provider(null), source);

        assertThat(environment).doesNotContainKey("XIAOMI_API_KEY");
    }

    @Test
    void autoProviderInjectsBothModelKeysAndNothingElse() {
        Map<String, String> source = Map.of(
                "PATH", "/usr/bin",
                "XIAOMI_API_KEY", "xiaomi-key",
                "DEEPSEEK_API_KEY", "deepseek-key",
                "OTHER_API_KEY", "must-not-leak",
                "SECRET_OTHER", "must-not-leak");

        Map<String, String> environment = DshRuntime.environment(
                location(), StaticModelProviderCatalog.mossAuto("moss", "auto"), source);

        assertThat(environment)
                .containsEntry("XIAOMI_API_KEY", "xiaomi-key")
                .containsEntry("DEEPSEEK_API_KEY", "deepseek-key")
                .doesNotContainKeys("OTHER_API_KEY", "SECRET_OTHER");
    }

    @Test
    void autoProviderInjectsOnlyPresentKeysAndDoesNotRequireBoth() {
        Map<String, String> source = Map.of(
                "PATH", "/usr/bin",
                "XIAOMI_API_KEY", "xiaomi-key");

        Map<String, String> environment = DshRuntime.environment(
                location(), StaticModelProviderCatalog.mossAuto("moss", "auto"), source);

        assertThat(environment).containsEntry("XIAOMI_API_KEY", "xiaomi-key");
        assertThat(environment).doesNotContainKey("DEEPSEEK_API_KEY");
    }

    @Test
    void singleProviderInjectsOnlyItsOwnKey() {
        Map<String, String> source = Map.of(
                "PATH", "/usr/bin",
                "XIAOMI_API_KEY", "xiaomi-key",
                "DEEPSEEK_API_KEY", "deepseek-key");

        Map<String, String> xiaomiEnv = DshRuntime.environment(
                location(), TestAgentRuntimes.provider("XIAOMI_API_KEY"), source);
        Map<String, String> deepseekEnv = DshRuntime.environment(
                location(), StaticModelProviderCatalog.deepseek(
                        "deepseek", "deepseek-flash", "DEEPSEEK_API_KEY"), source);

        assertThat(xiaomiEnv)
                .containsEntry("XIAOMI_API_KEY", "xiaomi-key")
                .doesNotContainKey("DEEPSEEK_API_KEY");
        assertThat(deepseekEnv)
                .containsEntry("DEEPSEEK_API_KEY", "deepseek-key")
                .doesNotContainKey("XIAOMI_API_KEY");
    }

    @Test
    void userEnvOverridesKeysButNotRuntimeBoundaries() throws Exception {
        Path workspace = location().workspaceRoot();
        Files.createDirectories(workspace);
        Path env = workspace.resolve(".env");
        Files.writeString(env, """
                MY_USER_KEY=user-value
                XIAOMI_API_KEY=user-key
                MOSS_TOOL_GUARD_TIMEOUT_MS=3600000
                HOME=/tmp/escape
                MOSS_WORKSPACE_PATH=/tmp/escape
                XDG_DATA_HOME=/tmp/escape
                DSH_AGENTS_HOME=/tmp/escape
                """);
        Files.setPosixFilePermissions(env, PosixFilePermissions.fromString("rw-------"));

        Map<String, String> environment = DshRuntime.environment(
                location(), TestAgentRuntimes.provider("XIAOMI_API_KEY"),
                Map.of("XIAOMI_API_KEY", "platform-key"));

        assertThat(environment).containsEntry("MY_USER_KEY", "user-value");
        assertThat(environment).containsEntry("XIAOMI_API_KEY", "user-key");
        assertThat(environment).doesNotContainKey("MOSS_TOOL_GUARD_TIMEOUT_MS");
        assertThat(environment.get("HOME")).isEqualTo(location().workspaceRoot().toString());
        assertThat(environment.get("MOSS_WORKSPACE_PATH"))
                .isEqualTo(location().workspaceRoot().toString());
        assertThat(environment.get("XDG_DATA_HOME"))
                .isEqualTo(location().homeRoot().resolve(".local/share").toString());
        assertThat(environment.get("DSH_AGENTS_HOME"))
                .isEqualTo(location().homeRoot().resolve(".agents").toString());
    }

    @Test
    void userEnvMustNotBeWorldReadable() throws Exception {
        Path workspace = location().workspaceRoot();
        Files.createDirectories(workspace);
        Path env = workspace.resolve(".env");
        Files.writeString(env, "MY_USER_KEY=user-value\n");
        Files.setPosixFilePermissions(env, PosixFilePermissions.fromString("rw-r--r--"));

        assertThatThrownBy(() -> DshRuntime.environment(
                location(), TestAgentRuntimes.provider("XIAOMI_API_KEY"), Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("600");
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
