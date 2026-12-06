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
        bySession.put(pack.sessionId(), pack);
        return pack;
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
