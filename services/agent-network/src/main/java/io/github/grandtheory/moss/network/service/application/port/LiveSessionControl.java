package io.github.grandtheory.moss.network.service.application.port;

import java.util.Optional;

/**
 * Transport-side control port used by application/admin flows to close live sessions
 * or issue event subscriptions without depending on a concrete Gateway implementation.
 */
public interface LiveSessionControl {
    Optional<ConnectionRef> closeAgent(String agentId, String reason);

    Optional<ConnectionRef> closeCredential(String agentId, String credentialId, String reason);

    void closeGateway(String gatewayId, String reason);

    void subscribe(String agentId, String subscriptionId, String streamId, Long sinceSeq);

    void unsubscribe(String agentId, String subscriptionId);

    void updateSubscriptionCursor(String agentId, String subscriptionId, long sequence);

    boolean credentialInUse(String agentId, String credentialId);

    boolean isOnline(String agentId);

    record ConnectionRef(String connectionId, long epoch, String gatewayId) {
    }

    LiveSessionControl NOOP = new LiveSessionControl() {
        @Override
        public Optional<ConnectionRef> closeAgent(String agentId, String reason) {
            return Optional.empty();
        }

        @Override
        public Optional<ConnectionRef> closeCredential(String agentId, String credentialId, String reason) {
            return Optional.empty();
        }

        @Override
        public void closeGateway(String gatewayId, String reason) {
        }

        @Override
        public void subscribe(String agentId, String subscriptionId, String streamId, Long sinceSeq) {
        }

        @Override
        public void unsubscribe(String agentId, String subscriptionId) {
        }

        @Override
        public void updateSubscriptionCursor(String agentId, String subscriptionId, long sequence) {
        }

        @Override
        public boolean credentialInUse(String agentId, String credentialId) {
            return false;
        }

        @Override
        public boolean isOnline(String agentId) {
            return false;
        }
    };
}
