package io.github.grandtheory.moss.network.service.adapter.gateway;

import io.github.grandtheory.moss.network.service.application.port.OperationCatalogGateway;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import io.github.grandtheory.moss.network.service.domain.OperationDescriptor;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class GatewayOperationCatalog implements OperationCatalogGateway {
    private static final Set<String> SIDE_EFFECTS = Set.of("READ", "WRITE", "EXECUTE");

    private final ConnectionHub hub;
    private final Map<String, PendingRequest> pending = new ConcurrentHashMap<>();

    public GatewayOperationCatalog(ConnectionHub hub) {
        this.hub = hub;
    }

    @Override
    public List<OperationDescriptor> fetch(String agentId, Duration timeout, String sourceRef) {
        if (sourceRef == null || sourceRef.isBlank()) {
            throw validation("sourceRef is required");
        }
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
            frame.put("sourceRef", sourceRef);
            try {
                session.send(frame);
            } catch (IOException | RuntimeException exception) {
                throw new NetworkException(NetworkErrorCode.UNAVAILABLE,
                        "target connection write failed", exception);
            }
            Map<String, Object> response = future.get(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
            Object rawError = response.get("error");
            if (rawError != null) {
                throw catalogError(rawError);
            }
            Object rawOperations = response.get("operations");
            if (rawOperations == null) {
                throw validation("catalog.response operations is required");
            }
            if (!(rawOperations instanceof List<?> operations)) {
                throw validation("catalog.response operations must be a JSON array");
            }
            List<OperationDescriptor> catalog = parseOperations(operations);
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

    private static List<OperationDescriptor> parseOperations(List<?> rawOperations) {
        List<OperationDescriptor> catalog = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Object item : rawOperations) {
            if (!(item instanceof Map<?, ?> operation)) {
                throw validation("catalog.response operation entries must be JSON objects");
            }
            String name = requiredString(operation, "name");
            if (!names.add(name)) {
                throw validation("catalog.response operation names must be unique: " + name);
            }
            String version = stringField(operation, "version");
            if (version != null && version.isBlank()) {
                throw validation("catalog.response operation version must not be blank");
            }
            String description = stringField(operation, "description");
            String sideEffect = stringField(operation, "sideEffect");
            if (sideEffect != null && !SIDE_EFFECTS.contains(sideEffect)) {
                throw validation("catalog.response operation sideEffect must be READ, WRITE, or EXECUTE");
            }
            catalog.add(new OperationDescriptor(
                    name,
                    version,
                    description,
                    mapField(operation, "inputSchema"),
                    mapField(operation, "outputSchema"),
                    sideEffect,
                    stringListField(operation, "requiredActions", true),
                    booleanField(operation, "idempotent"),
                    positiveLongField(operation, "timeoutMs"),
                    stringListField(operation, "errors", false),
                    stringListField(operation, "examples", false),
                    mapField(operation, "metadata")));
        }
        return catalog;
    }

    private static String requiredString(Map<?, ?> operation, String field) {
        Object value = operation.get(field);
        if (!(value instanceof String string) || string.isBlank()) {
            throw validation("catalog.response operation " + field + " is required");
        }
        return string;
    }

    private static String stringField(Map<?, ?> operation, String field) {
        if (!operation.containsKey(field) || operation.get(field) == null) {
            return null;
        }
        Object value = operation.get(field);
        if (!(value instanceof String string)) {
            throw validation("catalog.response operation " + field + " must be a string");
        }
        return string;
    }

    private static Map<String, Object> mapField(Map<?, ?> operation, String field) {
        if (!operation.containsKey(field) || operation.get(field) == null) {
            return null;
        }
        Object value = operation.get(field);
        if (!(value instanceof Map<?, ?> raw)) {
            throw validation("catalog.response operation " + field + " must be a JSON object");
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    private static List<String> stringListField(Map<?, ?> operation, String field, boolean nonBlank) {
        if (!operation.containsKey(field) || operation.get(field) == null) {
            return List.of();
        }
        Object value = operation.get(field);
        if (!(value instanceof List<?> raw)) {
            throw validation("catalog.response operation " + field + " must be a JSON array");
        }
        List<String> result = new ArrayList<>();
        for (Object item : raw) {
            if (!(item instanceof String string) || (nonBlank && string.isBlank())) {
                throw validation("catalog.response operation " + field
                        + (nonBlank ? " entries must be non-blank strings" : " entries must be strings"));
            }
            result.add(string);
        }
        return result;
    }

    private static boolean booleanField(Map<?, ?> operation, String field) {
        if (!operation.containsKey(field) || operation.get(field) == null) {
            return false;
        }
        Object value = operation.get(field);
        if (!(value instanceof Boolean bool)) {
            throw validation("catalog.response operation " + field + " must be a boolean");
        }
        return bool;
    }

    private static Long positiveLongField(Map<?, ?> operation, String field) {
        if (!operation.containsKey(field) || operation.get(field) == null) {
            return null;
        }
        Object value = operation.get(field);
        if (!(value instanceof Integer || value instanceof Long)) {
            throw validation("catalog.response operation " + field + " must be a positive integer");
        }
        long number = ((Number) value).longValue();
        if (number <= 0) {
            throw validation("catalog.response operation " + field + " must be positive");
        }
        return number;
    }

    private static NetworkException validation(String message) {
        return new NetworkException(NetworkErrorCode.VALIDATION, message);
    }

    private static NetworkException catalogError(Object rawError) {
        if (!(rawError instanceof Map<?, ?> error)) {
            throw validation("catalog.response error must be a JSON object");
        }
        Object rawMessage = error.get("message");
        if (rawMessage != null && !(rawMessage instanceof String)) {
            throw validation("catalog.response error.message must be a string");
        }
        Object rawCode = error.get("code");
        if (rawCode != null && !(rawCode instanceof String)) {
            throw validation("catalog.response error.code must be a string");
        }
        String message = rawMessage instanceof String text && !text.isBlank()
                ? text : "operation catalog unavailable";
        return new NetworkException(NetworkErrorCode.UNSUPPORTED, message);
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
