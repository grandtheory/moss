package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.filesystem.PosixWorkspaceFiles;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/** v4 目录布局与权限；chown/跨 UID 由 Linux 验收覆盖，这里验证本机可验部分。 */
class PosixWorkspaceFilesTest {

    @TempDir
    Path tempDir;

    @Test
    void createsPrivateTreeAndIsIdempotent() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        RuntimeLocation location = location(storage);

        files.provision(location);

        assertThat(perms(storage)).isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(perms(location.principalRoot().getParent().getParent().getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(perms(location.principalRoot().getParent().getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(perms(location.principalRoot().getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        for (Path path : new Path[]{
                location.principalRoot(), location.workspaceRoot(), location.sessionsRoot(),
                location.principalRoot().resolve("storages"),
                location.tmpRoot(), location.homeRoot(), location.dshHome(),
                location.dshHome().resolve("npm-cache")}) {
            assertThat(perms(path)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        }
        assertOverlay(location.dshHome().resolve("profiles/moss-web"), sharedProfile);

        files.provision(location);
        assertThat(perms(location.principalRoot()))
                .isEqualTo(PosixFilePermissions.fromString("rwx------"));
        assertOverlay(location.dshHome().resolve("profiles/moss-web"), sharedProfile);
    }

    @Test
    void migratesLegacyProfilesSymlinkToOverlay() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        Files.createDirectories(location.dshHome());
        Files.createSymbolicLink(
                location.dshHome().resolve("profiles"), shared.resolve("profiles"));

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        assertThat(Files.isSymbolicLink(location.dshHome().resolve("profiles"))).isFalse();
        Path overlay = location.dshHome().resolve("profiles/moss-web");
        assertOverlay(overlay, sharedProfile);

        // 手工维护的 overlay 可能用相对链接；同等目标也必须被接受。
        Path nodeModules = overlay.resolve("node_modules");
        Files.delete(nodeModules);
        Files.createSymbolicLink(
                nodeModules, overlay.relativize(sharedProfile.resolve("node_modules")));
        new PosixWorkspaceFiles(storage, shared, false).provision(location);
        assertOverlay(overlay, sharedProfile);
    }

    @Test
    void keepsUserCordisPatchAcrossDshRewriteAndSharedUpgrade() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        RuntimeLocation location = location(storage);
        Files.createDirectories(location.dshHome());
        Files.createSymbolicLink(
                location.dshHome().resolve("profiles"), shared.resolve("profiles"));

        Path sharedPatch = shared.resolve("profiles/moss-web/cordis.patch.yml");
        String v1 = """
                - id: agent-default-model
                  config:
                    provider: moss
                    model: auto

                - id: ui-chat
                  config:
                    transcriptView: compact

                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                """;
        files.provision(location);
        Files.writeString(sharedPatch, v1);
        Path overlay = location.dshHome().resolve("profiles/moss-web");
        files.provision(location);
        assertThat(Files.readString(overlay.resolve("cordis.patch.yml"))).isEqualTo(v1);

        // 模拟 DSH 设置页保存：原子替换 cordis.patch.yml（0644）并改默认模型；另做一处空行差异。
        Files.delete(overlay.resolve("cordis.patch.yml"));
        Files.writeString(overlay.resolve("cordis.patch.yml"),
                v1.replace("provider: moss", "provider: deepseek")
                        .replace("model: auto", "model: deepseek-flash")
                        .replace("\n\n- id: ui-chat", "\n- id: ui-chat"));
        Files.setPosixFilePermissions(overlay.resolve("cordis.patch.yml"),
                PosixFilePermissions.fromString("rw-r--r--"));

        String v2 = """
                - id: agent-default-model
                  config:
                    provider: xiaomi
                    model: mimo

                - id: ui-chat
                  config:
                    transcriptView: detailed

                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                    - id: moss-b
                      name: ./plugins/moss-b/index.mjs

                - id: new-row
                  disabled: true
                """;
        Files.writeString(sharedPatch, v2);
        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        String merged = Files.readString(overlay.resolve("cordis.patch.yml"));
        assertThat(merged).contains("provider: deepseek");
        assertThat(merged).contains("model: deepseek-flash");
        assertThat(merged).doesNotContain("provider: xiaomi");
        assertThat(merged).contains("transcriptView: detailed");
        assertThat(merged).contains("id: moss-a");
        assertThat(merged).contains("id: moss-b");
        assertThat(merged).contains("id: new-row");
        assertThat(Files.readString(overlay.resolve(".moss-cordis-patch.base.yml")))
                .isEqualTo(v2);
        assertThat(perms(overlay.resolve("cordis.patch.yml")))
                .isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }

    @Test
    void restoresPermissionsAfterDshRewriteWithSameContent() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = "- id: ui-chat\n  config:\n    transcriptView: compact\n";
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, v1);
        Files.setPosixFilePermissions(patch, PosixFilePermissions.fromString("rw-r--r--"));

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        assertThat(Files.readString(patch)).isEqualTo(v1);
        assertThat(perms(patch)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }

    @Test
    void emptyUserPatchFallsBackToSharedInsteadOfWritingEmptyFile() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = """
                - id: agent-default-model
                  config:
                    provider: moss
                    model: auto
                - id: ui-chat
                  config:
                    transcriptView: compact
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, "[]\n");
        String v2 = v1.replace("transcriptView: compact", "transcriptView: detailed");
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v2);

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        assertThat(Files.readString(patch)).isEqualTo(v2);
        assertThat(Files.readString(overlay.resolve(".moss-cordis-patch.base.yml")))
                .isEqualTo(v2);
    }

    @Test
    void keepsUserAddedEntryWhenSharedLaterAddsSameId() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = """
                - id: agent-default-model
                  config:
                    provider: moss
                    model: auto
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, v1 + """
                - id: ui-chat
                  config:
                    transcriptView: detailed
                """);

        String v2 = v1.replace("model: auto", "model: auto")
                .replace("provider: moss", "provider: xiaomi")
                + "- id: ui-chat\n  config:\n    transcriptView: compact\n";
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v2);

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        String merged = Files.readString(patch);
        assertThat(merged).contains("transcriptView: detailed");
        assertThat(merged).doesNotContain("transcriptView: compact");
        assertThat(merged).contains("provider: xiaomi");
    }

