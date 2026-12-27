package io.github.grandtheory.moss.projectagent.catalog;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import cn.grandtheory.lattice.sdk.model.OperationDescriptor;
import cn.grandtheory.lattice.sdk.node.CatalogHandler;
import cn.grandtheory.lattice.sdk.node.CatalogRequest;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;

/** v43/v44 catalog.request handler: filters the 14 operation descriptors by top-level sourceRef. */
public final class CatalogResponder implements CatalogHandler {

    private final SourceRefPolicy policy;
    private final BooleanSupplier available;

    public CatalogResponder(SourceRefPolicy policy, BooleanSupplier available) {
        this.policy = policy;
        this.available = available == null ? () -> true : available;
    }

    @Override
    public List<OperationDescriptor> catalog(CatalogRequest request) {
        if (!available.getAsBoolean()) {
            throw new IllegalStateException("operation catalog unavailable");
        }
        String sourceRef = request.sourceRef();
        var visible = policy.visibleOperations(sourceRef);
        List<OperationDescriptor> operations = new ArrayList<>();
        for (ProjectOperationCatalog.Descriptor descriptor : ProjectOperationCatalog.descriptors()) {
            if (visible.contains(descriptor.name())) {
                operations.add(OperationDescriptor.builder(descriptor.name())
                        .version(descriptor.version())
                        .description(descriptor.description())
                        .inputSchema(descriptor.inputSchema())
                        .outputSchema(descriptor.outputSchema())
                        .sideEffect(descriptor.sideEffect())
                        .requiredActions(descriptor.requiredActions())
                        .idempotent(descriptor.idempotent())
                        .timeoutMs(descriptor.timeoutMs())
                        .errors(descriptor.errors())
                        .examples(descriptor.examples())
                        .metadata(descriptor.metadata())
                        .build());
            }
        }
        return operations;
    }
}
