package io.github.grandtheory.moss.harness.memory;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.ResultPackStore;
import io.github.grandtheory.moss.domain.ResultPack;

/** 契约测试与无数据库模式用的 ResultPack 表；session_id 唯一。 */
public final class InMemoryResultPackStore implements ResultPackStore {

    private final Map<String, ResultPack> bySession = new ConcurrentHashMap<>();

    @Override
    public ResultPack save(ResultPack pack) {
        ResultPack existing = bySession.get(pack.sessionId());
        ResultPack stored = existing == null || existing.resultId().equals(pack.resultId())
                ? pack
                : new ResultPack(existing.resultId(), pack.tenantId(), pack.principalId(),
                        pack.taskId(), pack.sessionId(), pack.summary(), pack.artifacts(),
                        pack.evidence(), pack.openQuestions(), pack.nextSteps(),
                        pack.createdAt());
        bySession.put(pack.sessionId(), stored);
        return stored;
    }

    @Override
    public Optional<ResultPack> findBySession(String sessionId) {
        return Optional.ofNullable(bySession.get(sessionId));
    }

    @Override
    public List<ResultPack> listByTask(String taskId) {
        return bySession.values().stream()
                .filter(pack -> pack.taskId().equals(taskId))
                .sorted(Comparator.comparing(ResultPack::createdAt).reversed())
                .toList();
    }
}
