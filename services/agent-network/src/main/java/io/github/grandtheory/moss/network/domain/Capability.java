package io.github.grandtheory.moss.network.domain;

public record Capability(
        String id,
        String description,
        OperationVisibility visibility) {

    public Capability {
        NetworkChecks.text(id, "id");
        description = description == null ? "" : description;
        NetworkChecks.present(visibility, "visibility");
    }
}
