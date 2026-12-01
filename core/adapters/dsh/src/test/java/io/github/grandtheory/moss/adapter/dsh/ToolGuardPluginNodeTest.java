package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** 在 Node 可用时跑插件的 allow/deny/超时/路径/digest 单测；CI 无 Node 时跳过。 */
class ToolGuardPluginNodeTest {

    @Test
    void pluginContractTestsPassWhenNodeIsAvailable() throws Exception {
        assumeTrue(nodeAvailable(), "node 不可用，跳过插件单测");
        Path test = Path.of("src/test/js/moss-tool-guard.test.mjs").toAbsolutePath();
        if (!Files.exists(test)) {
            test = Path.of("core/adapters/dsh/src/test/js/moss-tool-guard.test.mjs")
                    .toAbsolutePath();
        }
        assertThat(test).exists();

        Process process = new ProcessBuilder("node", "--test", test.toString())
                .directory(test.getParent().toFile())
                .inheritIO()
                .start();
        assertThat(process.waitFor()).isZero();
    }

    private static boolean nodeAvailable() {
        try {
            Process process = new ProcessBuilder("node", "--version")
                    .redirectErrorStream(true)
                    .start();
            return process.waitFor() == 0;
        } catch (IOException | InterruptedException unavailable) {
            if (unavailable instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }
}
