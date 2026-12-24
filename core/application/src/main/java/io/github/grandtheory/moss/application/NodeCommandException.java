package io.github.grandtheory.moss.application;

/** Node 命令失败/超时/未连接。 */
public final class NodeCommandException extends RuntimeException {

    public static final String OFFLINE = "E_NODE_OFFLINE";
    public static final String TIMEOUT = "E_NODE_TIMEOUT";
    public static final String PROTOCOL = "E_NODE_PROTOCOL";

    private final String code;

    public NodeCommandException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
