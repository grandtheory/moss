package io.github.grandtheory.moss.network.service.domain;

public final class NetworkException extends RuntimeException {
    private final NetworkErrorCode code;

    public NetworkException(NetworkErrorCode code, String message) {
        super(message == null ? code.wire() : message);
        this.code = Checks.present(code, "code");
    }

    public NetworkException(NetworkErrorCode code, String message, Throwable cause) {
        super(message == null ? code.wire() : message, cause);
        this.code = Checks.present(code, "code");
    }

    public NetworkErrorCode code() {
        return code;
    }
}
