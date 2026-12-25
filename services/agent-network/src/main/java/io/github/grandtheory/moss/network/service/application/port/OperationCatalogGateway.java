package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.OperationDescriptor;
import java.time.Duration;
import java.util.List;

public interface OperationCatalogGateway {
    List<OperationDescriptor> fetch(String agentId, Duration timeout, String sourceRef);
}
