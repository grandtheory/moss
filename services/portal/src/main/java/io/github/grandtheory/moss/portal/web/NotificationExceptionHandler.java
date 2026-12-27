package io.github.grandtheory.moss.portal.web;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import io.github.grandtheory.moss.application.NotificationException;

/** 通知接口错误体统一为 {"error":"E_..."}。 */
@RestControllerAdvice(assignableTypes = {
        NotificationApiController.class, NotificationDeviceController.class})
public class NotificationExceptionHandler {

    @ExceptionHandler(NotificationException.class)
    public ResponseEntity<Map<String, Object>> handle(NotificationException failure) {
        HttpStatus status = switch (failure.code()) {
            case "E_NOTIFICATIONS_UNSUPPORTED" -> HttpStatus.SERVICE_UNAVAILABLE;
            case "E_ORIGIN_DENIED", "E_FORBIDDEN", "E_NOTIFICATIONS_DISABLED"
                    -> HttpStatus.FORBIDDEN;
            case "E_PAIRING_NOT_FOUND", "E_DEVICE_NOT_FOUND" -> HttpStatus.NOT_FOUND;
            case "E_PAIRING_EXPIRED" -> HttpStatus.GONE;
            case "E_PAIRING_NOT_PENDING", "E_DEVICE_OFFLINE" -> HttpStatus.CONFLICT;
            case "E_DEVICE_UNAUTHORIZED" -> HttpStatus.UNAUTHORIZED;
            case "E_BAD_ARGS" -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", failure.code()));
    }
}
