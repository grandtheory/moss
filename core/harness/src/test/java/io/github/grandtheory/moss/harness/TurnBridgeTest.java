package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.dsh.TurnBridge;
import io.github.grandtheory.moss.application.port.TurnResult;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** DSH 事件到 TurnResult 的映射。 */
class TurnBridgeTest {

    @Test
    void completedTurnCarriesTextAndUsage() throws Exception {
        TurnBridge bridge = new TurnBridge();
        CompletableFuture<TurnResult> result = new CompletableFuture<>();
        bridge.begin("t_1", result::complete);

        bridge.onEvent(turnStart(1));
        bridge.onEvent(assistant(1, "hello"));
        bridge.onEvent(turnEnd(1, "completed", null));

        TurnResult value = result.get(1, TimeUnit.SECONDS);
        assertThat(value.status()).isEqualTo(TurnResult.Status.FINISHED);
        assertThat(value.finalText()).isEqualTo("hello");
        assertThat(value.usage().inputTokens()).isEqualTo(3);
        assertThat(value.usage().outputTokens()).isEqualTo(5);
        assertThat(value.error()).isNull();
    }

    @Test
    void errorTurnReadsNestedReasonMessage() throws Exception {
        TurnBridge bridge = new TurnBridge();
        CompletableFuture<TurnResult> result = new CompletableFuture<>();
        bridge.begin("t_1", result::complete);

        bridge.onEvent(turnStart(1));
        bridge.onEvent(turnEnd(1, "error", "boom"));

        TurnResult value = result.get(1, TimeUnit.SECONDS);
        assertThat(value.status()).isEqualTo(TurnResult.Status.FAILED);
        assertThat(value.error()).isEqualTo("boom");
    }

    @Test
    void interruptedAndAbortedKindsMapToTheirStatuses() throws Exception {
        assertThat(resultOf("interrupted", null).status())
                .isEqualTo(TurnResult.Status.INTERRUPTED);
        assertThat(resultOf("aborted", null).status())
                .isEqualTo(TurnResult.Status.ABORTED);
        assertThat(resultOf("max-tokens", null).status())
                .isEqualTo(TurnResult.Status.ABORTED);
    }

    @Test
    void unknownKindFailsClosed() throws Exception {
        TurnResult value = resultOf("something-new", null);
        assertThat(value.status()).isEqualTo(TurnResult.Status.FAILED);
        assertThat(value.error()).contains("something-new");
    }

    @Test
    void stopSettlesInFlightTurnAsStoppedAndIgnoresLateEvents() throws Exception {
        TurnBridge bridge = new TurnBridge();
        CompletableFuture<TurnResult> result = new CompletableFuture<>();
        bridge.begin("t_1", result::complete);
        bridge.onEvent(turnStart(1));

        bridge.stop("user stop");
        bridge.onEvent(turnEnd(1, "completed", null));

        TurnResult value = result.get(1, TimeUnit.SECONDS);
        assertThat(value.status()).isEqualTo(TurnResult.Status.STOPPED);
        assertThat(value.error()).isEqualTo("user stop");
        assertThat(bridge.active()).isFalse();
    }

    @Test
    void stopWithoutInFlightTurnIsNoOp() {
        TurnBridge bridge = new TurnBridge();
        bridge.stop("nothing to stop");
        assertThat(bridge.active()).isFalse();
    }

    @Test
    void duplicateTerminalDoesNotCompleteTwice() throws Exception {
        TurnBridge bridge = new TurnBridge();
        CompletableFuture<TurnResult> result = new CompletableFuture<>();
        bridge.begin("t_1", result::complete);

        bridge.onEvent(turnStart(1));
        bridge.onEvent(turnEnd(1, "completed", null));
        bridge.onEvent(turnEnd(1, "error", "late"));

        assertThat(result.get(1, TimeUnit.SECONDS).status())
                .isEqualTo(TurnResult.Status.FINISHED);
        assertThat(bridge.active()).isFalse();
    }

