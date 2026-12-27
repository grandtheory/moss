package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Set;

/**
 * 把模型路由插件安装到共享、网关所有的插件目录。
 *
 * <p>源码单一来源是 {@code web/src/moss-model-router.mjs}，构建时由 Maven
 * 资源复制到 classpath {@code /dsh/moss-model-router.mjs}。与 Tool Guard 插件
 * 相同：文件 0444、目录 0755，DSH 以 Principal UID 只能读不能改。
 */
final class DshModelRouterPlugin {

    private static final String RESOURCE = "/dsh/moss-model-router.mjs";
    private static final String FILE_NAME = "moss-model-router.mjs";

    private DshModelRouterPlugin() {
    }

    static Path install(Path baseHome) throws IOException {
        Path base = baseHome.toAbsolutePath().normalize();
        Path directory = base.resolve("plugins");
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("插件目录不能是符号链接: " + directory);
        }
        if (Files.exists(directory) && !Files.isDirectory(directory,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("插件目录不是目录: " + directory);
        }
        Files.createDirectories(directory);
        if (!directory.toRealPath().startsWith(base.toRealPath())) {
            throw new IOException("插件目录越界: " + directory);
        }
        Files.setPosixFilePermissions(directory, directoryPermissions());
        Path target = directory.resolve(FILE_NAME);
        byte[] content = resource();
        if (Files.exists(target) && Arrays.equals(Files.readAllBytes(target), content)) {
            Files.setPosixFilePermissions(target, permissions());
            return target;
        }
        Path temporary = Files.createTempFile(directory, "moss-model-router-", ".tmp");
        try {
            Files.write(temporary, content);
            try {
                Files.move(temporary, target,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // 清理失败不能覆盖写入/移动的原始异常
            }
        }
        Files.setPosixFilePermissions(target, permissions());
        return target;
    }

    private static byte[] resource() throws IOException {
        try (InputStream input = DshModelRouterPlugin.class.getResourceAsStream(RESOURCE)) {
            if (input == null) {
                throw new IOException("缺少 DSH 插件资源 " + RESOURCE);
            }
            return input.readAllBytes();
        }
    }

    private static Set<PosixFilePermission> permissions() {
        return PosixFilePermissions.fromString("r--r--r--");
    }

    private static Set<PosixFilePermission> directoryPermissions() {
        return PosixFilePermissions.fromString("rwxr-xr-x");
    }
}
