package io.github.grandtheory.moss.application.port;

import java.util.Optional;

import io.github.grandtheory.moss.domain.ModelSelection;

/** Session 级模型选择（用户意图）；执行事实仍由 DSH session 记录。 */
public interface SessionModelSelectionStore {

    Optional<ModelSelection> find(String sessionId);

    void save(String sessionId, ModelSelection selection);
}
