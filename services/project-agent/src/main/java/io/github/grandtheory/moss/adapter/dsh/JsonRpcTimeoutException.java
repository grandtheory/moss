package io.github.grandtheory.moss.adapter.dsh;

/** 请求在超时内没有应答。 */
public class JsonRpcTimeoutException extends JsonRpcException {

    public JsonRpcTimeoutException(String method) {
        super("JSON-RPC 请求超时: " + method);
    }
}
