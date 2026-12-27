package io.github.grandtheory.moss.application.port;

import java.util.Optional;

import io.github.grandtheory.moss.domain.PrincipalNodePreference;

public interface NodePreferenceStore {

    Optional<PrincipalNodePreference> find(String tenantId, String principalId);

    void save(PrincipalNodePreference preference);

    void delete(String tenantId, String principalId);
}
