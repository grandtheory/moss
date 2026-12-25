package io.github.grandtheory.moss.network.domain;

import java.util.Collection;
import java.util.Set;

/** 网络层授权动作常量与子集判断；允许 Adapter 追加操作级 action（如 session:create）。 */
public final class AgentActions {

    public static final String DISCOVER = "discover";
    public static final String INSPECT = "inspect";
    public static final String OBSERVE = "observe";
    public static final String MESSAGE = "message";
    public static final String DELEGATE = "delegate";
    public static final String CONTROL = "control";
    public static final String WILDCARD = "*";

    public static final Set<String> STANDARD =
            Set.of(DISCOVER, INSPECT, OBSERVE, MESSAGE, DELEGATE, CONTROL);

    private AgentActions() {
    }

    public static boolean allows(Set<String> effectiveActions, Collection<String> requiredActions) {
        if (effectiveActions == null || effectiveActions.isEmpty()) {
            return requiredActions == null || requiredActions.isEmpty();
        }
        if (effectiveActions.contains(WILDCARD)) {
            return true;
        }
        if (requiredActions == null || requiredActions.isEmpty()) {
            return true;
        }
        return effectiveActions.containsAll(requiredActions);
    }
}
