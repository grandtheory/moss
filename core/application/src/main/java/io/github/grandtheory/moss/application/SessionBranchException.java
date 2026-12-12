package io.github.grandtheory.moss.application;

/** 分支门禁 / link 的业务拒绝；code 直接映射 Control 错误码。 */
public final class SessionBranchException extends RuntimeException {

    private final String code;

    public SessionBranchException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
