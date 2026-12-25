package io.github.grandtheory.moss.projectagent.catalog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;

/** 响应 v43 catalog.request：按顶层 sourceRef 过滤 14 个 operation 描述符。 */
public final class CatalogResponder {

    private final SourceRefPolicy policy;
    private final BooleanSupplier available;

    public CatalogResponder(SourceRefPolicy policy, BooleanSupplier available) {
        this.policy = policy;
        this.available = available == null ? () -> true : available;
    }

    public Map<String, Object> respond(Map<String, Object> request) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("v", 1);
        response.put("type", "catalog.response");
        copyIfPresent(request, response, "requestId");
        copyIfPresent(request, response, "connectionId");
        copyIfPresent(request, response, "epoch");
        if (!available.getAsBoolean()) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", "E_UNAVAILABLE");
            error.put("message", "operation catalog unavailable");
            response.put("error", error);
            return response;
        }
        Object rawSourceRef = request.get("sourceRef");
        String sourceRef = rawSourceRef instanceof String text ? text : null;
        var visible = policy.visibleOperations(sourceRef);
        List<Map<String, Object>> operations = new ArrayList<>();
        for (ProjectOperationCatalog.Descriptor descriptor : ProjectOperationCatalog.descriptors()) {
            if (visible.contains(descriptor.name())) {
                operations.add(descriptor.toMap());
            }
        }
        response.put("operations", operations);
        return response;
    }

    private static void copyIfPresent(Map<String, Object> source, Map<String, Object> target,
                                      String key) {
        if (source.containsKey(key)) {
            target.put(key, source.get(key));
        }
    }
}
