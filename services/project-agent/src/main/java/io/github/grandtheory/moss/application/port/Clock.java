package io.github.grandtheory.moss.application.port;

import java.time.Instant;

/** 时间来源；测试与审计需要可替换的时钟。 */
@FunctionalInterface
public interface Clock {

    Instant now();

    static Clock system() {
        return Instant::now;
    }
}
