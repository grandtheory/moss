package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.harness.support.FakeKernelRuntimeFactory;

/** A6：serve 的健康日志格式固定，不输出路径/密钥。 */
class MossServeTest {

    @Test
    void healthLogCarriesStoreRuntimeTurnAndClosingState() {
        Logger serveLogger = (Logger) LoggerFactory.getLogger(MossServe.class);
        Level previous = serveLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        serveLogger.addAppender(appender);
        serveLogger.setLevel(Level.INFO);

        SessionKernelRegistry registry = new SessionKernelRegistry(new FakeKernelRuntimeFactory());
        IdleRuntimeReaper reaper = new IdleRuntimeReaper(
                registry, Duration.ZERO, Duration.ofSeconds(1), Clock.system());
        MossServer server = new MossServer(
                null, null, registry, reaper, () -> true, Duration.ofSeconds(1));
        try {
            MossServe.logHealth(server);

            assertThat(appender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(message -> assertThat(message)
                            .contains("health stores=ok", "runtimes=0", "turns=0", "closing=false"));
        } finally {
            serveLogger.detachAppender(appender);
            serveLogger.setLevel(previous);
            reaper.close();
            registry.close();
        }
    }
}
