package io.github.grandtheory.moss.portal.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import io.github.grandtheory.moss.application.ConfirmationException;
import io.github.grandtheory.moss.application.NodeException;

/** 节点/确认 API 错误体统一为 {"error":"E_...", "fieldError"?: "...", "message"?: "..."}。 */
@RestControllerAdvice(assignableTypes = {NodeApiController.class, LocalSessionApiController.class, LocalFileApiController.class})
public class NodeApiExceptionHandler {

    @ExceptionHandler(NodeException.class)
    public ResponseEntity<Map<String, Object>> handleNode(NodeException failure) {
        int status = switch (failure.code()) {
            case NodeException.NOT_FOUND, "E_SESSION_NOT_FOUND" -> 404;
            case NodeException.ACCESS_DENIED, "E_ORIGIN_DENIED" -> 403;
            case NodeException.OFFLINE, NodeException.INCOMPATIBLE, NodeException.REVOKED,
                    NodeException.UNAVAILABLE, NodeException.DEFAULT_UNAVAILABLE,
                    NodeException.BINDING_CONFLICT, NodeException.SESSION_NODE_MISMATCH,
                    NodeException.NOT_READY, NodeException.DIR_IN_USE,
                    NodeException.DIR_CONFLICT, "local-session/unsupported",
                    "local-session/invalid-request", "E_PATH_ESCAPE" -> 409;
            default -> 400;
        };
        return error(HttpStatus.valueOf(status), failure.code(), failure.field(),
                failure.getMessage());
    }

    @ExceptionHandler(ConfirmationException.class)
    public ResponseEntity<Map<String, Object>> handleConfirmation(ConfirmationException failure) {
        int status = switch (failure.code()) {
            case ConfirmationException.NOT_FOUND -> 404;
            case ConfirmationException.ACCESS_DENIED -> 403;
            case ConfirmationException.BUSY, ConfirmationException.EXPIRED,
                    ConfirmationException.USED, ConfirmationException.TOKEN_INVALID,
                    ConfirmationException.NODE_FIXED -> 409;
            default -> 400;
        };
        return error(HttpStatus.valueOf(status), failure.code(), failure.field(),
                failure.getMessage());
    }

    private static ResponseEntity<Map<String, Object>> error(
            HttpStatus status, String code, String field, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        if (field != null) {
            body.put("fieldError", field);
        }
        if (message != null) {
            body.put("message", message);
        }
        return ResponseEntity.status(status).body(body);
    }
}
