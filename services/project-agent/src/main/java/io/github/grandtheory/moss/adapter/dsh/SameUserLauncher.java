package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 显式 {@code --file-isolation=off} 时使用：保持当前进程 UID。
 *
 * <p>这不是隔离；CLI 必须打印警告，不能把本模式的结果当作文件隔离验收。
 */
public final class SameUserLauncher implements DshProcessLauncher {

    @Override
    public Process start(List<String> command, Path cwd,
                          Map<String, String> environment, int osUid) throws IOException {
        return Launchers.start(command, cwd, environment);
    }
}
