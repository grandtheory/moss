package io.github.grandtheory.moss.network.application.port;

import io.github.grandtheory.moss.network.domain.OperationDescriptor;
import java.util.List;
import java.util.Optional;

public interface OperationCatalog {

    List<OperationDescriptor> operations();

    Optional<OperationDescriptor> find(String operation);
}
