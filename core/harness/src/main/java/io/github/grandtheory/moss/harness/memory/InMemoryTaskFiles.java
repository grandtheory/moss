package io.github.grandtheory.moss.harness.memory;

import io.github.grandtheory.moss.application.port.TaskFiles;

/** 无文件系统模式：Task 目录是运行期产物，不在这里落盘。 */
public final class InMemoryTaskFiles implements TaskFiles {

    @Override
    public void createTaskDirectories(TaskLocation location) {
        // no-op
    }
}
