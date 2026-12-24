package io.github.grandtheory.moss.harness.memory;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import io.github.grandtheory.moss.application.port.PromptPreferencesStore;
import io.github.grandtheory.moss.domain.PromptPreferences;

/** 无数据库模式与契约测试用的偏好表。 */
public final class InMemoryPromptPreferencesStore implements PromptPreferencesStore {

    private final ConcurrentMap<String, PromptPreferences> preferences =
            new ConcurrentHashMap<>();

    @Override
    public Optional<PromptPreferences> find(String tenantId, String principalId) {
        return Optional.ofNullable(preferences.get(key(tenantId, principalId)));
    }

    @Override
    public void save(PromptPreferences value) {
        preferences.put(key(value.tenantId(), value.principalId()), value);
    }

    private static String key(String tenantId, String principalId) {
        return tenantId + "\u0000" + principalId;
    }
}
