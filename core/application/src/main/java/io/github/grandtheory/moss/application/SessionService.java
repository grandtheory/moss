package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.Workspace;

/** 续跑还是新会话：同一 scope 复用最近未结束的会话，否则新建。 */
public final class SessionService {

    private final SessionStore sessions;
    private final TaskStore tasks;
    private final IdGenerator ids;
    private final Clock clock;

    public SessionService(SessionStore sessions, IdGenerator ids, Clock clock) {
        this(sessions, null, ids, clock);
    }

    public SessionService(SessionStore sessions, TaskStore tasks,
                          IdGenerator ids, Clock clock) {
        this.sessions = sessions;
        this.tasks = tasks;
        this.ids = ids;
        this.clock = clock;
    }

    /** 取该上下文下最近活跃的会话，并记录一次活动。 */
    public Session resolve(Tenant tenant, Principal principal, Workspace workspace, Agent agent) {
        SessionScope scope = new SessionScope(
                tenant.tenantId(), principal.principalId(),
                workspace.workspaceId(), agent.agentId());
        Instant now = clock.now();
        // 并发首次进入时由存储层收敛到同一条；返回值就是落库的那一条。
        Session session = sessions.findOrCreate(scope, ids.next("s_"), now);
        sessions.touch(session.sessionId(), now);
        // 以存储里的那一行为准：状态可能是 IDLE，不能被这里改写成 ACTIVE。
        return sessions.find(session.sessionId()).orElse(session);
    }

    /**
     * 采纳一个已由外部 Runtime 创建的 root Session；幂等，不生成新的 Moss id。
     *
     * <p>同一 id 已存在时必须属于同一 scope，否则按越权拒绝。没有 MAIN 时落 MAIN；
     * 已有 MAIN 时落 entry WORKER。正文仍由外部 Runtime 保存。
     */
    public Session adopt(SessionScope scope, String sessionId, Instant at) {
        return adoptRoot(scope, sessionId, at);
    }

    public Session adoptRoot(SessionScope scope, String sessionId, Instant at) {
        return sessions.find(sessionId).map(existing -> {
            if (!existing.scope().equals(scope)) {
                throw new TenancyAccessException("Session 归属不匹配: " + sessionId);
            }
            // Host 优雅停机时 DSH 会 dispose 全部会话；下次启动 resume 后同一 id 会被
            // 再次采纳。这里把 DSH 会话从 ENDED 拉回 ACTIVE，避免历史会话永久判死。
            if (!existing.resumable()) {
                sessions.revive(sessionId, at);
            }
            Session current = sessions.find(sessionId).orElse(existing);
            if (current.role() == SessionRole.MAIN) {
                return current;
            }
            if (current.parentSessionId() == null
                    && sessions.findMain(scope.tenantId(), scope.principalId()).isEmpty()) {
                Session promoted = current.asMain();
                sessions.adoptRoot(promoted);
                return sessions.find(sessionId).orElse(promoted);
            }
            return current;
        }).orElseGet(() -> adoptNewRoot(scope, sessionId, at));
    }

    /**
     * 采纳 task_spawn 创建的 Worker；task_id 与 parentSessionId 必须同时存在。
     */
    public Session adoptWorker(SessionScope scope, String sessionId, String taskId,
                               String parentSessionId, String subagentLabel, Instant at) {
        if (taskId == null || parentSessionId == null) {
            throw new IllegalArgumentException("Worker 必须同时有 taskId 与 parentSessionId");
        }
        validateWorker(scope, taskId, parentSessionId);
        return sessions.find(sessionId).map(existing -> {
            if (!existing.scope().equals(scope)) {
                throw new TenancyAccessException("Session 归属不匹配: " + sessionId);
            }
            if (existing.role() == SessionRole.MAIN) {
                throw new TenancyAccessException("MAIN 不能改写成 Worker: " + sessionId);
            }
            if (existing.taskId() != null && !existing.taskId().equals(taskId)) {
                throw new TenancyAccessException("Worker 的 taskId 不一致: " + sessionId);
            }
            if (existing.parentSessionId() != null
                    && !existing.parentSessionId().equals(parentSessionId)) {
                throw new TenancyAccessException("Worker 的 parent 不一致: " + sessionId);
            }
            if (!existing.resumable()) {
                sessions.revive(sessionId, at);
            }
            // 人创建路径不传 label；不能把它已经有的 task_spawn 标签抹掉。
            String label = subagentLabel == null ? existing.subagentLabel() : subagentLabel;
            Session worker = sessions.find(sessionId).orElse(existing)
                    .asWorker(taskId, parentSessionId, label);
            sessions.adoptWorker(worker);
            return sessions.find(sessionId).orElse(worker);
        }).orElseGet(() -> {
            Session worker = new Session(sessionId, scope, SessionStatus.ACTIVE, at,
                    SessionRole.WORKER, taskId, parentSessionId, subagentLabel);
            sessions.adoptWorker(worker);
            return sessions.find(sessionId).orElse(worker);
        });
    }

