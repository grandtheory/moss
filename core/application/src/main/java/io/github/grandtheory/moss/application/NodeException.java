package io.github.grandtheory.moss.application;

/** 节点相关稳定业务错误码。 */
public final class NodeException extends RuntimeException {

    public static final String NOT_FOUND = "E_NODE_NOT_FOUND";
    public static final String OFFLINE = "E_NODE_OFFLINE";
    public static final String INCOMPATIBLE = "E_NODE_INCOMPATIBLE";
    public static final String REVOKED = "E_NODE_REVOKED";
    public static final String UNAVAILABLE = "E_NODE_UNAVAILABLE";
    public static final String BUILTIN = "E_NODE_BUILTIN";
    public static final String BINDING_CONFLICT = "E_NODE_BINDING_CONFLICT";
    public static final String DEFAULT_UNAVAILABLE = "E_DEFAULT_NODE_UNAVAILABLE";
    public static final String ACCESS_DENIED = "E_ACCESS_DENIED";
    public static final String NOT_READY = "E_NODE_HOST_NOT_READY";
    public static final String DIR_INVALID = "E_PROJECT_DIR_INVALID";
    public static final String DIR_ABSOLUTE = "E_PROJECT_DIR_ABSOLUTE";
    public static final String DIR_TRAVERSAL = "E_PROJECT_DIR_TRAVERSAL";
    public static final String DIR_OUTSIDE = "E_PROJECT_DIR_OUTSIDE_HOME";
    public static final String DIR_SYMLINK = "E_PROJECT_DIR_SYMLINK";
    public static final String DIR_NOT_DIRECTORY = "E_PROJECT_DIR_NOT_DIRECTORY";
    public static final String DIR_IN_USE = "E_PROJECT_DIR_IN_USE";
    public static final String DIR_CREATE_FAILED = "E_PROJECT_DIR_CREATE_FAILED";
    public static final String DIR_CONFLICT = "E_PROJECT_DIR_CONFLICT";
    public static final String SESSION_NODE_MISMATCH = "E_SESSION_NODE_MISMATCH";
    public static final String SESSION_TITLE_INVALID = "E_SESSION_TITLE_INVALID";

    private final String code;
    private final String field;

    public NodeException(String code, String message) {
        this(code, message, null);
    }

    public NodeException(String code, String message, String field) {
        super(message);
        this.code = code;
        this.field = field;
    }

    public String code() {
        return code;
    }

    public String field() {
        return field;
    }
}
