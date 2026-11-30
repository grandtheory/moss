package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 决定 DSH 子进程以什么身份启动。 */
public interface DshProcessLauncher {

    Process start(List<String> command, Path cwd, Map<String, String> environment, int osUid)
            throws IOException;
}
