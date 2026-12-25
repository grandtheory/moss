package io.github.grandtheory.moss.network.service.adapter.gateway;

import io.github.grandtheory.moss.network.service.application.port.AgentTransport;
import io.github.grandtheory.moss.network.service.domain.CommandFrame;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import io.github.grandtheory.moss.network.service.domain.ResultNotice;
import io.github.grandtheory.moss.network.service.domain.RouteTarget;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class GatewayAgentTransport implements AgentTransport {
    private final ConnectionHub hub;

    public GatewayAgentTransport(ConnectionHub hub) {
        this.hub = hub;
    }

    @Override
    public Optional<RouteTarget> resolve(String agentId) {
        return hub.byAgent(agentId)
                .map(session -> new RouteTarget(session.connectionId(), session.epoch()));
    }

    @Override
    public void send(CommandFrame frame, RouteTarget target) {
        GatewaySession session = hub.byConnection(target.connectionId())
                .filter(current -> current.epoch() == target.epoch())
                .filter(current -> hub.isCurrent(target.connectionId(), target.epoch()))
                .orElseThrow(() -> new NetworkException(NetworkErrorCode.UNAVAILABLE,
                        "target connection is no longer active"));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("v", 1);
        payload.put("type", "command");
        payload.put("commandId", frame.commandId());
        putIfPresent(payload, "correlationId", frame.correlationId());
        putIfPresent(payload, "idempotencyKey", frame.idempotencyKey());
        putIfPresent(payload, "sourceRef", frame.sourceRef());
        putIfPresent(payload, "sourceAgentId", frame.sourceAgentId());
        payload.put("targetAgentId", frame.targetAgentId());
        payload.put("operation", frame.operation());
        payload.put("args", frame.args());
        payload.put("headers", frame.headers());
        if (frame.deadlineAt() != null) {
            payload.put("deadlineAt", frame.deadlineAt().toString());
        }
        payload.put("connectionId", session.connectionId());
        payload.put("epoch", session.epoch());
        try {
            session.send(payload);
        } catch (IOException exception) {
            throw new NetworkException(NetworkErrorCode.UNAVAILABLE, "target connection write failed");
        }
    }

    @Override
    public void deliverResultToSource(String sourceAgentId, ResultNotice notice) {
        hub.byAgent(sourceAgentId).ifPresent(session -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("v", 1);
            payload.put("type", "command.result");
            putIfPresent(payload, "resultId", notice.resultId());
            if (notice.commandIds().size() == 1) {
                payload.put("commandId", notice.commandIds().get(0));
            }
            if (!notice.commandIds().isEmpty()) {
                payload.put("commandIds", List.copyOf(notice.commandIds()));
            }
            putIfPresent(payload, "correlationId", notice.correlationId());
            payload.put("result", notice.result());
            if (notice.errorCode() != null) {
                Map<String, Object> error = new LinkedHashMap<>();
                error.put("code", notice.errorCode());
                error.put("message", notice.errorMessage() == null ? notice.errorCode() : notice.errorMessage());
                payload.put("error", error);
            }
            payload.put("connectionId", session.connectionId());
            payload.put("epoch", session.epoch());
            try {
                session.send(payload);
            } catch (Exception ignored) {
                // source may be offline or reconnecting; command metadata is already updated
            }
        });
    }

    private static void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }
}
