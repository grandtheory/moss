package io.github.grandtheory.moss.network.service.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record OperationDescriptor(
        String name,
        String version,
        String description,
        Map<String, Object> inputSchema,
        Map<String, Object> outputSchema,
        String sideEffect,
        List<String> requiredActions,
        boolean idempotent,
        Long timeoutMs,
        List<String> errors,
        List<String> examples,
        Map<String, Object> metadata) {

    private static final Set<String> SIDE_EFFECTS = Set.of("READ", "WRITE", "EXECUTE");

    public OperationDescriptor {
        name = Checks.text(name, "name");
        if (version != null && version.isBlank()) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "version must not be blank");
        }
        version = version == null ? "v1" : version;
        description = description == null ? "" : description;
        inputSchema = Checks.immutableMap(inputSchema);
        outputSchema = Checks.immutableMap(outputSchema);
        if (sideEffect != null && !SIDE_EFFECTS.contains(sideEffect)) {
            throw new NetworkException(NetworkErrorCode.VALIDATION,
                    "sideEffect must be READ, WRITE, or EXECUTE");
        }
        requiredActions = stringList(requiredActions, "requiredActions", true);
        if (timeoutMs != null && timeoutMs <= 0) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "timeoutMs must be positive");
        }
        errors = stringList(errors, "errors", false);
        examples = stringList(examples, "examples", false);
        metadata = Checks.immutableMap(metadata);
    }

    private static List<String> stringList(List<String> values, String field, boolean nonBlank) {
        if (values == null) {
            return List.of();
        }
        List<String> copy = new ArrayList<>(values.size());
        for (String value : values) {
            if (value == null || (nonBlank && value.isBlank())) {
                throw new NetworkException(NetworkErrorCode.VALIDATION,
                        field + " entries must be " + (nonBlank ? "non-blank " : "") + "strings");
            }
            copy.add(value);
        }
        return List.copyOf(copy);
    }
}
