package io.github.grandtheory.moss.network.service.domain;

import java.util.Map;

public record OperationDescriptor(String name, String description, Map<String, Object> metadata) {
    public OperationDescriptor {
        name = Checks.text(name, "name");
        description = description == null ? "" : description;
        metadata = Checks.immutableMap(metadata);
    }
}
