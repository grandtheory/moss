package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
                "hello"}, Map.of());

        assertThat(code).isZero();
    }

    @Test
    void failedTurnReturnsNonZero() throws Exception {
        int code = MossHarness.run(new String[]{
                "--account", "acct_2",
                "--storage-root", tempDir.toString(),
                "--dsh-command", fakeDshScript("error"),
                "hello"}, Map.of());

        assertThat(code).isNotZero();
    }

    @Test
    void partialDatabaseConfigFailsBeforeLaunching() {
        assertThatThrownBy(() -> MossHarness.run(new String[]{
                "--account", "acct_3",
                "--storage-root", tempDir.toString(),
                "--db-user", "moss",
                "hello"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("数据库配置不完整");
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
