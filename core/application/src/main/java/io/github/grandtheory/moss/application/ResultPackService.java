package io.github.grandtheory.moss.application;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.ResultPackStore;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.ResultPack;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.Task;

/** Worker 结果的收口；每个 Session 一条，重复写按 session_id 覆盖。 */
public final class ResultPackService {

    private final ResultPackStore packs;
    private final IdGenerator ids;
    private final Clock clock;

    public ResultPackService(ResultPackStore packs, IdGenerator ids, Clock clock) {
        this.packs = packs;
        this.ids = ids;
        this.clock = clock;
    }

    public ResultPack record(Principal principal, Task task, Session session, String summary,
                             String artifactsJson, String evidenceJson,
                             String openQuestionsJson, String nextStepsJson) {
        if (!principal.tenantId().equals(task.tenantId())
                || !principal.principalId().equals(task.principalId())
                || !task.taskId().equals(session.taskId())) {
            throw new IllegalArgumentException("ResultPack 的 Task/Session 不属于该 Principal");
        }
        ResultPack existing = packs.findBySession(session.sessionId()).orElse(null);
        return packs.save(new ResultPack(
                ids.next("rp_"), principal.tenantId(), principal.principalId(),
                task.taskId(), session.sessionId(), summary,
                artifactsJson != null ? artifactsJson
                        : existing != null ? existing.artifacts() : "[]",
                evidenceJson != null ? evidenceJson
                        : existing != null ? existing.evidence() : "[]",
                openQuestionsJson != null ? openQuestionsJson
                        : existing != null ? existing.openQuestions() : "[]",
                nextStepsJson != null ? nextStepsJson
                        : existing != null ? existing.nextSteps() : "[]",
                clock.now()));
    }

    public ResultPack save(ResultPack pack) {
        return packs.save(pack);
    }

    public Optional<ResultPack> findBySession(String sessionId) {
        return packs.findBySession(sessionId);
    }

    public List<ResultPack> listByTask(String taskId) {
        return packs.listByTask(taskId);
    }
}
