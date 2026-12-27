package io.github.grandtheory.moss.portal.localagent;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import cn.grandtheory.lattice.sdk.LatticeException;
import cn.grandtheory.lattice.sdk.caller.EventSubscription;
import cn.grandtheory.lattice.sdk.caller.LatticeClient;
import cn.grandtheory.lattice.sdk.model.AgentDescriptor;
import cn.grandtheory.lattice.sdk.model.AgentEvent;
import cn.grandtheory.lattice.sdk.model.AgentRelation;
import cn.grandtheory.lattice.sdk.model.OperationSummary;
import cn.grandtheory.lattice.sdk.model.RelationType;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;

/** 生产适配器：LatticeClient + 服务端 caller token；token 不进入日志/异常。 */
public final class SdkLocalAgentCaller implements LocalAgentCaller {

    private final LocalAgentProperties properties;
    private final LatticeClient client;

    public SdkLocalAgentCaller(LocalAgentProperties properties) {
        this.properties = properties;
        LatticeClient built = null;
        if (properties.usable()) {
            try {
                built = LatticeClient.builder()
                        .baseUrl(properties.lattice().httpUrl())
                        .callerToken(properties.lattice().callerToken())
                        .connectTimeout(properties.connectTimeout())
                        .requestTimeout(properties.requestTimeout())
                        .build();
            } catch (RuntimeException invalid) {
                built = null;
            }
        }
        this.client = built;
    }

    @Override
    public List<AgentRelation> relations(String agentId, RelationType type) {
        requireClient();
        try {
            return client.relations(agentId, type);
        } catch (LatticeException failure) {
            throw map(failure);
        } catch (RuntimeException failure) {
            throw LocalAgentException.unavailable("Lattice 不可用");
        }
    }

    @Override
    public AgentDescriptor describe(String agentId) {
        requireClient();
        try {
            return client.describe(agentId);
        } catch (LatticeException failure) {
            throw map(failure);
        } catch (RuntimeException failure) {
            throw LocalAgentException.unavailable("Lattice 不可用");
        }
    }

    @Override
    public List<OperationSummary> help(String agentId) {
        requireClient();
        try {
            return client.help(agentId);
        } catch (LatticeException failure) {
            throw map(failure);
        } catch (RuntimeException failure) {
            throw LocalAgentException.unavailable("Lattice 不可用");
        }
    }

    @Override
    public LocalAgentStream streamEvents(String agentId, String streamId, long sinceSeq,
                                         Consumer<AgentEvent> listener) {
        requireClient();
        EventSubscription subscription;
        try {
            subscription = client.streamEvents(agentId, streamId, sinceSeq, listener);
        } catch (LatticeException failure) {
            throw map(failure);
        } catch (RuntimeException failure) {
            throw LocalAgentException.unavailable("事件流暂不可用");
        }
        return new SdkLocalAgentStream(subscription);
    }

    private void requireClient() {
        if (!properties.usable()) {
            throw LocalAgentException.disabled();
        }
        if (client == null) {
            throw LocalAgentException.unavailable("Lattice 客户端不可用");
        }
    }

    static LocalAgentException map(LatticeException failure) {
        String code = failure.code() == null ? "" : failure.code();
        if ("E_NOT_FOUND".equals(code) || "E_HTTP_404".equals(code)) {
            return LocalAgentException.notFound();
        }
        return LocalAgentException.unavailable("Lattice 暂不可用");
    }

    private static final class SdkLocalAgentStream implements LocalAgentStream {

        private final EventSubscription subscription;

        private SdkLocalAgentStream(EventSubscription subscription) {
            this.subscription = subscription;
        }

        @Override
        public boolean awaitTermination(Duration timeout) throws InterruptedException {
            Duration actual = timeout == null ? Duration.ofMinutes(30) : timeout;
            return subscription.awaitTermination(actual);
        }

        @Override
        public String errorCode() {
            return subscription.error().map(LatticeException::code).orElse(null);
        }

        @Override
        public void close() {
            subscription.close();
        }
    }
}
