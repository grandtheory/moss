package io.github.grandtheory.moss.application.port;

import java.util.Map;

/** 单条节点连接的原始帧传输；由 Portal WebSocket 适配。 */
public interface NodeTransport {

    void send(Map<String, Object> frame);

    void close(int code, String reason);
}
