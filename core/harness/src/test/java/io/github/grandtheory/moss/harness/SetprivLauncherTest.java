package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.dsh.SetprivLauncher;

/** UID 切换命令的形状；实际 setpriv 成功/失败由 Linux 验收覆盖。 */
class SetprivLauncherTest {

    @Test
    void wrapsCommandWithNumericUidAndGid() {
        List<String> wrapped = SetprivLauncher.wrap(List.of("npx", "--version"), 31001);

        assertThat(wrapped).containsExactly(
                "setpriv", "--reuid=31001", "--regid=31001",
                "--clear-groups", "--inh-caps=-all", "--ambient-caps=-all",
                "--", "npx", "--version");
    }

    @Test
    void rejectsInvalidUid() {
        assertThatThrownBy(() -> SetprivLauncher.wrap(List.of("true"), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UID");
        assertThatThrownBy(() -> SetprivLauncher.wrap(List.of("true"), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("30000");
    }

    @Test
    void rejectsSwitchingToTheGatewayUid() throws Exception {
        int current = SetprivLauncher.currentUid();

        assertThatThrownBy(() -> SetprivLauncher.ensureDistinctFromCurrent(current))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("相同");
    }
}
