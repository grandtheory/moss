package io.github.grandtheory.moss.harness.support;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import io.github.grandtheory.moss.application.port.Clock;

/** 可推进的固定时钟。 */
public final class FixedClock implements Clock {

    private final AtomicReference<Instant> current;

    public FixedClock(Instant start) {
        this.current = new AtomicReference<>(start);
    }

    @Override
    public Instant now() {
        return current.get();
    }

    public void advance(Duration duration) {
        current.updateAndGet(instant -> instant.plus(duration));
    }
}
