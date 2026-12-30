package io.github.grandtheory.moss.harness;

import io.github.grandtheory.moss.application.port.ConfirmationCodec;
import io.github.grandtheory.moss.domain.ConfirmationResult;
import io.github.grandtheory.moss.domain.ConfirmationTarget;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 确认方案 payload/result 的 Jackson 编解码；只由 harness 装配。 */
public final class JacksonConfirmationCodec implements ConfirmationCodec {

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isEmpty() ? value.asText() : null;
    }

    @Override
    public String encodeTarget(ConfirmationTarget target) {
        ObjectNode node = mapper.createObjectNode();
        put(node, "title", target.title());
        put(node, "description", target.description());
        put(node, "label", target.label());
        put(node, "brief", target.brief());
        put(node, "taskId", target.taskId());
        put(node, "taskRef", target.taskRef());
        put(node, "nodeId", target.nodeId());
        put(node, "projectDir", target.projectDir());
        put(node, "proposedTaskId", target.proposedTaskId());
        put(node, "proposedSessionId", target.proposedSessionId());
        put(node, "requestId", target.requestId());
        put(node, "messageId", target.messageId());
        put(node, "anchorMessageId", target.anchorMessageId());
        put(node, "anchorTurn", target.anchorTurn());
        return mapper.writeValueAsString(node);
    }

    @Override
    public ConfirmationTarget decodeTarget(String json) {
        JsonNode node;
        try {
            node = mapper.readTree(json == null ? "{}" : json);
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("确认方案 payload 不是合法 JSON", failure);
        }
        return new ConfirmationTarget(
                text(node, "title"), text(node, "description"), text(node, "label"),
                text(node, "brief"), text(node, "taskId"), text(node, "taskRef"),
                text(node, "nodeId"), text(node, "projectDir"),
                text(node, "proposedTaskId"), text(node, "proposedSessionId"),
                text(node, "requestId"), text(node, "messageId"),
                text(node, "anchorMessageId"), text(node, "anchorTurn"));
    }

    @Override
    public String encodeResult(ConfirmationResult result) {
        ObjectNode node = mapper.createObjectNode();
        put(node, "taskId", result.taskId());
        put(node, "sessionId", result.sessionId());
        put(node, "assignmentId", result.assignmentId());
        put(node, "projectDir", result.projectDir());
        put(node, "nodeId", result.nodeId());
        put(node, "message", result.message());
        return mapper.writeValueAsString(node);
    }

    @Override
    public ConfirmationResult decodeResult(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        JsonNode node;
        try {
            node = mapper.readTree(json);
        } catch (RuntimeException failure) {
            return null;
        }
        return new ConfirmationResult(
                text(node, "taskId"), text(node, "sessionId"), text(node, "assignmentId"),
                text(node, "projectDir"), text(node, "nodeId"), text(node, "message"));
    }

    private static void put(ObjectNode node, String field, String value) {
        if (value != null) {
            node.put(field, value);
        }
    }
}
