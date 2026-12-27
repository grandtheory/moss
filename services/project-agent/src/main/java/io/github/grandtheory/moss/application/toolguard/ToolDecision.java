package io.github.grandtheory.moss.application.toolguard;

/** 授权结果；只有 ALLOW 可以进入 dispatched。 */
public record ToolDecision(
        Outcome outcome,
        String reason,
        String authorizationId,
        String approvalId) {

    public enum Outcome {
        ALLOW,
        DENY,
        ASK
    }

    public static ToolDecision allow(String authorizationId) {
        return new ToolDecision(Outcome.ALLOW, null, authorizationId, null);
    }

    public static ToolDecision deny(String reason) {
        return new ToolDecision(Outcome.DENY, reason, null, null);
    }

    public static ToolDecision ask(String authorizationId, String approvalId) {
        return new ToolDecision(Outcome.ASK, null, authorizationId, approvalId);
    }
}
