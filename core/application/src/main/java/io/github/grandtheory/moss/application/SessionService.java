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
     * 已有 MAIN 的无归属 root 停在 pending，不落库。正文仍由外部 Runtime 保存。
     */
    public Session adopt(SessionScope scope, String sessionId, Instant at) {
        return adoptRoot(scope, sessionId, at);
    }

    public Session adoptRoot(SessionScope scope, String sessionId, Instant at) {
        return sessions.find(sessionId).map(existing -> {
            if (!existing.scope().equals(scope)) {
                throw new TenancyAccessException("Session 归属不匹配: " + sessionId);
            }
            Session current = existing;
            if ((existing.role() == SessionRole.MAIN || existing.taskId() != null)
                    && (existing.status() == SessionStatus.DORMANT
                        || !existing.resumable())) {
                // Host 回收/重启后同一 id 被 DSH 再次采纳：DORMANT/ENDED 拉回 ACTIVE。
                // DORMANT 是正常可续状态；ENDED 的复活只保留给 DSH 真实重新采纳的旧路径。
                sessions.revive(sessionId, at);
                current = sessions.find(sessionId).orElse(existing);
            }
            if (current.role() == SessionRole.MAIN) {
                return current;
            }
            if (current.taskId() != null) {
                return current;
            }
            if (current.parentSessionId() == null
                    && sessions.findMain(scope.tenantId(), scope.principalId()).isEmpty()) {
                if (current.status() == SessionStatus.DORMANT || !current.resumable()) {
                    sessions.revive(sessionId, at);
                    current = sessions.find(sessionId).orElse(current);
                }
                Session promoted = current.asMain();
                sessions.adoptRoot(promoted);
                return sessions.find(sessionId).orElse(promoted);
            }
            // v17：已有 MAIN 时不再创建 entry；空白 root 停在 pending，也不复活旧行。
            throw new SessionPendingException(sessionId);
        }).orElseGet(() -> adoptNewRoot(scope, sessionId, at));
    }

    /**
     * 采纳 session_spawn 创建的 Worker；task_id 与 parentSessionId 必须同时存在。
     */
    public Session adoptWorker(SessionScope scope, String sessionId, String taskId,
                               String parentSessionId, String title, Instant at) {
        if (taskId == null || parentSessionId == null) {
            throw new IllegalArgumentException("Worker 必须同时有 taskId 与 parentSessionId");
        }
        Task task = validateWorker(scope, taskId, parentSessionId);
        String nodeId = task == null ? Session.DEFAULT_NODE : task.nodeId();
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
            if (!existing.nodeId().equals(nodeId)) {
                throw new NodeException(NodeException.SESSION_NODE_MISMATCH,
                        "Session 的 nodeId 与项目节点不一致: " + sessionId);
            }
            if (existing.status() == SessionStatus.DORMANT || !existing.resumable()) {
                sessions.revive(sessionId, at);
            }
            // 已有显式 title（例如 DSH 同步的会话标题）时保留；否则用创建者给的 title 初始化。
            String nextTitle = existing.title() != null ? existing.title() : title;
            Session worker = sessions.find(sessionId).orElse(existing)
                    .asWorker(taskId, parentSessionId, nextTitle);
            sessions.adoptWorker(worker);
            return sessions.find(sessionId).orElse(worker);
        }).orElseGet(() -> {
            Session worker = new Session(sessionId, scope, SessionStatus.ACTIVE, at,
                    SessionRole.WORKER, taskId, parentSessionId, nodeId, title, 0L, null);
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

    /**
     * 一条会话的归属事实：分支门禁只认这张表里的 {@code taskId}，不从 cwd 或 parent 推断。
     *
     * <p>没有项目的会话返回 {@code taskId == null}（MAIN 或未归属）；查不到会话按 404 拒绝。
     */
    public SessionProject sourceProject(SessionScope scope, String sessionId) {
        Optional<Session> found = sessions.find(sessionId);
        if (found.isEmpty()) {
            throw new SessionBranchException(
                    "E_SESSION_NOT_FOUND", "Session 不存在: " + sessionId);
        }
        Session session = found.get();
        if (!session.scope().equals(scope)) {
            // 不向外区分“不存在”和“别人的会话”，避免泄露 id 归属。
            throw new SessionBranchException(
                    "E_SESSION_NOT_FOUND", "Session 不存在: " + sessionId);
        }
        if (session.taskId() == null) {
            return new SessionProject(sessionId, null, null, false);
        }
        if (tasks == null) {
            return new SessionProject(sessionId, session.taskId(), null, false);
        }
        Task task = tasks.find(session.taskId()).orElseThrow(() ->
                new SessionBranchException(
                        "E_SESSION_NOT_FOUND", "项目不存在: " + session.taskId()));
        return new SessionProject(sessionId, task.taskId(), task.title(), task.archived());
    }

    /**
     * 把 DSH 新建的分支会话挂到源会话所在项目。
     *
     * <p>幂等：已挂在同一项目时直接返回；挂到别的项目或已是 MAIN 时拒绝，绝不改归属。
     */
    public Session linkBranch(SessionScope scope, String sourceSessionId,
                              String childSessionId, Instant at) {
        Session source = sessions.find(sourceSessionId)
                .orElseThrow(() -> new SessionBranchException(
                        "E_SESSION_NOT_FOUND", "Session 不存在: " + sourceSessionId));
        if (!source.scope().equals(scope)) {
            // 与 project 查询一致：不向外区分“不存在”和“别人的会话”。
            throw new SessionBranchException(
                    "E_SESSION_NOT_FOUND", "Session 不存在: " + sourceSessionId);
        }
        if (source.role() == SessionRole.MAIN) {
            throw new SessionBranchException(
                    "E_SESSION_IS_MAIN", "主会话不能创建分支: " + sourceSessionId);
        }
        if (source.taskId() == null) {
            throw new SessionBranchException(
                    "E_SOURCE_NOT_PROJECT", "源会话没有项目: " + sourceSessionId);
        }
        if (tasks != null) {
            Task task = tasks.find(source.taskId())
                    .orElseThrow(() -> new SessionBranchException(
                            "E_SOURCE_NOT_PROJECT", "源会话的项目不存在: " + source.taskId()));
            if (task.archived()) {
                throw new SessionBranchException(
                        "E_TASK_ARCHIVED", "源会话的项目已归档: " + source.taskId());
            }
        }
        Session main = sessions.findMain(scope.tenantId(), scope.principalId())
                .orElseThrow(() -> new SessionBranchException(
                        "E_NO_MAIN_SESSION", "没有可挂靠的主会话"));

        Optional<Session> existingChild = sessions.find(childSessionId);
        if (existingChild.isPresent()) {
            Session child = existingChild.get();
            if (!child.scope().equals(scope)) {
                throw new SessionBranchException(
                        "E_SESSION_NOT_FOUND", "Session 不存在: " + childSessionId);
            }
            if (child.role() == SessionRole.MAIN) {
                throw new SessionBranchException(
                        "E_SESSION_LINKED_OTHER", "分支会话不能是主会话: " + childSessionId);
            }
            if (child.taskId() != null && !child.taskId().equals(source.taskId())) {
                throw new SessionBranchException(
                        "E_SESSION_LINKED_OTHER", "分支会话已属于其他项目: " + childSessionId);
            }
            if (child.parentSessionId() != null
                    && !child.parentSessionId().equals(main.sessionId())) {
                throw new SessionBranchException(
                        "E_SESSION_LINKED_OTHER", "分支会话已挂靠其他会话: " + childSessionId);
            }
        }
        // 不记录源会话 id：归属只看 taskId，源会话只是创建时的一次门禁。
        return adoptWorker(scope, childSessionId, source.taskId(), main.sessionId(), null, at);
    }

    private Task validateWorker(SessionScope scope, String taskId, String parentSessionId) {
        Task found = null;
        if (tasks != null) {
            found = tasks.find(taskId)
                    .orElseThrow(() -> new TenancyAccessException("Task 不存在: " + taskId));
            if (!found.tenantId().equals(scope.tenantId())
                    || !found.principalId().equals(scope.principalId())
                    || !found.workspaceId().equals(scope.workspaceId())) {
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
        return found;
    }

    private Session adoptNewRoot(SessionScope scope, String sessionId, Instant at) {
        if (sessions.findMain(scope.tenantId(), scope.principalId()).isPresent()) {
            // 已有 MAIN：任何新 root 都必须先归到项目或主会话；不允许出现无归属会话。
            throw new SessionPendingException(sessionId);
        }
        Session adopted = new Session(sessionId, scope, SessionStatus.ACTIVE, at,
                SessionRole.MAIN, null, null, Session.DEFAULT_NODE, null, 0L, null);
        try {
            sessions.adoptRoot(adopted);
        } catch (IllegalStateException conflict) {
            // 并发首次采纳：另一个 root 已抢先成为 MAIN；本会话停在 pending。
            // 不再回到同一事务里查 findMain：PG 唯一索引冲突后事务已 aborted，
            // 任何查询都会把 409 变成 500。
            throw new SessionPendingException(sessionId);
        }
        return sessions.find(sessionId).orElse(adopted);
    }

    public Optional<Session> find(String sessionId) {
        return sessions.find(sessionId);
    }

    /** 结束会话；之后不能续跑（真正终态）。 */
    public void end(String sessionId) {
        sessions.find(sessionId)
                .ifPresent(session -> sessions.save(
                        session.withStatus(SessionStatus.ENDED, clock.now())));
    }

    /**
     * Host 释放会话（停机/空闲回收/重启）时置为休眠：历史仍在，仍可用同一 id 唤醒。
     * 真正的 ENDED 保持不变；重复调用幂等。
     */
    public java.util.Optional<Session> markDormant(String sessionId) {
        return sessions.find(sessionId).map(session -> {
            if (session.status() == SessionStatus.ENDED
                    || session.status() == SessionStatus.DORMANT) {
                return session;
            }
            Session dormant = session.withStatus(SessionStatus.DORMANT, session.lastActiveAt());
            sessions.save(dormant);
            return sessions.find(sessionId).orElse(dormant);
        });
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

    /** 设置会话标题；空白归一为 null，超长按领域规则拒绝。 */
    public Session rename(String sessionId, String title) {
        Session current = sessions.find(sessionId)
                .orElseThrow(() -> new IllegalStateException("Session 不存在: " + sessionId));
        Session normalized = current.withTitle(title);
        sessions.updateTitle(sessionId, normalized.title());
        return sessions.find(sessionId).orElse(normalized);
    }

    /** 推进已读游标；只增不减，负数拒绝。 */
    public Session markRead(String sessionId, long lastReadSeq) {
        if (lastReadSeq < 0) {
            throw new IllegalArgumentException("lastReadSeq 不能为负数");
        }
        Session current = sessions.find(sessionId)
                .orElseThrow(() -> new IllegalStateException("Session 不存在: " + sessionId));
        long target = Math.max(current.lastReadSeq(), lastReadSeq);
        if (target != current.lastReadSeq()) {
            sessions.updateLastReadSeq(sessionId, target);
        }
        return sessions.find(sessionId).orElse(current.withLastReadSeq(target));
    }
}
