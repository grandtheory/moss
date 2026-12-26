package io.github.grandtheory.moss.network.domain;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Agent 实例拥有的操作契约；网络层只做摘要/路由/过滤，不解释业务 schema。
 * 业务确认/审批不在网络核心：由实例或 Control 的业务逻辑处理。
 */
public record OperationDescriptor(
        String name,
        String version,
        String description,
        Map<String, Object> inputSchema,
        Map<String, Object> outputSchema,
        SideEffect sideEffect,
        Set<String> requiredActions,
        boolean idempotent,
        long timeoutMs,
        List<String> errors,
        List<String> examples,
        OperationVisibility visibility) {

    public OperationDescriptor {
        NetworkChecks.text(name, "name");
        version = version == null || version.isBlank() ? "v1" : version;
        description = description == null ? "" : description;
        inputSchema = inputSchema == null ? Map.of() : Map.copyOf(inputSchema);
        outputSchema = outputSchema == null ? Map.of() : Map.copyOf(outputSchema);
        NetworkChecks.present(sideEffect, "sideEffect");
        requiredActions = requiredActions == null ? Set.of() : Set.copyOf(requiredActions);
        errors = errors == null ? List.of() : List.copyOf(errors);
        examples = examples == null ? List.of() : List.copyOf(examples);
        NetworkChecks.present(visibility, "visibility");
        if (timeoutMs <= 0) {
            timeoutMs = 15_000;
        }
    }

    public static OperationDescriptor simple(
            String name,
            String description,
            SideEffect sideEffect,
            Set<String> requiredActions,
            boolean idempotent) {
        return new OperationDescriptor(name, "v1", description, Map.of(), Map.of(), sideEffect,
                requiredActions, idempotent, 15_000, List.of(), List.of(), OperationVisibility.INSPECT);
    }
}
