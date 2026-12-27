package io.github.grandtheory.moss.projectagent.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import cn.grandtheory.lattice.sdk.node.CommandReply;

/** 并发窗口等待者返回的 reply 必须剥离业务 afterResult，保留完整结果/错误信封。 */
class CommandDispatcherInternalTest {

    @Test
    void withoutAfterResultStripsOnlyBusinessAfterResult() {
        AtomicInteger calls = new AtomicInteger();
        CommandReply success = CommandReply
                .success(Map.of("accepted", true, "result", Map.of("x", 1)))
                .withAfterResult(calls::incrementAndGet);
        CommandReply stripped = CommandDispatcher.withoutAfterResult(success);
        assertThat(stripped.afterResult()).isNull();
        assertThat(stripped.result()).isEqualTo(success.result());

        CommandReply failure = CommandReply
                .failure("E_VALIDATION", "bad", true, Map.of("accepted", false))
                .withAfterResult(calls::incrementAndGet);
        CommandReply strippedFailure = CommandDispatcher.withoutAfterResult(failure);
        assertThat(strippedFailure.afterResult()).isNull();
        assertThat(strippedFailure.error())
                .containsEntry("code", "E_VALIDATION")
                .containsEntry("retryable", true);
        assertThat(strippedFailure.result()).isEqualTo(failure.result());
        assertThat(calls).hasValue(0);
    }
}
