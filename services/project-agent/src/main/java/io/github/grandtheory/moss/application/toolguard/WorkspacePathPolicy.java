package io.github.grandtheory.moss.application.toolguard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;

/** 把工具上报的相对路径限制在 Principal workspace 内；realpath 防符号链接逃逸。 */
public final class WorkspacePathPolicy {

    private WorkspacePathPolicy() {
    }

    public static Optional<Path> resolveWithin(Path workspaceRoot, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return Optional.empty();
        }
        Path relative;
        try {
            relative = Path.of(relativePath);
        } catch (InvalidPathException invalid) {
            return Optional.empty();
        }
        if (relative.isAbsolute()) {
            return Optional.empty();
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        // Do not normalize `..` before resolving: `link/../x` must be resolved the
        // way the kernel/DSH resolves it (symlink first, then `..`), otherwise the
        // guard can authorize <ws>/x while the writer reaches a path outside.
        Path candidate = root.resolve(relative);
        try {
            Path realRoot = root.toRealPath();
            Path existing = candidate;
            while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
                existing = existing.getParent();
            }
            if (existing == null) {
                return Optional.empty();
            }
            Path real = existing.toRealPath()
                    .resolve(existing.relativize(candidate))
                    .normalize();
            if (real.equals(realRoot) || !real.startsWith(realRoot)) {
                return Optional.empty();
            }
            return Optional.of(real);
        } catch (IOException failure) {
            return Optional.empty();
        }
    }
}
