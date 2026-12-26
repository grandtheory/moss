package io.github.grandtheory.moss.network.application.port;

import io.github.grandtheory.moss.network.domain.AgentAuditRecord;
import java.util.List;

public interface AgentAuditStore {

    void append(AgentAuditRecord record);

    List<AgentAuditRecord> list();
}