    public Optional<Session> findMain(String tenantId, String principalId) {
        return sessions.findMain(tenantId, principalId);
    }

    public List<Session> listByTask(String tenantId, String principalId, String taskId) {
        return sessions.listByTask(tenantId, principalId, taskId);
    }

    public List<Session> listEntry(String tenantId, String principalId) {
        return sessions.listEntry(tenantId, principalId);
    }

    private void validateWorker(SessionScope scope, String taskId, String parentSessionId) {
        if (tasks != null) {
            Task task = tasks.find(taskId)
                    .orElseThrow(() -> new TenancyAccessException("Task 不存在: " + taskId));
            if (!task.tenantId().equals(scope.tenantId())
                    || !task.principalId().equals(scope.principalId())
                    || !task.workspaceId().equals(scope.workspaceId())) {
                throw new TenancyAccessException("Task 不属于该 Session: " + taskId);
            }
        }
        Session parent = sessions.find(parentSessionId)
                .orElseThrow(() -> new TenancyAccessException(
                        "parent Session 不存在: " + parentSessionId));
        if (parent.role() != SessionRole.MAIN
                || !parent.resumable()
                || !parent.scope().tenantId().equals(scope.tenantId())
                || !parent.scope().principalId().equals(scope.principalId())) {
            throw new TenancyAccessException("Worker 的 parent 必须是同一 Principal 的未结束 MAIN");
        }
    }

    private Session adoptNewRoot(SessionScope scope, String sessionId, Instant at) {
        Session adopted = sessions.findMain(scope.tenantId(), scope.principalId()).isEmpty()
                ? new Session(sessionId, scope, SessionStatus.ACTIVE, at,
                        SessionRole.MAIN, null, null, null)
                : new Session(sessionId, scope, SessionStatus.ACTIVE, at,
                        SessionRole.WORKER, null, null, null);
        try {
            sessions.adoptRoot(adopted);
        } catch (RuntimeException conflict) {
            // 并发首次采纳：另一个 root 已抢先成为 MAIN；本会话退回 entry。
            if (sessions.findMain(scope.tenantId(), scope.principalId()).isPresent()) {
                Session entry = new Session(sessionId, scope, SessionStatus.ACTIVE, at,
                        SessionRole.WORKER, null, null, null);
                sessions.adoptRoot(entry);
                return sessions.find(sessionId).orElse(entry);
            }
            throw conflict;
        }
        return sessions.find(sessionId).orElse(adopted);
    }

    public Optional<Session> find(String sessionId) {
        return sessions.find(sessionId);
    }

    /** 结束会话；之后不能续跑。 */
    public void end(String sessionId) {
        sessions.find(sessionId)
                .ifPresent(session -> sessions.save(
                        session.withStatus(SessionStatus.ENDED, clock.now())));
    }

    /**
     * 读取仍然可续跑的 Session；长驻宿主不能用调用方手里的旧快照判断。
     *
     * <p>会话可能已被 end/外部结束，入口必须回到存储确认，不能拿旧 context 直接开 Runtime。
     */
    public Session requireResumable(String sessionId) {
        Session session = sessions.find(sessionId)
                .orElseThrow(() -> new TenancyAccessException("Session 不存在: " + sessionId));
        if (!session.resumable()) {
            throw new TenancyAccessException("Session 已结束: " + sessionId);
        }
        return session;
    }
}
