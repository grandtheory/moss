package io.github.grandtheory.moss.application;

import java.time.Instant;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.Workspace;

/** 续跑还是新会话：同一 scope 复用最近未结束的会话，否则新建。 */
public final class SessionService {

    private final SessionStore sessions;
    private final IdGenerator ids;
    private final Clock clock;

    public SessionService(SessionStore sessions, IdGenerator ids, Clock clock) {
        this.sessions = sessions;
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

    /** 结束会话；之后不能续跑。 */
    public void end(String sessionId) {
        sessions.find(sessionId)
                .ifPresent(session -> sessions.save(new Session(
                        session.sessionId(), session.scope(), SessionStatus.ENDED, clock.now())));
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
