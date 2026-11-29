package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/** 本机 DSH 的启动策略：解析归属路径、建目录、写 patch、起子进程。 */
public final class DshRuntimeFactory implements KernelRuntimeFactory {

    private final DshSettings settings;
    private final RuntimeLocationLookup locations;

    public DshRuntimeFactory(DshSettings settings, RuntimeLocationLookup locations) {
        this.settings = settings;
        this.locations = locations;
    }

    @Override
    public KernelRuntime start(String sessionId) {
        RuntimeLocation location = locations.locate(sessionId)
                .orElseThrow(() -> new IllegalStateException(
                        "找不到 Runtime 路径（会话不存在或归属已停用）: " + sessionId));
        try {
            // v2 只建目录；UID、mode、chown 属于 v4 的文件系统适配器。
            Files.createDirectories(location.workspaceRoot());
            Files.createDirectories(location.sessionsRoot());
            Files.createDirectories(location.tmpRoot());
            Files.createDirectories(location.sessionsRoot().getParent().resolve("storages"));
            Files.createDirectories(location.patchFile().getParent());
            writeSessionPatch(location);
            return new DshKernelRuntime(DshRuntime.start(settings, location, sessionId));
        } catch (IOException failure) {
            throw new IllegalStateException("启动 DSH 失败: " + sessionId, failure);
        }
    }

    /**
     * 覆盖 DSH 的 sessions root 与共享 KV 存储根；profile、provider 等沿用共享 DSH_HOME。
     * 行 id 对应 dsh-base / moss-poc；其它 profile 的行 id 不同，见技术设计的限制说明。
     * 内容固定，重复写幂等；原子替换避免并发启动读到半截文件。
     */
    private static void writeSessionPatch(RuntimeLocation location) throws IOException {
        Path patch = location.patchFile();
        String sessions = quote(location.sessionsRoot().toAbsolutePath().normalize());
        String storages = quote(location.sessionsRoot().getParent()
                .resolve("storages").toAbsolutePath().normalize());
        String content = "- id: session-persistence-jsonl\n"
                + "  config:\n"
                + "    root: '" + sessions + "'\n"
                + "- id: storage-json\n"
                + "  config:\n"
                + "    root: '" + storages + "'\n";
        if (Files.exists(patch) && content.equals(Files.readString(patch, StandardCharsets.UTF_8))) {
            return;
        }
        Path temp = Files.createTempFile(patch.getParent(), "session-root-", ".tmp");
        Files.writeString(temp, content, StandardCharsets.UTF_8,
                StandardOpenOption.TRUNCATE_EXISTING);
        try {
            Files.move(temp, patch,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temp, patch, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 清理失败不能覆盖 move 的原始异常
            }
        }
    }

    private static String quote(Path path) {
        return path.toString().replace("'", "''");
    }
}
