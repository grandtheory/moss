package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 用 util-linux 的 {@code setpriv} 以 Principal UID 启动 DSH。
 *
 * <p>UID/GID 都用数字，不要求 /etc/passwd 条目；setpriv 缺失或切换失败时
 * 由 ProcessBuilder 抛 IOException，调用方 fail-closed。
 */
public final class SetprivLauncher implements DshProcessLauncher {

    /** 与 v3 的 principal_uid_seq 对齐，防止误用系统低 UID。 */
    static final int MIN_PRINCIPAL_UID = 30000;

    @Override
    public Process start(List<String> command, Path cwd,
                          Map<String, String> environment, int osUid) throws IOException {
        ensureDistinctFromCurrent(osUid);
        try {
            return Launchers.start(wrap(command, osUid), cwd, environment);
        } catch (IOException failure) {
            throw new IOException(
                    "无法建立文件隔离：setpriv 启动失败（uid=" + osUid + "）", failure);
        }
    }

    public static void ensureDistinctFromCurrent(int osUid) throws IOException {
        if (currentUid() == osUid) {
            throw new IllegalArgumentException(
                    "无法建立文件隔离：Principal UID 与网关 UID 相同（" + osUid + "）");
        }
    }

    public static int currentUid() throws IOException {
        Path probe = Files.createTempFile("moss-uid-", ".probe");
        try {
            return ((Number) Files.getAttribute(probe, "unix:uid")).intValue();
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    public static List<String> wrap(List<String> command, int osUid) {
        if (osUid < MIN_PRINCIPAL_UID) {
            throw new IllegalArgumentException(
                    "Principal UID 必须 >= " + MIN_PRINCIPAL_UID + ": " + osUid);
        }
        List<String> wrapped = new ArrayList<>(List.of(
                "setpriv",
                "--reuid=" + osUid,
                "--regid=" + osUid,
                "--clear-groups",
                "--"));
        wrapped.addAll(command);
        return List.copyOf(wrapped);
    }
}
