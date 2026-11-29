package io.github.grandtheory.moss.adapter.dsh;

/** JSON-RPC 连接或远端返回的错误。 */
public class JsonRpcException extends RuntimeException {

    public JsonRpcException(String message) {
        super(message);
    }

    public JsonRpcException(int code, String message) {
        super("JSON-RPC " + code + ": " + message);
    }
}
