package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** T8：CLI/serve 共用配置的默认值、时长解析与 fail-closed。 */
class MossConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void defaultsMatchTheDocumentedValues() {
        MossConfig config = MossConfig.parse(
                new String[]{"--account", "alice", "--storage-root", tempDir.toString()},
                Map.of());

        assertThat(config.tenantId()).isEqualTo("t_default");
        assertThat(config.identityProvider()).isEqualTo("cli");
        assertThat(config.idleTimeout()).isEqualTo(Duration.ofHours(8));
        assertThat(config.reapInterval()).isEqualTo(Duration.ofMinutes(1));
        assertThat(config.shutdownGrace()).isEqualTo(Duration.ofSeconds(10));
        assertThat(config.healthInterval()).isEqualTo(Duration.ofSeconds(30));
        assertThat(config.database()).isNull();
        assertThat(config.enforceIsolation()).isTrue();
        assertThat(config.dsh().provider()).isEqualTo("moss");
        assertThat(config.dsh().model()).isEqualTo("auto");
    }

    @Test
    void explicitProviderWithoutModelOrKeyEnvDerivesBoth() {
        MossConfig deepseek = MossConfig.parse(new String[]{
                "--storage-root", tempDir.toString(),
                "--provider", "deepseek"}, Map.of());
        assertThat(deepseek.dsh().provider()).isEqualTo("deepseek");
        assertThat(deepseek.dsh().model()).isEqualTo("deepseek-flash");
        assertThat(deepseek.dsh().resolvedApiKeyEnvName()).isEqualTo("DEEPSEEK_API_KEY");

        MossConfig xiaomi = MossConfig.parse(new String[]{
                "--storage-root", tempDir.toString(),
                "--provider", "xiaomi"}, Map.of());
        assertThat(xiaomi.dsh().model()).isEqualTo("mimo-v2.6-flash");
        assertThat(xiaomi.dsh().resolvedApiKeyEnvName()).isEqualTo("XIAOMI_API_KEY");

        MossConfig explicit = MossConfig.parse(new String[]{
                "--storage-root", tempDir.toString(),
                "--provider", "deepseek",
                "--model", "custom-model",
                "--api-key-env", "CUSTOM_KEY"}, Map.of());
        assertThat(explicit.dsh().model()).isEqualTo("custom-model");
        assertThat(explicit.dsh().resolvedApiKeyEnvName()).isEqualTo("CUSTOM_KEY");
    }

    @Test
    void parsesDurationSuffixesAndZeroIdleTimeout() {
        MossConfig config = MossConfig.parse(new String[]{
                "--storage-root", tempDir.toString(),
                "--idle-timeout", "0",
                "--reap-interval", "2s",
                "--shutdown-grace", "1m",
                "--health-interval", "2h"
        }, Map.of());

        assertThat(config.idleTimeout()).isZero();
        assertThat(config.reapInterval()).isEqualTo(Duration.ofSeconds(2));
        assertThat(config.shutdownGrace()).isEqualTo(Duration.ofMinutes(1));
        assertThat(config.healthInterval()).isEqualTo(Duration.ofHours(2));
    }

    @Test
    void rejectsMalformedDurations() {
        assertThatThrownBy(() -> parse("--idle-timeout", "30"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--idle-timeout");
        assertThatThrownBy(() -> parse("--reap-interval", "0"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--reap-interval");
        assertThatThrownBy(() -> parse("--shutdown-grace", "-1s"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnknownOptionsInsteadOfSilentlyIgnoringThem() {
        assertThatThrownBy(() -> parse("--idle-timout", "5m"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知参数");
    }

    @Test
    void rejectsIncompleteDatabaseConfig() {
        assertThatThrownBy(() -> MossConfig.parse(new String[]{
                "--storage-root", tempDir.toString(),
                "--db-url", "jdbc:postgresql://localhost/moss"
        }, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("数据库配置不完整");
    }

    @Test
    void rejectsRelativeStorageRootAndUnknownIsolationMode() {
        assertThatThrownBy(() -> MossConfig.parse(
                new String[]{"--storage-root", "relative"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("--file-isolation", "maybe"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--file-isolation");
    }

    @Test
    void toolGuardDefaultsOffAndParsesApprover() {
        MossConfig off = MossConfig.parse(
                new String[]{"--storage-root", tempDir.toString()}, Map.of());
        assertThat(off.toolGuard().enabled()).isFalse();
        assertThat(off.toolGuard().approvalsEnabled()).isFalse();
        assertThat(off.toolGuard().approvalTimeout()).isEqualTo(Duration.ofMinutes(5));
        assertThat(off.toolGuard().tenantApproverPrincipalId()).isNull();

        MossConfig on = MossConfig.parse(new String[]{
                "--storage-root", tempDir.toString(),
                "--tool-guard", "on",
                "--tool-guard-approval-timeout", "2m",
                "--tool-guard-tenant-approver", "p_admin"
        }, Map.of());
        assertThat(on.toolGuard().enabled()).isTrue();
        assertThat(on.toolGuard().approvalsEnabled()).isFalse();
        assertThat(on.toolGuard().approvalTimeout()).isEqualTo(Duration.ofMinutes(2));
        assertThat(on.toolGuard().tenantApproverPrincipalId()).isEqualTo("p_admin");
    }

    @Test
    void rejectsApprovalsOnUntilDecisionChannelExists() {
        assertThatThrownBy(() -> MossConfig.parse(new String[]{
                "--storage-root", tempDir.toString(),
                "--tool-guard", "on",
                "--tool-guard-approvals", "on"
        }, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--tool-guard-approvals=on");
    }

    @Test
    void rejectsUnknownToolGuardApprovalsMode() {
        assertThatThrownBy(() -> parse("--tool-guard-approvals", "maybe"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--tool-guard-approvals");
    }

    @Test
    void rejectsUnknownToolGuardMode() {
        assertThatThrownBy(() -> parse("--tool-guard", "maybe"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--tool-guard");
    }

    @Test
    void parsesPerPrincipalSkillmasterKeys() {
        MossConfig config = MossConfig.parse(
                new String[]{"--storage-root", tempDir.toString()},
                Map.of("MOSS_SKILLMASTER_KEYS",
                        "{\"李金昭\":\"skm_one\",\"田雨珊\":\"skm_two\"}"));

        assertThat(config.skillmasterKeys())
                .containsEntry("李金昭", "skm_one")
                .containsEntry("田雨珊", "skm_two");
    }

    @Test
    void missingSkillmasterKeysMeansEmptyMap() {
        MossConfig config = MossConfig.parse(
                new String[]{"--storage-root", tempDir.toString()}, Map.of());
        assertThat(config.skillmasterKeys()).isEmpty();
    }

    @Test
    void rejectsMalformedSkillmasterKeys() {
        assertThatThrownBy(() -> MossConfig.skillmasterKeys(
                Map.of("MOSS_SKILLMASTER_KEYS", "not-json")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不是合法 JSON");
        assertThatThrownBy(() -> MossConfig.skillmasterKeys(
                Map.of("MOSS_SKILLMASTER_KEYS", "[\"skm_one\"]")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JSON 对象");
        assertThatThrownBy(() -> MossConfig.skillmasterKeys(
                Map.of("MOSS_SKILLMASTER_KEYS", "{\"alice\":\"\"}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非空字符串");
    }

    private MossConfig parse(String option, String value) {
        return MossConfig.parse(new String[]{
                "--storage-root", tempDir.toString(), option, value
        }, Map.of());
    }
}
