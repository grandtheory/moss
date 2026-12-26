package io.github.grandtheory.moss.network.harness;

import io.github.grandtheory.moss.network.application.port.AgentAuditStore;
import io.github.grandtheory.moss.network.domain.AgentAuditRecord;
import java.util.ArrayList;
import java.util.List;

final class InMemoryAgentAuditStore implements AgentAuditStore {

    private final List<AgentAuditRecord> records = new ArrayList<>();

    @Override
    public void append(AgentAuditRecord record) {
        records.add(record);
    }

    @Override
    public List<AgentAuditRecord> list() {
        return List.copyOf(records);
    }
}
