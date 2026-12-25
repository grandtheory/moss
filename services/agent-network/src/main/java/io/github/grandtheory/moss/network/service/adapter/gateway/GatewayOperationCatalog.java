package io.github.grandtheory.moss.network.service.adapter.gateway;

import io.github.grandtheory.moss.network.service.application.port.OperationCatalogGateway;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import io.github.grandtheory.moss.network.service.domain.OperationDescriptor;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class GatewayOperationCatalog implements OperationCatalogGateway {
    private final ConnectionHub hub;
    private final Map<String, PendingRequest> pending = new ConcurrentHashMap<>();

    public GatewayOperationCatalog(ConnectionHub hub) {
        this.hub = hub;
    }

    @Override
    public List<OperationDescriptor> fetch(String agentId, Duration timeout) {
        GatewaySession session = hub.byAgent(agentId)
                .orElseThrow(() -> new NetworkException(NetworkErrorCode.UNAVAILABLE, "target agent offline"));
        String requestId = "catalog-" + UUID.randomUUID();
        if (!hub.isCurrent(session.connectionId(), session.epoch())) {
            throw new NetworkException(NetworkErrorCode.UNAVAILABLE, "target connection is no longer active");
        }
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        pending.put(requestId, new PendingRequest(agentId, session.connectionId(), session.epoch(), future));
        try {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("v", 1);
            frame.put("type", "catalog.request");
            frame.put("requestId", requestId);
            frame.put("connectionId", session.connectionId());
            frame.put("epoch", session.epoch());
            try {
                session.send(frame);
            } catch (IOException exception) {
                throw new NetworkException(NetworkErrorCode.UNAVAILABLE, "target connection write failed");
            }
            Map<String, Object> response = future.get(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
            Object rawError = response.get("error");
            if (rawError != null) {
                throw new NetworkException(NetworkErrorCode.UNSUPPORTED,
                        rawError instanceof Map<?, ?> map && map.get("message") != null
                                ? String.valueOf(map.get("message")) : "operation catalog unavailable");
            }
            Object rawOperations = response.get("operations");
            if (rawOperations == null) {
                throw new NetworkException(NetworkErrorCode.VALIDATION,
                        "catalog.response operations is required");
            }
            if (!(rawOperations instanceof List<?>)) {
                throw new NetworkException(NetworkErrorCode.VALIDATION,
                        "catalog.response operations must be a JSON array");
            }
            List<OperationDescriptor> catalog = new ArrayList<>();
            if (rawOperations instanceof List<?> operations) {
                for (Object item : operations) {
                    if (!(item instanceof Map<?, ?> operation)) {
                        throw new NetworkException(NetworkErrorCode.VALIDATION,
                                "catalog.response operation entries must be JSON objects");
                    }
                    Object name = operation.get("name");
                    if (name == null || String.valueOf(name).isBlank()) {
                        throw new NetworkException(NetworkErrorCode.VALIDATION,
                                "catalog.response operation name is required");
                    }
                    Object description = operation.get("description");
                    Map<String, Object> metadata = new LinkedHashMap<>();
                    if (operation.get("metadata") instanceof Map<?, ?> rawMetadata) {
                        for (Map.Entry<?, ?> entry : rawMetadata.entrySet()) {
                            metadata.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                    } else if (operation.get("metadata") != null) {
                        throw new NetworkException(NetworkErrorCode.VALIDATION,
                                "catalog.response operation metadata must be a JSON object");
                    }
                    catalog.add(new OperationDescriptor(String.valueOf(name),
                            description == null ? "" : String.valueOf(description), metadata));
                }
            }
            return List.copyOf(catalog);
        } catch (TimeoutException exception) {
            throw new NetworkException(NetworkErrorCode.UNKNOWN, "operation catalog request timed out");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new NetworkException(NetworkErrorCode.UNKNOWN, "operation catalog request interrupted");
        } catch (ExecutionException exception) {
            throw new NetworkException(NetworkErrorCode.INTERNAL, "operation catalog request failed");
        } finally {
            pending.remove(requestId);
        }
    }

    public boolean complete(String agentId, String connectionId, long epoch, String requestId,
                            Map<String, Object> response) {
        PendingRequest request = pending.get(requestId);
        if (request == null || !request.agentId().equals(agentId)
                || !request.connectionId().equals(connectionId) || request.epoch() != epoch) {
            return false;
        }
        return request.future().complete(response);
    }

    private record PendingRequest(String agentId, String connectionId, long epoch,
                                  CompletableFuture<Map<String, Object>> future) {
    }
}