    @Test
    void appendsUserAddedNestedEntryAfterSharedNestedEntries() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = """
                - id: ui-chat
                  config:
                    transcriptView: compact
                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, """
                - id: ui-chat
                  config:
                    transcriptView: compact
                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                    - id: moss-user
                      name: ./plugins/moss-user/index.mjs
                """);

        String v2 = """
                - id: ui-chat
                  config:
                    transcriptView: detailed
                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                    - id: moss-b
                      name: ./plugins/moss-b/index.mjs
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v2);

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        String merged = Files.readString(patch);
        assertThat(merged.indexOf("id: moss-a")).isLessThan(merged.indexOf("id: moss-b"));
        assertThat(merged.indexOf("id: moss-b")).isLessThan(merged.indexOf("id: moss-user"));
        assertThat(merged).contains("transcriptView: detailed");
    }

    @Test
    void restoresOverlayWithExistingRegularPatchWhenBaselineMissing() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = """
                - id: agent-default-model
                  config:
                    provider: moss
                    model: auto
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(overlay.resolve(".moss-cordis-patch.base.yml"));
        Files.delete(patch);
        String user = v1.replace("provider: moss", "provider: deepseek")
                .replace("model: auto", "model: deepseek-flash");
        Files.writeString(patch, user);
        String v2 = v1.replace("provider: moss", "provider: xiaomi");
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v2);

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        assertThat(Files.readString(patch)).isEqualTo(user);
        assertThat(Files.readString(overlay.resolve(".moss-cordis-patch.base.yml")))
                .isEqualTo(v2);
    }

    @Test
    void acceptsTwoSpaceInsertFormattingFromUserCopy() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = """
                - id: ui-chat
                  config:
                    transcriptView: compact
                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, """
                - id: ui-chat
                  config:
                    transcriptView: compact
                - insert:
                  - id: moss-a
                    name: ./plugins/moss-a/index.mjs
                """);

        String v2 = """
                - id: ui-chat
                  config:
                    transcriptView: detailed
                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                    - id: moss-b
                      name: ./plugins/moss-b/index.mjs
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v2);

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        String merged = Files.readString(patch);
        assertThat(merged).contains("transcriptView: detailed");
        assertThat(merged).contains("id: moss-b");
        assertThat(merged).contains("    - id: moss-a");
    }

    @Test
    void rejectsOverlayWhenSharedPatchIsMissing() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Files.delete(sharedProfile.resolve("cordis.patch.yml"));

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("共享 profile 缺少 cordis.patch.yml");
    }

    @Test
    void preservesUserCommentsAndOrderWhenSharedUnchanged() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = """
                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                    - id: moss-b
                      name: ./plugins/moss-b/index.mjs
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        String user = """
                # user comment
                - insert:
                    - id: moss-b
                      name: ./plugins/moss-b/index.mjs
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                """;
        Files.writeString(patch, user);

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        String merged = Files.readString(patch);
        assertThat(merged).contains("# user comment");
        assertThat(merged.indexOf("id: moss-b")).isLessThan(merged.indexOf("id: moss-a"));
    }

    @Test
    void appliesSharedUpgradeDespiteCommentDriftFromDsh() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = """
                # comment for chat
                - id: ui-chat
                  config:
                    transcriptView: compact
                - id: session-query-sqlite
                  config:
                    openAt: never
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, """
                - id: ui-chat
                  config:
                    transcriptView: compact
                # comment migrated by DSH
                - id: session-query-sqlite
                  config:
                    openAt: never
                """);

        String v2 = v1.replace("openAt: never", "openAt: first-search");
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v2);

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        assertThat(Files.readString(patch)).contains("openAt: first-search");
    }

    @Test
    void reindentsModifiedTwoSpaceNestedEntry() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = """
                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, """
                - insert:
                  - id: moss-a
                    name: ./plugins/moss-a-custom.mjs
                """);

        String v2 = """
                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                    - id: moss-b
                      name: ./plugins/moss-b/index.mjs
                """;
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v2);

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        String merged = Files.readString(patch);
        assertThat(merged).contains("    - id: moss-a\n      name: ./plugins/moss-a-custom.mjs");
        assertThat(merged).contains("    - id: moss-b\n      name: ./plugins/moss-b/index.mjs");
        assertThat(merged).doesNotContain("\n  - id: moss-a");
    }

    @Test
    void restoresBaselinePermissionsAndReplacesBaselineSymlink() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = "- id: ui-chat\n  config:\n    transcriptView: compact\n";
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path base = overlay.resolve(".moss-cordis-patch.base.yml");
        Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rw-r--r--"));
        new PosixWorkspaceFiles(storage, shared, false).provision(location);
        assertThat(perms(base)).isEqualTo(PosixFilePermissions.fromString("rw-------"));

        Files.delete(base);
        Path elsewhere = tempDir.resolve("elsewhere.yml");
        Files.writeString(elsewhere, "elsewhere");
        Files.createSymbolicLink(base, elsewhere);
        new PosixWorkspaceFiles(storage, shared, false).provision(location);
        assertThat(Files.isSymbolicLink(base)).isFalse();
        assertThat(Files.readString(base)).isEqualTo(v1);
        assertThat(perms(base)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }

    @Test
    void rejectsBaselineOnlyOverlayWhenSharedPatchIsMissing() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Files.delete(sharedProfile.resolve("cordis.patch.yml"));
        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Files.delete(overlay.resolve("cordis.patch.yml"));

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("旧条目或基线");
    }

    @Test
    void failsClosedOnUnparseableUserPatch() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        RuntimeLocation location = location(storage);
        files.provision(location);

        Path patch = location.dshHome().resolve("profiles/moss-web/cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch,
                "  - id: ui-chat\n    config:\n      transcriptView: detailed\n");

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法按条目解析");
    }

    @Test
    void rejectsSingleLineFlowPatchEntries() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path patch = location.dshHome().resolve("profiles/moss-web/cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, "- { id: ui-chat, config: { transcriptView: detailed } }\n");

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法按块式 id 解析");
    }

    @Test
    void rejectsFlowInsertListInPatch() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path patch = location.dshHome().resolve("profiles/moss-web/cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, "- insert: [ { id: moss-a, name: ./a.mjs } ]\n");

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("insert 条目无法解析");
    }

    @Test
    void rejectsMultipleInsertBlocks() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), """
                - insert:
                    - id: moss-a
                      name: ./plugins/moss-a/index.mjs
                - id: ui-chat
                  config:
                    transcriptView: compact
                - insert:
                    - id: moss-b
                      name: ./plugins/moss-b/index.mjs
                """);

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("多个 insert 块");
    }

    @Test
    void rejectsCommentOnlySharedPatch() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), "# just a comment\n");

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法按条目解析");
    }

    @Test
    void treatsSpacedEmptyArrayAsEmptyUserPatch() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        String v1 = "- id: ui-chat\n  config:\n    transcriptView: compact\n";
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v1);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        Files.writeString(patch, "[ ] # empty\n");
        String v2 = v1.replace("transcriptView: compact", "transcriptView: detailed");
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), v2);

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        assertThat(Files.readString(patch)).isEqualTo(v2);
    }

    @Test
    void rejectsOversizedOverlayPatch() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path patch = location.dshHome().resolve("profiles/moss-web/cordis.patch.yml");
        Files.delete(patch);
        String row = "- id: huge\n  padding: " + "x".repeat(1024) + "\n";
        StringBuilder huge = new StringBuilder();
        while (huge.length() <= 4 * 1024 * 1024) {
            huge.append(row);
        }
        Files.writeString(patch, huge);

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("过大");
    }

    @Test
    void rejectsDirectoryPatchBaseline() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path base = location.dshHome().resolve(
                "profiles/moss-web/.moss-cordis-patch.base.yml");
        Files.delete(base);
        Files.createDirectory(base);

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("基线必须是普通文件");
    }

    @Test
    void migratesLegacyCordisPatchSymlinkToWritableCopy() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path overlay = location.dshHome().resolve("profiles/moss-web");
        Path patch = overlay.resolve("cordis.patch.yml");
        Files.delete(patch);
        Files.delete(overlay.resolve(".moss-cordis-patch.base.yml"));
        Files.createSymbolicLink(patch, sharedProfile.resolve("cordis.patch.yml"));
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), "- id: upgraded\n");

        files.provision(location);

        assertThat(Files.isSymbolicLink(patch)).isFalse();
        assertThat(Files.isRegularFile(patch, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(Files.readString(patch)).isEqualTo("- id: upgraded\n");
        assertThat(Files.readString(overlay.resolve(".moss-cordis-patch.base.yml")))
                .isEqualTo("- id: upgraded\n");
    }

    @Test
    void rejectsCordisPatchSymlinkOutsideSharedProfile() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path patch = location.dshHome().resolve("profiles/moss-web/cordis.patch.yml");
        Files.delete(patch);
        Files.createSymbolicLink(patch, tempDir.resolve("elsewhere.yml"));

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("profile overlay 条目异常");
    }

    @Test
    void rejectsCordisPatchDirectoryInOverlay() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path patch = location.dshHome().resolve("profiles/moss-web/cordis.patch.yml");
        Files.delete(patch);
        Files.createDirectory(patch);

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cordis.patch.yml 必须是普通文件");
    }

    @Test
    void rejectsSymlinkedCordisInOverlay() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path cordis = location.dshHome().resolve("profiles/moss-web/cordis.yml");
        Files.delete(cordis);
        Files.createSymbolicLink(cordis, tempDir.resolve("elsewhere.yml"));

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cordis.yml 必须是普通文件");
    }

    @Test
    void rejectsRealEntryInOverlay() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path nodeModules = location.dshHome().resolve("profiles/moss-web/node_modules");
        Files.delete(nodeModules);
        Files.createDirectories(nodeModules);

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("profile overlay 条目异常");
    }

    @Test
    void rejectsProfilesAsRegularFile() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        Files.createDirectories(location.dshHome());
        Files.writeString(location.dshHome().resolve("profiles"), "not a directory");

        assertThatThrownBy(() -> new PosixWorkspaceFiles(storage, shared, false)
                .provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("profiles");
    }

    @Test
    void securesExistingUserEnv() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        RuntimeLocation location = location(storage);
        files.provision(location);
        Path env = location.workspaceRoot().resolve(".env");
        Files.writeString(env, "MY_KEY=value\n");
        Files.setPosixFilePermissions(env, PosixFilePermissions.fromString("rw-r--r--"));

        files.provision(location);

        assertThat(perms(env)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }

    @Test
    void rejectsStorageRootSymlink() throws Exception {
        Path real = tempDir.resolve("real-storage").toAbsolutePath();
        Files.createDirectories(real);
        Path link = tempDir.resolve("storage-link").toAbsolutePath();
        Files.createSymbolicLink(link, real);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                link, tempDir.resolve("dsh-home").toAbsolutePath(), false);

        assertThatThrownBy(() -> files.provision(location(link)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("符号链接");
    }

    @Test
    void rejectsWritableStorageRoot() throws Exception {
        Path storage = tempDir.resolve("storage-writable").toAbsolutePath();
        Files.createDirectories(storage);
        Files.setPosixFilePermissions(storage, PosixFilePermissions.fromString("rwxrwxrwx"));
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                storage, tempDir.resolve("dsh-home").toAbsolutePath(), false);

        assertThatThrownBy(() -> files.provision(location(storage)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("group/other");
    }

    @Test
    void rejectsSymlinkComponent() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path outside = tempDir.resolve("outside").toAbsolutePath();
        Files.createDirectories(storage.resolve("tenants"));
        Files.createDirectories(outside);
        Files.createSymbolicLink(storage.resolve("tenants/t_default"), outside);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                storage, tempDir.resolve("dsh-home").toAbsolutePath(), false);

        assertThatThrownBy(() -> files.provision(location(storage)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("符号链接");
    }

    @Test
    void chownFailureIsFailClosed() throws Exception {
        assumeTrue(((Number) Files.getAttribute(tempDir, "unix:uid")).intValue() != 0,
                "root 下 chown 会成功");
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, true);

        assertThatThrownBy(() -> files.provision(location(storage)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法建立文件隔离");
    }

    @Test
    void rejectsPathOutsideStorageRoot() {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path root = tempDir.resolve("elsewhere/principals/p_1").toAbsolutePath();
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                storage, tempDir.resolve("dsh-home").toAbsolutePath(), false);
        RuntimeLocation location = new RuntimeLocation(
                "t_default", "p_1", "ws_p_1", 30000, root,
                root.resolve("workspace"), root.resolve("sessions"), root.resolve("tmp"),
                root.resolve("home"), root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("越界");
    }

    private static Path createSharedProfile(Path shared, String name) throws Exception {
        Path profile = shared.resolve("profiles").resolve(name);
        Files.createDirectories(profile.resolve("node_modules"));
        Files.createDirectories(profile.resolve("plugins"));
        Files.createDirectories(profile.resolve(".plugin-manager"));
        Files.writeString(profile.resolve("cordis.yml"), "root: {}\n");
        Files.writeString(profile.resolve("cordis.patch.yml"), "[]\n");
        Files.writeString(profile.resolve("package.json"), "{}\n");
        return profile;
    }

    private static void assertOverlay(Path overlay, Path sharedProfile) throws Exception {
        assertThat(Files.isSymbolicLink(overlay)).isFalse();
        assertThat(Files.isDirectory(overlay, LinkOption.NOFOLLOW_LINKS)).isTrue();
        Path cordis = overlay.resolve("cordis.yml");
        assertThat(Files.isSymbolicLink(cordis)).isFalse();
        assertThat(Files.isRegularFile(cordis, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(perms(cordis)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.isWritable(cordis)).isTrue();
        assertThat(Files.isDirectory(
                overlay.resolve(".plugin-manager"), LinkOption.NOFOLLOW_LINKS)).isTrue();
        Path patch = overlay.resolve("cordis.patch.yml");
        assertThat(Files.isSymbolicLink(patch)).isFalse();
        assertThat(Files.isRegularFile(patch, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(perms(patch)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.isWritable(patch)).isTrue();
        assertThat(Files.readString(patch))
                .isEqualTo(Files.readString(sharedProfile.resolve("cordis.patch.yml")));
        Path base = overlay.resolve(".moss-cordis-patch.base.yml");
        assertThat(Files.isRegularFile(base, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(perms(base)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.readString(base))
                .isEqualTo(Files.readString(sharedProfile.resolve("cordis.patch.yml")));
        for (String name : new String[]{"node_modules", "plugins", "package.json"}) {
            Path link = overlay.resolve(name);
            assertThat(Files.isSymbolicLink(link)).isTrue();
            Path target = Files.readSymbolicLink(link);
            Path resolved = target.isAbsolute()
                    ? target.normalize()
                    : link.getParent().resolve(target).normalize();
            assertThat(resolved).isEqualTo(sharedProfile.resolve(name));
        }
    }

    private static RuntimeLocation location(Path storage) {
        Path root = storage.resolve("tenants/t_default/principals/p_1").toAbsolutePath();
        return new RuntimeLocation(
                "t_default", "p_1", "ws_p_1", 30000, root,
                root.resolve("workspace"), root.resolve("sessions"), root.resolve("tmp"),
                root.resolve("home"), root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
    }

    private static java.util.Set<java.nio.file.attribute.PosixFilePermission> perms(Path path)
            throws Exception {
        return Files.getPosixFilePermissions(path);
    }
}
