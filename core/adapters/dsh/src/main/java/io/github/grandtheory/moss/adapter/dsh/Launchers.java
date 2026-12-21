package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** ProcessBuilder 的公共装配；参数逐项传入，command 的形状由调用方决定。 */
final class Launchers {

    private Launchers() {
    }

    static Process start(List<String> command, Path cwd, Map<String, String> environment)
            throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(cwd.toFile());
        builder.environment().clear();
        builder.environment().putAll(environment);
        return builder.start();
    }
}
