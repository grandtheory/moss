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

/** 把 Tool Guard 的 DSH 插件资源安装到共享、网关所有的插件目录。 */
final class DshToolGuardPlugin {

    private static final String RESOURCE = "/dsh/moss-tool-guard.mjs";
    private static final String FILE_NAME = "moss-tool-guard.mjs";

    private DshToolGuardPlugin() {
    }

    /**
     * 插件放在共享 {@code baseHome/plugins}，而不是 Principal 私有的 DSH_HOME：
     * Principal 对自己的 DSH_HOME 有写权限，放在那里它就能改写插件绕过 Guard。
     * 文件 0444、目录 0755，DSH 以 Principal UID 读取，但不能修改。
     */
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
        Path temporary = Files.createTempFile(directory, "moss-tool-guard-", ".tmp");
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
        try (InputStream input = DshToolGuardPlugin.class.getResourceAsStream(RESOURCE)) {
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
