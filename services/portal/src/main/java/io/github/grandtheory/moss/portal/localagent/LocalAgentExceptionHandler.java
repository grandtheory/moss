package io.github.grandtheory.moss.portal.localagent;

import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** 本地 Agent BFF 统一 JSON 错误体：{"error":{code,message,retryable}}。 */
@RestControllerAdvice(assignableTypes = LocalAgentApiController.class)
public class LocalAgentExceptionHandler {

    @ExceptionHandler(LocalAgentException.class)
    public ResponseEntity<Map<String, Object>> handle(LocalAgentException failure) {
        LocalAgentErrorCode code = failure.code();
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code.wire());
        error.put("message", failure.getMessage() == null ? code.wire() : failure.getMessage());
        error.put("retryable", failure.isRetryable());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.putAll(failure.extra());
        return ResponseEntity.status(code.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store")
                .body(body);
    }

    @ExceptionHandler({
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, Object>> badRequest(Exception failure) {
        LocalAgentException mapped = LocalAgentException.validation("请求参数不合法");
        return handle(mapped);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> unexpected(Exception failure,
                                                          HttpServletResponse response) {
        // SSE 连接在异步派发阶段断开时响应已是 text/event-stream/已提交，
        // 不能再写入 JSON 错误体（否则 Spring 会记录 HttpMessageNotWritableException）。
        String contentType = response.getContentType();
        if (response.isCommitted()
                || (contentType != null
                    && contentType.toLowerCase(java.util.Locale.ROOT)
                        .startsWith(MediaType.TEXT_EVENT_STREAM_VALUE))) {
            return null;
        }
        return handle(new LocalAgentException(
                LocalAgentErrorCode.INTERNAL, "本地 Agent 内部错误"));
    }
}
