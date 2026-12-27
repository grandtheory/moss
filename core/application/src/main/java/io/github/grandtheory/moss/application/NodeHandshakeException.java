package io.github.grandtheory.moss.application;

/** node.hello 被拒的稳定错误；携带最低版本便于节点提示升级。 */
public final class NodeHandshakeException extends RuntimeException {

    public static final String HELLO_INVALID = "E_HELLO_INVALID";
    public static final String PAIRING_INVALID = "E_PAIRING_INVALID";
    public static final String TOKEN_INVALID = "E_TOKEN_INVALID";
    public static final String REVOKED = "E_NODE_REVOKED";
    public static final String VERSION_INCOMPATIBLE = "E_VERSION_INCOMPATIBLE";
    public static final String PROTOCOL_UNSUPPORTED = "E_PROTOCOL_UNSUPPORTED";
    public static final String RATE_LIMITED = "E_RATE_LIMITED";
    public static final String BINDING_CONFLICT = "E_NODE_BINDING_CONFLICT";
    public static final String INTERNAL = "E_INTERNAL";

    private final String code;
    private final String minAgentVersion;
    private final String minDshVersion;

    public NodeHandshakeException(String code, String message) {
        this(code, message, null, null);
    }

    public NodeHandshakeException(String code, String message, String minAgentVersion,
                                  String minDshVersion) {
        super(message);
        this.code = code;
        this.minAgentVersion = minAgentVersion;
        this.minDshVersion = minDshVersion;
    }

    public String code() {
        return code;
    }

    public String minAgentVersion() {
        return minAgentVersion;
    }

    public String minDshVersion() {
        return minDshVersion;
    }
}
