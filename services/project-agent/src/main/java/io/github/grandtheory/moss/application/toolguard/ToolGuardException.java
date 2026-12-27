package io.github.grandtheory.moss.application.toolguard;

/** Tool Guard 用例错误；code 是稳定的 E_* 原因。 */
public final class ToolGuardException extends RuntimeException {

    private final String code;

    public ToolGuardException(String code) {
        super(code);
        this.code = code;
    }

    public ToolGuardException(String code, Throwable cause) {
        super(code, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
