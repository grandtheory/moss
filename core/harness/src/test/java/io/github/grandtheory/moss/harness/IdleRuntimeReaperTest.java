package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.harness.support.FakeKernelRuntimeFactory;
import io.github.grandtheory.moss.harness.support.FixedClock;

/** T3：回收器只调用注册表的 idle 回收，不自己遍历/关闭 Runtime。 */
class IdleRuntimeReaperTest {

    @Test
    void tickClosesIdleRuntimeAndNextTurnStartsANewOne() {
        FixedClock clock = new FixedClock(Instant.parse("2026-11-30T00:00:00Z"));
        FakeKernelRuntimeFactory factory = new FakeKernelRuntimeFactory();
        SessionKernelRegistry registry = new SessionKernelRegistry(factory, clock);
        IdleRuntimeReaper reaper = new IdleRuntimeReaper(
                registry, Duration.ofMinutes(1), Duration.ofSeconds(10), clock);
        try {
            registry.prompt(prompt("s_1"));
            clock.advance(Duration.ofMinutes(2));

            assertThat(reaper.tick()).isEqualTo(1);
            assertThat(factory.lastStarted().shutDown()).isTrue();
            assertThat(registry.activeRuntimes()).isZero();

            registry.prompt(prompt("s_1"));
            assertThat(factory.started()).hasSize(2);
        } finally {
            reaper.close();
            registry.close();
        }
    }

    @Test
    void tickLogsReapedSession() {
        Logger registryLogger = (Logger) LoggerFactory.getLogger(SessionKernelRegistry.class);
        Level previous = registryLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        registryLogger.addAppender(appender);
        registryLogger.setLevel(Level.INFO);
        FixedClock clock = new FixedClock(Instant.parse("2026-11-30T00:00:00Z"));
        FakeKernelRuntimeFactory factory = new FakeKernelRuntimeFactory();
        SessionKernelRegistry registry = new SessionKernelRegistry(factory, clock);
        IdleRuntimeReaper reaper = new IdleRuntimeReaper(
                registry, Duration.ofMinutes(1), Duration.ofSeconds(10), clock);
        try {
            registry.prompt(prompt("s_log"));
            clock.advance(Duration.ofMinutes(2));
            reaper.tick();

            assertThat(appender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(message -> assertThat(message)
                            .contains("runtime reaped session=s_log"));
        } finally {
            registryLogger.detachAppender(appender);
            registryLogger.setLevel(previous);
            reaper.close();
            registry.close();
        }
    }

    @Test
    void zeroTimeoutDisablesReaping() {
        FixedClock clock = new FixedClock(Instant.parse("2026-11-30T00:00:00Z"));
        FakeKernelRuntimeFactory factory = new FakeKernelRuntimeFactory();
        SessionKernelRegistry registry = new SessionKernelRegistry(factory, clock);
        IdleRuntimeReaper reaper = new IdleRuntimeReaper(
                registry, Duration.ZERO, Duration.ofSeconds(10), clock);
        try {
            registry.prompt(prompt("s_1"));
            clock.advance(Duration.ofDays(1));

            assertThat(reaper.tick()).isZero();
            assertThat(registry.activeRuntimes()).isEqualTo(1);
        } finally {
            reaper.close();
            registry.close();
        }
    }

    @Test
    void closeIsIdempotent() {
        IdleRuntimeReaper reaper = new IdleRuntimeReaper(
                new SessionKernelRegistry(sessionId -> new FakeKernelRuntimeFactory().start(sessionId)),
                Duration.ofMinutes(1), Duration.ofSeconds(10), new FixedClock(Instant.now()));
        reaper.close();
        reaper.close();
    }

    private static KernelPort.Prompt prompt(String sessionId) {
        return new KernelPort.Prompt("t_1", sessionId, "main@p_1", "hello", result -> {
        });
    }
}
