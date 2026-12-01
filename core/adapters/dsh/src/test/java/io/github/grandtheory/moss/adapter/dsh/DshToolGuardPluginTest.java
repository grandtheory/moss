package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DshToolGuardPluginTest {

    @TempDir
    Path tempDir;

    @Test
    void installsReadOnlyPluginInSharedDirectoryAndIsIdempotent() throws Exception {
        Path baseHome = tempDir.resolve("dsh-base").toAbsolutePath();

        Path first = DshToolGuardPlugin.install(baseHome);
        String content = Files.readString(first, StandardCharsets.UTF_8);
        assertThat(content).contains("moss-tool-guard", "MOSS_TOOL_GUARD_URL");
        assertThat(first.getParent()).isEqualTo(baseHome.resolve("plugins"));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(first)))
                .isEqualTo("r--r--r--");
        assertThat(PosixFilePermissions.toString(
                Files.getPosixFilePermissions(first.getParent())))
                .isEqualTo("rwxr-xr-x");

        Path second = DshToolGuardPlugin.install(baseHome);
        assertThat(second).isEqualTo(first);
        assertThat(Files.readString(second, StandardCharsets.UTF_8)).isEqualTo(content);
    }
}
