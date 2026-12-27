package io.github.grandtheory.moss.network.domain;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 不透明资源约束；空 scope 表示该层未限制，非空时请求必须是授予范围的子集。 */
public record ResourceScope(Map<String, Set<String>> constraints) {

    public ResourceScope {
        Map<String, Set<String>> copy = new LinkedHashMap<>();
        if (constraints != null) {
            constraints.forEach((key, values) -> {
                NetworkChecks.text(key, "scope key");
                if (values != null && !values.isEmpty()) {
                    copy.put(key, Set.copyOf(values));
                }
            });
        }
        constraints = Map.copyOf(copy);
    }

    public static ResourceScope empty() {
        return new ResourceScope(Map.of());
    }

    public static ResourceScope of(String key, String value) {
        NetworkChecks.text(key, "scope key");
        NetworkChecks.text(value, "scope value");
        return new ResourceScope(Map.of(key, Set.of(value)));
    }

    /** requested 必须是 this 的子集；空 scope 表示不限制（即全集），受限 scope 不允许无限定的请求。 */
    public boolean allows(ResourceScope requested) {
        if (requested == null || requested.constraints.isEmpty()) {
            return constraints.isEmpty();
        }
        if (constraints.isEmpty()) {
            return true;
        }
        for (Map.Entry<String, Set<String>> entry : requested.constraints.entrySet()) {
            Set<String> allowed = constraints.get(entry.getKey());
            if (allowed == null || !allowed.containsAll(entry.getValue())) {
                return false;
            }
        }
        return true;
    }

    public boolean isSubsetOf(ResourceScope parent) {
        return parent != null && parent.allows(this);
    }
}
