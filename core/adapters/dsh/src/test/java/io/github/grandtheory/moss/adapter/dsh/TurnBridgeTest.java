package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnObserver;
import io.github.grandtheory.moss.application.port.TurnResult;

/** 事件投影：会话日志原样交给观察者，终态仍由本轮事件收口。 */
class TurnBridgeTest {

    @Test
    void forwardsCurrentTurnEventsIncludingReasoningAndToolCalls() {
        TurnBridge bridge = new TurnBridge();
        List<TurnEvent> events = new ArrayList<>();
        List<TurnResult> results = new ArrayList<>();
        bridge.begin("t_1", new TurnObserver() {
            @Override
            public void onFinished(TurnResult result) {
                results.add(result);
            }

            @Override
            public void onEvent(TurnEvent event) {
                events.add(event);
            }
        });

        bridge.onEvent(event("turn/start", turn(1)));
        bridge.onEvent(event("step/start", turn(1)));
        ObjectNode assistant = turn(1);
        ObjectNode message = assistant.putObject("message");
        message.put("role", "assistant");
        ArrayNode content = message.putArray("content");
        ObjectNode reasoning = content.addObject();
        reasoning.put("type", "reasoning");
        reasoning.put("text", "thinking");
        ObjectNode text = content.addObject();
        text.put("type", "text");
        text.put("text", "hello");
        bridge.onEvent(event("assistant/message", assistant));

        ObjectNode tool = turn(1);
        tool.put("callId", "call_1");
        tool.put("name", "bash");
        bridge.onEvent(event("tool/call", tool));

        ObjectNode toolResult = turn(1);
        toolResult.putObject("message").putArray("content").addObject()
                .put("text", "ok");
        bridge.onEvent(event("tool/result", toolResult));

        ObjectNode end = turn(1);
        end.putObject("reason").put("kind", "completed");
        bridge.onEvent(event("turn/end", end));

        assertThat(events).extracting(TurnEvent::type)
                .containsExactly("turn/start", "step/start", "assistant/message",
                        "tool/call", "tool/result", "turn/end");
        assertThat(events).allSatisfy(event ->
                assertThat(JsonMapper.builder().build().readTree(event.json())
                        .path("type").asText()).isEqualTo(event.type()));
        assertThat(results).hasSize(1);
        assertThat(results.getFirst().status()).isEqualTo(TurnResult.Status.FINISHED);
        assertThat(results.getFirst().finalText()).isEqualTo("hello");
    }

    @Test
    void forwardsEveryEventWhileTheObserverIsActive() {
        TurnBridge bridge = new TurnBridge();
        List<TurnEvent> events = new ArrayList<>();
        bridge.begin("t_2", new TurnObserver() {
            @Override
            public void onFinished(TurnResult result) {
            }

            @Override
            public void onEvent(TurnEvent event) {
                events.add(event);
            }
        });

        // resume 重放和本轮事件都原样交给渠道；去重由渠道按 seq 负责。
        bridge.onEvent(event("assistant/message", assistant(7, "old")));
        bridge.onEvent(event("turn/start", turn(2)));
        bridge.onEvent(event("assistant/message", assistant(1, "older")));
        bridge.onEvent(event("assistant/message", assistant(2, "new")));

        assertThat(events).extracting(TurnEvent::type)
                .containsExactly("assistant/message", "turn/start",
                        "assistant/message", "assistant/message");
        assertThat(events.getLast().json()).contains("\"text\":\"new\"");
    }

    private static JsonNode event(String type, ObjectNode data) {
        ObjectNode event = JsonNodeFactory.instance.objectNode();
        event.put("type", type);
        event.set("data", data);
        return event;
    }

    private static ObjectNode turn(long turn) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put("turn", turn);
        return data;
    }

    private static ObjectNode assistant(long turn, String text) {
        ObjectNode data = turn(turn);
        ObjectNode message = data.putObject("message");
        message.put("role", "assistant");
        message.putArray("content").addObject()
                .put("type", "text")
                .put("text", text);
        return data;
    }
}
