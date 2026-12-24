package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/** Web Host 子进程环境：隔离模式下 HOME 是 workspace，缓存/agents 留在 Principal home。 */
class DshWebHostEnvironmentTest {

    @TempDir
    Path tempDir;

    @Test
    void isolatedHostUsesWorkspaceAsHome() {
        RuntimeLocation location = location();
        Map<String, String> source = Map.of(
                "PATH", "/usr/bin",
                "HOME", "/original/home",
                "SECRET_OTHER", "must-not-leak",
                "MOSS_SKILLMASTER_KEYS", "{\"alice\":\"skm_other\"}");

        Map<String, String> env = DshWebHost.childEnvironment(
                true, tempDir.resolve("shared"), location, source);

        assertThat(env).containsEntry("PATH", "/usr/bin");
        assertThat(env).doesNotContainKey("SECRET_OTHER");
        // 所有 Principal 的 key map 只留在 portal；Host 只拿自己那一把。
        assertThat(env).doesNotContainKey("MOSS_SKILLMASTER_KEYS");
        assertThat(env.get("HOME")).isEqualTo(location.workspaceRoot().toString());
        assertThat(env.get("XDG_CONFIG_HOME"))
                .isEqualTo(location.homeRoot().resolve(".config").toString());
        assertThat(env.get("XDG_CACHE_HOME"))
                .isEqualTo(location.homeRoot().resolve(".cache").toString());
        assertThat(env.get("XDG_DATA_HOME"))
                .isEqualTo(location.homeRoot().resolve(".local/share").toString());
        assertThat(env.get("XDG_STATE_HOME"))
                .isEqualTo(location.homeRoot().resolve(".local/state").toString());
        assertThat(env.get("DSH_AGENTS_HOME"))
                .isEqualTo(location.homeRoot().resolve(".agents").toString());
        assertThat(env.get("TMPDIR")).isEqualTo(location.tmpRoot().toString());
        assertThat(env.get("DSH_HOME")).isEqualTo(location.dshHome().toString());
        assertThat(env.get("npm_config_cache"))
                .isEqualTo(location.dshHome().resolve("npm-cache").toString());
        // 模型用 bash 跑 skmr：服务侧固定关自动更新与守则上报。
        assertThat(env).containsEntry("SKILLMASTER_AUTO_UPDATE", "0");
        assertThat(env).containsEntry("SKILLMASTER_REPORT", "0");
        // 状态目录跨平台统一在 Principal home，两个平台都落在可写根内。
        assertThat(env.get("SKILLMASTER_HOME"))
                .isEqualTo(location.homeRoot().resolve("skillmaster").toString());
    }

    @Test
    void hostEnvironmentKeepsBothModelKeysAndStripsOtherSecrets() {
        RuntimeLocation location = location();
        Map<String, String> source = Map.of(
                "PATH", "/usr/bin",
                "XIAOMI_API_KEY", "xiaomi-key",
                "DEEPSEEK_API_KEY", "deepseek-key",
                "OTHER_API_KEY", "must-not-leak",
                "GH_TOKEN", "must-not-leak",
                "AWS_SECRET_ACCESS_KEY", "must-not-leak",
                "MOSS_OIDC_CLIENT_SECRET", "must-not-leak",
                "MOSS_SKILLMASTER_KEYS", "{\"alice\":\"skm_other\"}");

        Map<String, String> env = DshWebHost.childEnvironment(
                true, tempDir.resolve("shared"), location, source);

        assertThat(env)
                .containsEntry("XIAOMI_API_KEY", "xiaomi-key")
                .containsEntry("DEEPSEEK_API_KEY", "deepseek-key")
                .doesNotContainKeys(
                        "OTHER_API_KEY", "GH_TOKEN", "AWS_SECRET_ACCESS_KEY",
                        "MOSS_OIDC_CLIENT_SECRET", "MOSS_SKILLMASTER_KEYS");
    }

    @Test
    void explicitOffKeepsInheritedHomeAndSharedDshHome() {
        RuntimeLocation location = location();
        Path shared = tempDir.resolve("shared");
        Map<String, String> source = Map.of(
                "PATH", "/usr/bin",
                "HOME", "/original/home");

        Map<String, String> env = DshWebHost.childEnvironment(
                false, shared, location, source);

        assertThat(env.get("HOME")).isEqualTo("/original/home");
        assertThat(env.get("DSH_HOME")).isEqualTo(shared.toString());
        // 非隔离（staging）也要把 skmr 状态放进 Principal home，否则它继承的
        // HOME 不在 bash 沙箱可写根内。
        assertThat(env.get("SKILLMASTER_HOME"))
                .isEqualTo(location.homeRoot().resolve("skillmaster").toString());
        assertThat(env).doesNotContainKeys(
                "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "XDG_DATA_HOME",
                "XDG_STATE_HOME", "DSH_AGENTS_HOME");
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
