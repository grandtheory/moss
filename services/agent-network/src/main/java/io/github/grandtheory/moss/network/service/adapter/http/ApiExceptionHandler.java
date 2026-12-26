package io.github.grandtheory.moss.network.service.adapter.http;

import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(NetworkException.class)
    public ResponseEntity<ApiModels.ErrorEnvelope> handleNetwork(NetworkException exception,
                                                                  HttpServletRequest request) {
        return response(exception.code(), exception.getMessage(), request);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, IllegalArgumentException.class})
    public ResponseEntity<ApiModels.ErrorEnvelope> handleBadRequest(Exception exception,
                                                                     HttpServletRequest request) {
        return response(NetworkErrorCode.VALIDATION, exception.getMessage(), request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiModels.ErrorEnvelope> handleUnexpected(Exception exception, HttpServletRequest request) {
        log.error("unexpected agent-network error on {} {}", request.getMethod(), request.getRequestURI(), exception);
        return response(NetworkErrorCode.INTERNAL, "internal error", request);
    }

    private static ResponseEntity<ApiModels.ErrorEnvelope> response(NetworkErrorCode code, String message,
                                                                     HttpServletRequest request) {
        HttpStatus status = switch (code) {
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case VALIDATION -> HttpStatus.BAD_REQUEST;
            case UNSUPPORTED -> HttpStatus.UNPROCESSABLE_CONTENT;
            case CONFLICT -> HttpStatus.CONFLICT;
            case UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
            case UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
            case UNKNOWN -> HttpStatus.GATEWAY_TIMEOUT;
            case INTERNAL -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        String correlationId = request.getHeader("X-Correlation-Id");
        boolean retryable = code == NetworkErrorCode.UNAVAILABLE || code == NetworkErrorCode.UNKNOWN;
        return ResponseEntity.status(status).body(new ApiModels.ErrorEnvelope(
                new ApiModels.ErrorDetail(code.wire(), message == null ? code.wire() : message,
                        retryable, correlationId)));
    }
}
