package io.github.grandtheory.moss.projectagent.gateway;

import java.util.Map;

/** GatewayClient 向当前连接发送帧的能力；CommandDispatcher 只通过它出站。 */
public interface GatewaySender {

    boolean sendFrame(Map<String, Object> frame);

    boolean isCurrent(String connectionId, long epoch);

    String currentConnectionId();

    Long currentEpoch();
}
