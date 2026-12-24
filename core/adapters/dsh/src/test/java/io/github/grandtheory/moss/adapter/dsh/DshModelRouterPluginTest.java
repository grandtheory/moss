package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DshModelRouterPluginTest {

    @TempDir
    Path tempDir;

    @Test
    void installsReadOnlyPluginIdenticalToSingleWebSourceAndIsIdempotent() throws Exception {
        Path baseHome = tempDir.resolve("dsh-base").toAbsolutePath();

        Path first = DshModelRouterPlugin.install(baseHome);
        String content = Files.readString(first, StandardCharsets.UTF_8);
        assertThat(content).isEqualTo(Files.readString(webPluginSource(), StandardCharsets.UTF_8));
        assertThat(content).contains("moss-model-router", "moss-model-router: auto session=");
        assertThat(first.getParent()).isEqualTo(baseHome.resolve("plugins"));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(first)))
                .isEqualTo("r--r--r--");
        assertThat(PosixFilePermissions.toString(
                Files.getPosixFilePermissions(first.getParent())))
                .isEqualTo("rwxr-xr-x");

        Path second = DshModelRouterPlugin.install(baseHome);
        assertThat(second).isEqualTo(first);
        assertThat(Files.readString(second, StandardCharsets.UTF_8)).isEqualTo(content);
    }

    private static Path webPluginSource() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("web/src/moss-model-router.mjs");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 web/src/moss-model-router.mjs");
    }
}
