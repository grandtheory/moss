package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.dsh.SameUserLauncher;
import io.github.grandtheory.moss.adapter.dsh.SetprivLauncher;
import io.github.grandtheory.moss.adapter.filesystem.PosixWorkspaceFiles;
import io.github.grandtheory.moss.harness.fake.FakeDshMain;

/** CLI 冒烟：账号进入、起假 DSH、跑一轮、退出码 0。 */
class MossHarnessTest {

    @TempDir
    Path tempDir;

    @Test
    void runsOneTurnThroughFakeDsh() throws Exception {
        int code = MossHarness.run(new String[]{
                "--account", "acct_1",
                "--storage-root", tempDir.toString(),
                "--dsh-command", fakeDshScript("happy"),
                "--file-isolation", "off",
                "hello"}, Map.of());

        assertThat(code).isZero();
    }

    @Test
    void toolGuardRequiresServe() {
        assertThatThrownBy(() -> MossHarness.run(new String[]{
                "--account", "acct_guard",
                "--storage-root", tempDir.toString(),
                "--tool-guard", "on",
                "hello"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--tool-guard=on");
    }

    @Test
    void failedTurnReturnsNonZero() throws Exception {
        int code = MossHarness.run(new String[]{
                "--account", "acct_2",
                "--storage-root", tempDir.toString(),
                "--dsh-command", fakeDshScript("error"),
                "--file-isolation", "off",
                "hello"}, Map.of());

        assertThat(code).isNotZero();
    }

    @Test
    void cliProviderAndModelBecomeAgentDefaults() throws Exception {
        int code = MossHarness.run(new String[]{
                "--account", "acct_defaults",
                "--storage-root", tempDir.toString(),
                "--dsh-command", fakeDshScript("record"),
                "--provider", "xiaomi",
                "--model", "mimo-v2.6-flash",
                "--file-isolation", "off",
                "hello"}, Map.of());

        assertThat(code).isZero();
        Path log;
        try (var files = Files.walk(tempDir)) {
            log = files.filter(path -> path.getFileName().toString()
                            .equals("dsh-invocations.log"))
                    .findFirst()
                    .orElseThrow();
        }
        assertThat(Files.readString(log))
                .contains("initialize provider=xiaomi model=mimo-v2.6-flash")
                .contains("approvalRequests=false");
    }

    @Test
    void commandOverrideStillAllowsAnyProvider() throws Exception {
        int code = MossHarness.run(new String[]{
                "--account", "acct_override",
                "--storage-root", tempDir.toString(),
                "--dsh-command", fakeDshScript("happy"),
                "--provider", "test-provider",
                "--model", "test-model",
                "--file-isolation", "off",
                "hello"}, Map.of());

        assertThat(code).isZero();
    }

    @Test
    void nonXiaomiProviderFailsClosedBeforeLaunching() {
        assertThatThrownBy(() -> MossHarness.run(new String[]{
                "--account", "acct_provider",
                "--storage-root", tempDir.toString(),
                "--provider", "deepseek-official",
                "--file-isolation", "off",
                "hello"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("只内置 xiaomi");
    }

    @Test
    void partialDatabaseConfigFailsBeforeLaunching() {
        assertThatThrownBy(() -> MossHarness.run(new String[]{
                "--account", "acct_3",
                "--storage-root", tempDir.toString(),
                "--db-user", "moss",
                "--file-isolation", "off",
                "hello"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("数据库配置不完整");
    }

    @Test
    void offModePrintsWarning() throws Exception {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream original = System.err;
        int code;
        try {
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            code = MossHarness.run(new String[]{
                    "--account", "acct_warn",
                    "--storage-root", tempDir.toString(),
                    "--dsh-command", fakeDshScript("happy"),
                    "--file-isolation=off",
                    "hello"}, Map.of());
        } finally {
            System.setErr(original);
        }

        assertThat(code).isZero();
        assertThat(captured.toString(StandardCharsets.UTF_8)).contains("文件隔离已关闭");
    }

    @Test
    void requiredModeSelectsSetprivAndOffModeStaysSameUser() {
        assertThat(MossHarness.launcher(true)).isInstanceOf(SetprivLauncher.class);
        assertThat(MossHarness.launcher(false)).isInstanceOf(SameUserLauncher.class);
        assertThat(MossHarness.workspaceFiles(tempDir, tempDir, true))
                .isInstanceOf(PosixWorkspaceFiles.class);
    }

    @Test
    void requiredIsolationWithoutPrivilegesFailsClosed() throws Exception {
        assumeTrue(((Number) Files.getAttribute(tempDir, "unix:uid")).intValue() != 0,
                "root 下可以建立隔离，不适用本用例");

        assertThatThrownBy(() -> MossHarness.run(new String[]{
                "--account", "acct_isolation",
                "--storage-root", tempDir.toString(),
                "--dsh-command", fakeDshScript("happy"),
                "hello"}, Map.of()))
                .satisfies(failure -> {
                    Throwable cause = failure;
                    while (cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    assertThat(cause.getMessage()).contains("无法建立文件隔离");
                });
    }

    /** 用脚本而不是逗号分隔的 classpath，避免 CLI 参数切分依赖测试运行器。 */
    private String fakeDshScript(String scenario) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path script = tempDir.resolve("fake-dsh-" + scenario + ".sh");
        String classpath = System.getProperty("java.class.path");
        Files.writeString(script, "#!/bin/sh\nexec \"" + java + "\" -cp \"" + classpath
                + "\" " + FakeDshMain.class.getName() + " " + scenario + "\n");
        assertThat(script.toFile().setExecutable(true)).isTrue();
        return script.toString();
    }
}
