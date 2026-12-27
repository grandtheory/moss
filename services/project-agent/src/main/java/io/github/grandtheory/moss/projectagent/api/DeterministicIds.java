package io.github.grandtheory.moss.projectagent.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 契约要求的确定性 eventId（幂等键；重试/恢复不产生重复事件）。 */
public final class DeterministicIds {

    private DeterministicIds() {
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public static String messageAppendedEventId(String sessionId, String requestId) {
        return "msg_" + sha256Hex(sessionId + "\u0000" + requestId).substring(0, 32);
    }

    public static String turnStartedEventId(String sessionId, String turnId) {
        return "evt_turn_started_" + sha256Hex(sessionId + ":" + turnId).substring(0, 24);
    }

    public static String turnEndedEventId(String sessionId, String turnId) {
        return "evt_turn_ended_" + sha256Hex(sessionId + ":" + turnId).substring(0, 24);
    }

    public static String interruptedTurnEventId(String sessionId, String startedEventId) {
        return "evt_turn_interrupted_"
                + sha256Hex(sessionId + ":" + startedEventId).substring(0, 24);
    }

    public static String artifactEventId(String sessionId, String path) {
        return "evt_art_" + sha256Hex(sessionId + ":" + path).substring(0, 24);
    }

    public static String workerCreatedEventId(String projectId, String sessionId) {
        return "evt-worker-created-"
                + sha256Hex(projectId + ":" + sessionId).substring(0, 24);
    }
}
