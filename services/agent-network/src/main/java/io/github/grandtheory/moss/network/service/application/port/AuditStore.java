package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.AuditRecord;
import java.util.List;

public interface AuditStore {
    void append(AuditRecord record);
    List<AuditRecord> list();
}
