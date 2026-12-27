package io.github.grandtheory.moss.harness.memory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.NodePreferenceStore;
import io.github.grandtheory.moss.domain.PrincipalNodePreference;

public final class InMemoryNodePreferenceStore implements NodePreferenceStore {

    private final Map<String, PrincipalNodePreference> prefs = new ConcurrentHashMap<>();

    private static String key(String tenantId, String principalId) {
        return tenantId + "\u0000" + principalId;
    }

    @Override
    public Optional<PrincipalNodePreference> find(String tenantId, String principalId) {
        return Optional.ofNullable(prefs.get(key(tenantId, principalId)));
    }

    @Override
    public void save(PrincipalNodePreference preference) {
        prefs.put(key(preference.tenantId(), preference.principalId()), preference);
    }

    @Override
    public void delete(String tenantId, String principalId) {
        prefs.remove(key(tenantId, principalId));
    }
}
