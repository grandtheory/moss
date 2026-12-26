package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.dsh.DshProcessLauncher;
import io.github.grandtheory.moss.adapter.dsh.DshRuntime;
import io.github.grandtheory.moss.adapter.dsh.DshRuntimeFactory;
import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.adapter.dsh.SameUserLauncher;
import io.github.grandtheory.moss.adapter.filesystem.PosixWorkspaceFiles;
import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.toolguard.IssuedCredential;
import io.github.grandtheory.moss.application.toolguard.ToolGuardCredentials;
import io.github.grandtheory.moss.harness.fake.FakeDshMain;

/** 启动模型：patch 内容、幂等、profile/key 预检、--patch 命令。 */
class DshRuntimeFactoryTest {

    @TempDir
    Path tempDir;

    @Test
    void writesSessionAndStoragePatchAndStarts() throws Exception {
        DshRuntimeFactory factory = factory(overrideSettings("happy"));
        KernelRuntime runtime = factory.start("s_1");
        try {
            String patch = Files.readString(location().patchFile());
            assertThat(patch).contains("id: session-persistence-jsonl");
            assertThat(patch).contains(location().sessionsRoot().toString());
            assertThat(patch).contains("id: storage-json");
            assertThat(patch).contains("storages");

            // 重复启动不破坏 patch（内容固定、原子替换）。
            factory.start("s_1").shutdown("s_1");
            assertThat(Files.readString(location().patchFile())).isEqualTo(patch);
        } finally {
            runtime.shutdown("s_1");
        }
    }

    @Test
    void passesPrincipalUidAndProvisionsBeforeLaunch() throws Exception {
        DshSettings settings = overrideSettings("happy");
        AtomicBoolean provisioned = new AtomicBoolean();
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                tempDir.toAbsolutePath(), settings.baseHome(), false);
        RecordingLauncher launcher = new RecordingLauncher(provisioned);
        AgentRuntimeConfig config = TestAgentRuntimes.config(
                settings.provider(), settings.model(), settings.resolvedApiKeyEnvName());
        DshRuntimeFactory factory = new DshRuntimeFactory(
                settings, lookup(), TestAgentRuntimes.lookup(config),
                TestAgentRuntimes.providers(config), location -> {
                    files.provision(location);
                    provisioned.set(true);
                }, launcher);

