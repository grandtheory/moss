package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.ResultPack;

/** 每个 Worker Session 最多一个 ResultPack。 */
public interface ResultPackStore {

    ResultPack save(ResultPack pack);

    Optional<ResultPack> findBySession(String sessionId);

    List<ResultPack> listByTask(String taskId);
}