    @Test
    void lateTerminalFromPreviousTurnDoesNotCompleteTheNextTurn() throws Exception {
        TurnBridge bridge = new TurnBridge();
        CompletableFuture<TurnResult> first = new CompletableFuture<>();
        bridge.begin("t_1", first::complete);
        bridge.onEvent(turnStart(1));
        bridge.onEvent(turnEnd(1, "completed", null));
        assertThat(first.get(1, TimeUnit.SECONDS).succeeded()).isTrue();

        CompletableFuture<TurnResult> second = new CompletableFuture<>();
        bridge.begin("t_2", second::complete);
        // 上一轮的迟到终态：新一轮还没收到 turn/start，不能认领。
        bridge.onEvent(turnEnd(1, "completed", null));
        assertThat(second.isDone()).isFalse();

        bridge.onEvent(turnStart(2));
        bridge.onEvent(assistant(2, "second"));
        bridge.onEvent(turnEnd(2, "completed", null));

        TurnResult value = second.get(1, TimeUnit.SECONDS);
        assertThat(value.succeeded()).isTrue();
        assertThat(value.finalText()).isEqualTo("second");
    }

    @Test
    void terminalFromAnotherTurnIsIgnoredEvenAfterNewTurnStarts() throws Exception {
        TurnBridge bridge = new TurnBridge();
        CompletableFuture<TurnResult> first = new CompletableFuture<>();
        bridge.begin("t_1", first::complete);
        bridge.onEvent(turnStart(1));
        bridge.onEvent(turnEnd(1, "completed", null));
        first.get(1, TimeUnit.SECONDS);

        CompletableFuture<TurnResult> second = new CompletableFuture<>();
        bridge.begin("t_2", second::complete);
        bridge.onEvent(turnStart(2));
        // resume 重放的旧轮终态：轮次号不同，不能收口新一轮。
        bridge.onEvent(turnEnd(1, "interrupted", null));
        assertThat(second.isDone()).isFalse();

        bridge.onEvent(assistant(2, "second"));
        bridge.onEvent(turnEnd(2, "completed", null));
        assertThat(second.get(1, TimeUnit.SECONDS).finalText()).isEqualTo("second");
    }

    @Test
    void terminalWithoutTurnNumberIsIgnored() throws Exception {
        TurnBridge bridge = new TurnBridge();
        CompletableFuture<TurnResult> result = new CompletableFuture<>();
        bridge.begin("t_1", result::complete);
        bridge.onEvent(turnStart(1));
        bridge.onEvent(turnEnd(-1, "completed", null));

        assertThat(result.isDone()).isFalse();
    }

    @Test
    void resetAllowsANewTurnOnTheSameBridge() throws Exception {
        TurnBridge bridge = new TurnBridge();
        CompletableFuture<TurnResult> first = new CompletableFuture<>();
        bridge.begin("t_1", first::complete);
        bridge.reset();

        CompletableFuture<TurnResult> second = new CompletableFuture<>();
        bridge.begin("t_2", second::complete);
        bridge.onEvent(turnStart(1));
        bridge.onEvent(turnEnd(1, "completed", null));

        assertThat(second.get(1, TimeUnit.SECONDS).succeeded()).isTrue();
        assertThat(first.isDone()).isFalse();
    }

    private static TurnResult resultOf(String kind, String message) throws Exception {
        TurnBridge bridge = new TurnBridge();
        CompletableFuture<TurnResult> result = new CompletableFuture<>();
        bridge.begin("t_1", result::complete);
        bridge.onEvent(turnStart(1));
        bridge.onEvent(turnEnd(1, kind, message));
        return result.get(1, TimeUnit.SECONDS);
    }

    private static JsonNode turnStart(long turn) {
        ObjectNode event = JsonNodeFactory.instance.objectNode();
        event.put("type", "turn/start");
        event.putObject("data").put("turn", turn);
        return event;
    }

    private static JsonNode assistant(long turn, String text) {
        ObjectNode event = JsonNodeFactory.instance.objectNode();
        event.put("type", "assistant/message");
        ObjectNode data = event.putObject("data");
        data.put("turn", turn);
        ObjectNode message = data.putObject("message");
        ObjectNode block = message.putArray("content").addObject();
        block.put("type", "text");
        block.put("text", text);
        ObjectNode usage = data.putObject("usage");
        usage.put("inputTokens", 3);
        usage.put("outputTokens", 5);
        return event;
    }

    private static JsonNode turnEnd(long turn, String kind, String message) {
        ObjectNode event = JsonNodeFactory.instance.objectNode();
        event.put("type", "turn/end");
        ObjectNode data = event.putObject("data");
        data.put("turn", turn);
        ObjectNode reason = data.putObject("reason");
        reason.put("kind", kind);
        if (message != null) {
            reason.putObject("error").put("message", message);
        }
        return event;
    }
}
