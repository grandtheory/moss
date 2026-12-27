package io.github.grandtheory.moss.application.port;

import java.util.Optional;

/** 按 session 解析启动 Runtime 所需的应用层配置；适配器不做归属判断。 */
public interface AgentRuntimeLookup {

    Optional<AgentRuntimeConfig> find(String sessionId);
}
