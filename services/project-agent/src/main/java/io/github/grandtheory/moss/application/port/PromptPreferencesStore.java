package io.github.grandtheory.moss.application.port;

import java.util.Optional;

import io.github.grandtheory.moss.domain.PromptPreferences;

/** Principal 级提示词偏好；没有行表示全部使用内置默认。 */
public interface PromptPreferencesStore {

    Optional<PromptPreferences> find(String tenantId, String principalId);

    void save(PromptPreferences preferences);
}
