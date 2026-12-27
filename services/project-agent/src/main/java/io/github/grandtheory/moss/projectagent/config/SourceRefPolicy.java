package io.github.grandtheory.moss.projectagent.config;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 最小 sourceRef 可见性策略：命中显式 allowlist（或显式 *）返回完整 catalog；
 * 未命中或缺失 sourceRef 返回 defaultOperations。只认网络层注入的顶层 sourceRef。
 */
public final class SourceRefPolicy {

    public static final List<String> DEFAULT_OPERATIONS = List.of(
            "project.list", "project.get", "session.list", "session.get", "todo.list");

    private final boolean allowAll;
    private final Set<String> allowedSourceRefs;
    private final Set<String> defaultOperations;
    private final List<String> allOperations;

    public SourceRefPolicy(boolean allowAll, Collection<String> allowedSourceRefs,
                           Collection<String> defaultOperations, List<String> allOperations) {
        if (allOperations == null || allOperations.isEmpty()) {
            throw new IllegalArgumentException("allOperations 不能为空");
        }
        this.allOperations = List.copyOf(allOperations);
        this.allowAll = allowAll;
        this.allowedSourceRefs = Set.copyOf(allowedSourceRefs == null ? Set.of() : allowedSourceRefs);
        LinkedHashSet<String> defaults = new LinkedHashSet<>();
        for (String op : defaultOperations == null ? List.<String>of() : defaultOperations) {
            String trimmed = op == null ? "" : op.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (!this.allOperations.contains(trimmed)) {
                throw new IllegalArgumentException("defaultOperations 含未知 operation: " + trimmed);
            }
            defaults.add(trimmed);
        }
        this.defaultOperations = Set.copyOf(defaults);
    }

    public static SourceRefPolicy parse(String allowedRaw, String defaultsRaw,
                                        List<String> allOperations) {
        boolean allowAll = false;
        LinkedHashSet<String> allowed = new LinkedHashSet<>();
        if (allowedRaw != null) {
            for (String part : allowedRaw.split(",")) {
                String value = part.trim();
                if (value.isEmpty()) {
                    continue;
                }
                if ("*".equals(value)) {
                    allowAll = true;
                } else {
                    allowed.add(value);
                }
            }
        }
        List<String> defaults;
        if (defaultsRaw == null) {
            defaults = DEFAULT_OPERATIONS;
        } else {
            List<String> parsed = new java.util.ArrayList<>();
            for (String part : defaultsRaw.split(",")) {
                String value = part.trim();
                if (!value.isEmpty()) {
                    parsed.add(value);
                }
            }
            defaults = parsed;
        }
        return new SourceRefPolicy(allowAll, allowed, defaults, allOperations);
    }

    public Set<String> visibleOperations(String sourceRef) {
        if (sourceRef != null && !sourceRef.isBlank()
                && (allowAll || allowedSourceRefs.contains(sourceRef))) {
            return Set.copyOf(allOperations);
        }
        return defaultOperations;
    }

    public boolean isKnown(String operation) {
        return operation != null && allOperations.contains(operation);
    }

    public boolean canInvoke(String sourceRef, String operation) {
        return isKnown(operation) && visibleOperations(sourceRef).contains(operation);
    }

    public List<String> allOperations() {
        return allOperations;
    }

    public boolean allowAll() {
        return allowAll;
    }

    public Set<String> allowedSourceRefs() {
        return allowedSourceRefs;
    }

    public Set<String> defaultOperations() {
        return defaultOperations;
    }
}
