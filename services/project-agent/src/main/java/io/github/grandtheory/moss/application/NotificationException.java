package io.github.grandtheory.moss.application;

/** 通知服务的业务拒绝；code 直接映射 Portal 错误码。 */
public final class NotificationException extends RuntimeException {

    private final String code;

    public NotificationException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
