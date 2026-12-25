package io.github.grandtheory.moss.projectagent.gateway;

import java.util.Map;

/** EventPublisher 发送 event 帧的出站端口；由 GatewayClient 实现。 */
public interface GatewayOutbound {

    boolean isEstablished();

    /** 发送 event 帧；未连接/发送失败返回 false。 */
    boolean sendEvent(String eventId, String streamId, long sequence,
                      String commandId, String correlationId, Map<String, Object> envelope);
}