        KernelRuntime runtime = factory.start("s_1");
        try {
            assertThat(launcher.osUid).isEqualTo(30000);
            assertThat(launcher.provisionedAtStart).isTrue();
            assertThat(PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(location().patchFile())))
                    .isEqualTo("rw-r--r--");
        } finally {
            runtime.shutdown("s_1");
        }
    }

    @Test
    void guardOffInjectsNoToolGuardEnvironment() throws Exception {
        DshSettings settings = overrideSettings("happy");
        AgentRuntimeConfig config = TestAgentRuntimes.config(
                settings.provider(), settings.model(), settings.resolvedApiKeyEnvName());
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                tempDir.toAbsolutePath(), settings.baseHome(), false);
        RecordingLauncher launcher = new RecordingLauncher(new AtomicBoolean(true));
        DshRuntimeFactory factory = new DshRuntimeFactory(
                settings, lookup(), TestAgentRuntimes.lookup(config),
                TestAgentRuntimes.providers(config), location -> files.provision(location),
                launcher);

        KernelRuntime runtime = factory.start("s_1");
        try {
            assertThat(launcher.environment).doesNotContainKeys(
                    "MOSS_TOOL_GUARD_URL", "MOSS_TOOL_GUARD_TOKEN",
                    "MOSS_TOOL_GUARD_SESSION_ID", "MOSS_TOOL_GUARD_READY_FILE");
        } finally {
            runtime.shutdown("s_1");
        }
    }

    @Test
    void injectsToolGuardCredentialAndRevokesOnce() throws Exception {
        DshSettings settings = overrideSettings("happy");
        AgentRuntimeConfig config = TestAgentRuntimes.config(
                settings.provider(), settings.model(), settings.resolvedApiKeyEnvName());
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                tempDir.toAbsolutePath(), settings.baseHome(), false);
        RecordingLauncher launcher = new RecordingLauncher(new AtomicBoolean(true));
        AtomicReference<String> revoked = new AtomicReference<>();
        ToolGuardCredentials credentials = new ToolGuardCredentials() {
            @Override
            public Optional<IssuedCredential> issue(
                    String sessionId, RuntimeLocation location, AgentRuntimeConfig config) {
                return Optional.of(new IssuedCredential(
                        "tok_1", "http://127.0.0.1:43210"));
            }

            @Override
            public void revoke(String token) {
                revoked.set(token);
            }
        };
        DshRuntimeFactory factory = new DshRuntimeFactory(
                settings, lookup(), TestAgentRuntimes.lookup(config),
                TestAgentRuntimes.providers(config), location -> files.provision(location),
                launcher, credentials);

        KernelRuntime runtime = factory.start("s_1");
        assertThat(launcher.environment)
                .containsEntry("MOSS_TOOL_GUARD_URL", "http://127.0.0.1:43210")
                .containsEntry("MOSS_TOOL_GUARD_TOKEN", "tok_1")
                .containsEntry("MOSS_TOOL_GUARD_SESSION_ID", "s_1")
                .containsKey("MOSS_TOOL_GUARD_READY_FILE");
        Path plugin = settings.baseHome().resolve("plugins/moss-tool-guard.mjs");
        assertThat(Files.readString(location().patchFile()))
                .contains("moss-tool-guard")
                .contains(plugin.toString());
        assertThat(plugin).exists();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(plugin)))
                .isEqualTo("r--r--r--");

        runtime.shutdown("s_1");
        runtime.shutdown("s_1");
        assertThat(revoked.get()).isEqualTo("tok_1");
    }

    @Test
    void missingPluginReadinessFailsClosedAndRevokes() {
        DshSettings settings = overrideSettings("noReady");
        AgentRuntimeConfig config = TestAgentRuntimes.config(
                settings.provider(), settings.model(), settings.resolvedApiKeyEnvName());
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                tempDir.toAbsolutePath(), settings.baseHome(), false);
        AtomicReference<String> revoked = new AtomicReference<>();
        ToolGuardCredentials credentials = new ToolGuardCredentials() {
            @Override
            public Optional<IssuedCredential> issue(
                    String sessionId, RuntimeLocation location, AgentRuntimeConfig config) {
                return Optional.of(new IssuedCredential(
                        "tok_no_ready", "http://127.0.0.1:43210"));
            }

            @Override
            public void revoke(String token) {
                revoked.set(token);
            }
        };
        DshRuntimeFactory factory = new DshRuntimeFactory(
                settings, lookup(), TestAgentRuntimes.lookup(config),
                TestAgentRuntimes.providers(config), location -> files.provision(location),
                new RecordingLauncher(new AtomicBoolean(true)), credentials);

        System.setProperty("moss.toolguard.readyTimeoutMs", "200");
        try {
            assertThatThrownBy(() -> factory.start("s_1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("插件未就绪");
            assertThat(revoked.get()).isEqualTo("tok_no_ready");
        } finally {
            System.clearProperty("moss.toolguard.readyTimeoutMs");
        }
    }

    @Test
    void startFailureRevokesIssuedCredential() {
        DshSettings settings = overrideSettings("happy");
        AgentRuntimeConfig config = TestAgentRuntimes.config(
                settings.provider(), settings.model(), settings.resolvedApiKeyEnvName());
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                tempDir.toAbsolutePath(), settings.baseHome(), false);
        AtomicReference<String> revoked = new AtomicReference<>();
        ToolGuardCredentials credentials = new ToolGuardCredentials() {
            @Override
            public Optional<IssuedCredential> issue(
                    String sessionId, RuntimeLocation location, AgentRuntimeConfig config) {
                return Optional.of(new IssuedCredential(
                        "tok_fail", "http://127.0.0.1:43210"));
            }

            @Override
            public void revoke(String token) {
                revoked.set(token);
            }
        };
        DshProcessLauncher failing = (command, cwd, environment, osUid) -> {
            throw new java.io.IOException("launch failed");
        };
        DshRuntimeFactory factory = new DshRuntimeFactory(
                settings, lookup(), TestAgentRuntimes.lookup(config),
                TestAgentRuntimes.providers(config), location -> files.provision(location),
                failing, credentials);

        assertThatThrownBy(() -> factory.start("s_1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("启动 DSH 失败");
        assertThat(revoked.get()).isEqualTo("tok_fail");
    }

    @Test
    void defaultCommandIncludesPatchFile() {
        DshSettings settings = new DshSettings(
                "0.2.3-alpha.2", "moss-poc", "xiaomi", "mimo-v2.6-flash",
                tempDir.resolve("dsh-base").toAbsolutePath(), "XIAOMI_API_KEY",
                Duration.ofSeconds(5), Duration.ofSeconds(2), List.of());

        List<String> command = settings.command(location().patchFile());

        assertThat(command).contains("--patch", location().patchFile().toString());
        assertThat(command).contains("--profile", "moss-poc");
    }

    @Test
    void autoProviderStartsWithoutEitherModelKeyAndInstallsRouterPlugin() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = List.of(
                java.toString(), "-cp", System.getProperty("java.class.path"),
                FakeDshMain.class.getName(), "happy");
        DshSettings settings = new DshSettings(
                "0.2.3-alpha.2", "moss-poc", "moss", "auto",
                tempDir.resolve("dsh-base").toAbsolutePath(), null,
                Duration.ofSeconds(5), Duration.ofSeconds(2), command);
        AgentRuntimeConfig config = new AgentRuntimeConfig(
                TestAgentRuntimes.definition("moss", "auto"),
                new io.github.grandtheory.moss.domain.ModelSelection("moss", "auto", null),
                StaticModelProviderCatalog.mossAuto("moss", "auto"));
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                tempDir.toAbsolutePath(), settings.baseHome(), false);
        RecordingLauncher launcher = new RecordingLauncher(new AtomicBoolean(true));
        DshRuntimeFactory factory = new DshRuntimeFactory(
                settings, lookup(), TestAgentRuntimes.lookup(config),
                TestAgentRuntimes.providers(config), location -> files.provision(location),
                launcher);

        KernelRuntime runtime = factory.start("s_1");
        try {
            String patch = Files.readString(location().patchFile());
            assertThat(patch).contains("provider: \"moss\"").contains("model: \"auto\"");
            assertThat(patch).contains("moss-model-router");
            assertThat(patch).doesNotContain("127.0.0.1/auto");
            Path plugin = settings.baseHome().resolve("plugins/moss-model-router.mjs");
            assertThat(plugin).exists();
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(plugin)))
                    .isEqualTo("r--r--r--");
            assertThat(launcher.environment).doesNotContainKey("OTHER_API_KEY");
        } finally {
            runtime.shutdown("s_1");
        }
    }

    @Test
    void missingProfileFailsBeforeLaunching() {
        DshSettings settings = defaultSettings(tempDir.resolve("dsh-base"), "custom");

        assertThatThrownBy(() -> factory(settings).start("s_1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("profile 不存在");
    }

    @Test
    void missingKeyFailsBeforeLaunching() throws Exception {
        Path baseHome = tempDir.resolve("dsh-base").toAbsolutePath();
        Path profile = baseHome.resolve("profiles").resolve("custom");
        Files.createDirectories(profile);
        Files.writeString(profile.resolve("package.json"), sdkProfile());
        DshSettings settings = new DshSettings(
                "0.2.3-alpha.2", "custom", "xiaomi", "mimo-v2.6-flash",
                baseHome, "MOSS_TEST_MISSING_KEY_XYZ",
                Duration.ofSeconds(5), Duration.ofSeconds(2), List.of());

        assertThatThrownBy(() -> factory(settings).start("s_1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("API key");
    }

    @Test
    void shippedSdkProfileDoesNotNeedADirectory() {
        DshSettings settings = defaultSettings(tempDir.resolve("dsh-base"), "sdk");

        assertThatCode(() -> DshRuntime.validateProfile(settings)).doesNotThrowAnyException();
    }

    @Test
    void nonSdkShippedProfileIsRejected() {
        DshSettings settings = defaultSettings(tempDir.resolve("dsh-base"), "web");

        assertThatThrownBy(() -> DshRuntime.validateProfile(settings))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不存在或不受支持");
    }

    @Test
    void customProfileWithoutSdkBundleIsRejected() throws Exception {
        Path baseHome = tempDir.resolve("dsh-base").toAbsolutePath();
        Path profile = baseHome.resolve("profiles").resolve("custom");
        Files.createDirectories(profile);
        Files.writeString(profile.resolve("package.json"), """
                {"dsh":{"profile":{"bundles":["@deepseek-ai/dsh-base"]}}}
                """);

        assertThatThrownBy(() -> DshRuntime.validateProfile(defaultSettings(baseHome, "custom")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不是 stdio JSON-RPC profile");
    }

    @Test
    void customProfileWithSdkBundlePasses() throws Exception {
        Path baseHome = tempDir.resolve("dsh-base").toAbsolutePath();
        Path profile = baseHome.resolve("profiles").resolve("custom");
        Files.createDirectories(profile);
        Files.writeString(profile.resolve("package.json"), sdkProfile());

        assertThatCode(() -> DshRuntime.validateProfile(defaultSettings(baseHome, "custom")))
                .doesNotThrowAnyException();
    }

    private static String sdkProfile() {
        return """
                {"dsh":{"profile":{"bundles":[
                  "@deepseek-ai/dsh-base",
                  "@deepseek-ai/dsh-sdk-app"
                ]}}}
                """;
    }

    private DshRuntimeFactory factory(DshSettings settings) {
        AgentRuntimeConfig config = TestAgentRuntimes.config(
                settings.provider(), settings.model(), settings.resolvedApiKeyEnvName());
        return new DshRuntimeFactory(
                settings, lookup(), TestAgentRuntimes.lookup(config),
                TestAgentRuntimes.providers(config),
                new PosixWorkspaceFiles(
                        tempDir.toAbsolutePath(), settings.baseHome(), false),
                new SameUserLauncher());
    }

    private DshSettings defaultSettings(Path baseHome, String profile) {
        return new DshSettings(
                "0.2.3-alpha.2", profile, "xiaomi", "mimo-v2.6-flash",
                baseHome.toAbsolutePath(), "XIAOMI_API_KEY",
                Duration.ofSeconds(5), Duration.ofSeconds(2), List.of());
    }

    private DshSettings overrideSettings(String scenario) {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = List.of(
                java.toString(), "-cp", System.getProperty("java.class.path"),
                FakeDshMain.class.getName(), scenario);
        return new DshSettings(
                "0.2.3-alpha.2", "moss-poc", "xiaomi", "mimo-v2.6-flash",
                tempDir.resolve("dsh-base").toAbsolutePath(), "XIAOMI_API_KEY",
                Duration.ofSeconds(5), Duration.ofSeconds(2), command);
    }

    private RuntimeLocationLookup lookup() {
        return sessionId -> Optional.of(location());
    }

    private static final class RecordingLauncher implements DshProcessLauncher {
        private final AtomicBoolean provisioned;
        private int osUid;
        private boolean provisionedAtStart;
        private Map<String, String> environment;

        private RecordingLauncher(AtomicBoolean provisioned) {
            this.provisioned = provisioned;
        }

        @Override
        public Process start(List<String> command, Path cwd,
                              Map<String, String> environment, int osUid) throws java.io.IOException {
            this.osUid = osUid;
            this.provisionedAtStart = provisioned.get();
            this.environment = Map.copyOf(environment);
            return new SameUserLauncher().start(command, cwd, environment, osUid);
        }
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
