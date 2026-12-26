package io.github.grandtheory.moss.projectagent.ops;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.AttentionAccessException;
import io.github.grandtheory.moss.application.AttentionNotFoundException;
import io.github.grandtheory.moss.application.AttentionPolicyException;
import io.github.grandtheory.moss.application.AttentionService;
import io.github.grandtheory.moss.application.AttentionTransitionException;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.TaskService;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.application.port.AttentionQuery;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.projectagent.api.ApiViews;
import io.github.grandtheory.moss.projectagent.api.CommandContext;
import io.github.grandtheory.moss.projectagent.api.CursorCodec;
import io.github.grandtheory.moss.projectagent.api.DeterministicIds;
import io.github.grandtheory.moss.projectagent.api.ErrorCodes;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.api.OperationException;
import io.github.grandtheory.moss.projectagent.api.OperationOutcome;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.events.EventRecorder;
import io.github.grandtheory.moss.projectagent.turns.SessionTurnRunner;

/** 14 个 operation 的实现：参数校验、资源归属、视图与核心服务调用。 */
public final class ProjectAgentOperations {

    private static final Logger log = LoggerFactory.getLogger(ProjectAgentOperations.class);

    public static final String TODO_PRODUCER = "moss.project-agent";
    public static final String TODO_KIND = "TODO";

    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_.:@-]+");
    private static final int TITLE_MAX_CODE_POINTS = 200;
    private static final int PAGE_DEFAULT_LIMIT = 20;
    private static final int PAGE_MAX_LIMIT = 100;
    private static final int MESSAGE_MAX_BYTES = 32 * 1024;
    private static final int TEXT_FIELD_MAX_CODE_POINTS = 8000;
    private static final int TODO_PAYLOAD_MAX_KEYS = 64;
    private static final int TODO_PAYLOAD_MAX_BYTES = 16 * 1024;
    private static final int TODO_ACTIONS_MAX_ITEMS = 16;
    private static final int TODO_ACTIONS_MAX_BYTES = 8 * 1024;

    private static final Set<String> PROJECT_LIST_FIELDS =
            Set.of("archived", "cursor", "limit");
    private static final Set<String> PROJECT_GET_FIELDS = Set.of("projectId");
    private static final Set<String> PROJECT_CREATE_FIELDS =
            Set.of("title", "description", "instructions");
    private static final Set<String> SESSION_LIST_FIELDS =
            Set.of("projectId", "cursor", "limit");
    private static final Set<String> SESSION_GET_FIELDS = Set.of("sessionId");
    private static final Set<String> SESSION_CREATE_FIELDS =
            Set.of("projectId", "title");
    private static final Set<String> MESSAGE_APPEND_FIELDS =
            Set.of("sessionId", "message", "requestId");
    private static final Set<String> SESSION_RENAME_FIELDS = Set.of("sessionId", "title");
    private static final Set<String> SESSION_MARK_READ_FIELDS =
            Set.of("sessionId", "upToSequence");
    private static final Set<String> SESSION_CANCEL_FIELDS = Set.of("sessionId", "reason");
    private static final Set<String> SESSION_SUBSCRIBE_FIELDS =
            Set.of("sessionId", "sinceSequence");
    private static final Set<String> TODO_LIST_FIELDS =
            Set.of("projectId", "sessionId", "state", "cursor", "limit");
    private static final Set<String> TODO_CREATE_FIELDS = Set.of(
            "projectId", "sessionId", "title", "body", "payload", "actions",
            "dismissible", "dedupeKey", "expiresAt");
    private static final Set<String> TODO_UPDATE_FIELDS =
            Set.of("todoId", "state", "reason");

    private final InstanceIdentity identity;
    private final Principal principal;
    private final Workspace workspace;
    private final TaskService tasks;
    private final SessionService sessions;
    private final AttentionService attention;
    private final WorkbenchEventService events;
    private final SessionTurnRunner turns;
    private final EventRecorder recorder;
    private final ConcurrentHashMap<String, Object> sessionLocks = new ConcurrentHashMap<>();
    private final IdGenerator ids;
    private final Clock clock;
    private final Runnable identityGuard;

    public ProjectAgentOperations(InstanceIdentity identity, Principal principal,
                                  Workspace workspace, TaskService tasks,
                                  SessionService sessions, AttentionService attention,
                                  WorkbenchEventService events, SessionTurnRunner turns,
                                  EventRecorder recorder, IdGenerator ids, Clock clock) {
        this(identity, principal, workspace, tasks, sessions, attention, events, turns,
                recorder, ids, clock, () -> { });
    }

    public ProjectAgentOperations(InstanceIdentity identity, Principal principal,
                                  Workspace workspace, TaskService tasks,
                                  SessionService sessions, AttentionService attention,
                                  WorkbenchEventService events, SessionTurnRunner turns,
                                  EventRecorder recorder, IdGenerator ids, Clock clock,
                                  Runnable identityGuard) {
        this.identity = identity;
        this.principal = principal;
        this.workspace = workspace;
        this.tasks = tasks;
        this.sessions = sessions;
        this.attention = attention;
        this.events = events;
        this.turns = turns;
        this.recorder = recorder;
        this.ids = ids;
        this.clock = clock;
        this.identityGuard = identityGuard == null ? () -> { } : identityGuard;
    }

    /** 重新校验实例归属链仍激活；由 dispatcher 在命令结果缓存重放前调用。 */
    public void requireLiveIdentity() {
        identityGuard.run();
    }

    public OperationOutcome invoke(String operation, Map<String, Object> rawArgs,
                                   CommandContext ctx) {
        Map<String, Object> args = rawArgs == null ? Map.of() : rawArgs;
        identityGuard.run();
        return switch (operation) {
            case "project.list" -> projectList(args);
            case "project.get" -> projectGet(args);
            case "project.create" -> projectCreate(args);
            case "session.list" -> sessionList(args);
            case "session.get" -> sessionGet(args);
            case "session.create" -> sessionCreate(args, ctx);
            case "session.message.append" -> sessionMessageAppend(args, ctx);
            case "session.rename" -> sessionRename(args, ctx);
            case "session.markRead" -> sessionMarkRead(args, ctx);
            case "session.cancel" -> sessionCancel(args);
            case "session.events.subscribe" -> sessionEventsSubscribe(args);
            case "todo.list" -> todoList(args);
            case "todo.create" -> todoCreate(args);
            case "todo.update" -> todoUpdate(args, ctx);
            default -> throw ErrorCodes.error(ErrorCodes.UNSUPPORTED,
                    "未知 operation: " + operation);
        };
    }

    // ---------------------------------------------------------------- project

    private OperationOutcome projectList(Map<String, Object> args) {
        onlyFields(args, PROJECT_LIST_FIELDS);
        String archivedRaw = optionalString(args, "archived");
        ArchivedFilter filter;
        if (archivedRaw == null) {
            filter = ArchivedFilter.ALL;
        } else if ("all".equals(archivedRaw)) {
            filter = ArchivedFilter.ALL;
        } else if ("hide".equals(archivedRaw)) {
            filter = ArchivedFilter.HIDE;
        } else if ("only".equals(archivedRaw)) {
            filter = ArchivedFilter.ONLY;
        } else {
            throw validation("archived", "archived 只接受 all / hide / only");
        }
        String cursorScope = "project.list|" + filter.name();
        CursorCodec.Cursor cursor = decodeCursor(optionalCursor(args), cursorScope);
        int limit = parseLimit(args);
        List<Task> matched = tasks.list(identity.tenantId(), identity.principalId(), filter)
                .stream()
                .filter(this::ownedTask)
                .filter(task -> CursorCodec.after(task.updatedAt(), task.taskId(), cursor))
                .sorted(Comparator.comparing(Task::updatedAt).reversed()
                        .thenComparing(Task::taskId))
                .toList();
        List<Task> page = matched.stream().limit(limit).toList();
        String nextCursor = matched.size() > limit
                ? CursorCodec.encode(cursorScope, page.getLast().updatedAt(),
                page.getLast().taskId())
                : null;
        List<Object> items = page.stream()
                .map(task -> (Object) ApiViews.project(task))
                .toList();
        return new OperationOutcome(page(items, nextCursor));
    }

    private OperationOutcome projectGet(Map<String, Object> args) {
        onlyFields(args, PROJECT_GET_FIELDS);
        String projectId = requiredString(args, "projectId");
        return new OperationOutcome(ApiViews.project(requireProject(projectId)));
    }

    private OperationOutcome projectCreate(Map<String, Object> args) {
        onlyFields(args, PROJECT_CREATE_FIELDS);
        String title = requireTitle(args.get("title"), "title", false);
        String description = optionalLongText(args, "description");
        String instructions = optionalLongText(args, "instructions");
        Task created = tasks.create(principal, workspace, title, description, instructions);
        return new OperationOutcome(ApiViews.project(created));
    }

    // ---------------------------------------------------------------- session

    private OperationOutcome sessionList(Map<String, Object> args) {
        onlyFields(args, SESSION_LIST_FIELDS);
        String projectId = optionalString(args, "projectId");
        if (projectId != null && projectId.isBlank()) {
            throw validation("projectId", "projectId 不能为空");
        }
        String cursorScope = "session.list|" + (projectId == null ? "" : projectId);
        CursorCodec.Cursor cursor = decodeCursor(optionalCursor(args), cursorScope);
        int limit = parseLimit(args);
        List<Session> all = new ArrayList<>();
        if (projectId != null) {
            Task project = requireProject(projectId);
            for (Session session : sessions.listByTask(
                    identity.tenantId(), identity.principalId(), project.taskId())) {
                if (owned(session) && session.role() == io.github.grandtheory.moss.domain.SessionRole.WORKER) {
                    all.add(session);
                }
            }
        } else {
            sessions.findMain(identity.tenantId(), identity.principalId())
                    .filter(this::owned)
                    .ifPresent(all::add);
            Set<String> seen = new LinkedHashSet<>();
            for (Session session : all) {
                seen.add(session.sessionId());
            }
            for (Task task : tasks.list(identity.tenantId(), identity.principalId(),
                    ArchivedFilter.ALL)) {
                if (!ownedTask(task)) {
                    continue;
                }
                for (Session session : sessions.listByTask(
                        identity.tenantId(), identity.principalId(), task.taskId())) {
                    if (owned(session)
                            && session.role() == io.github.grandtheory.moss.domain.SessionRole.WORKER
                            && seen.add(session.sessionId())) {
                        all.add(session);
                    }
                }
            }
        }
        List<Session> matched = all.stream()
                .filter(session -> CursorCodec.after(
                        session.lastActiveAt(), session.sessionId(), cursor))
                .sorted(Comparator.comparing(Session::lastActiveAt).reversed()
                        .thenComparing(Session::sessionId))
                .toList();
        List<Session> page = matched.stream().limit(limit).toList();
        String nextCursor = matched.size() > limit
                ? CursorCodec.encode(cursorScope, page.getLast().lastActiveAt(),
                page.getLast().sessionId())
                : null;
        List<Object> items = page.stream()
                .map(session -> (Object) sessionView(session))
                .toList();
        return new OperationOutcome(page(items, nextCursor));
    }

    private OperationOutcome sessionGet(Map<String, Object> args) {
        onlyFields(args, SESSION_GET_FIELDS);
        String sessionId = requiredString(args, "sessionId");
        return new OperationOutcome(sessionView(requireSession(sessionId)));
    }

    private OperationOutcome sessionCreate(Map<String, Object> args, CommandContext ctx) {
        onlyFields(args, SESSION_CREATE_FIELDS);
        String projectId = requiredString(args, "projectId");
        String title = optionalTitle(args.get("title"), "title");
        Task task = requireProject(projectId);
        if (task.archived()) {
            throw ErrorCodes.error(ErrorCodes.PROJECT_ARCHIVED,
                    "项目已归档: " + projectId);
        }
        Session main = ensureMain();
        SessionScope scope = scope();
        Instant now = clock.now();
        Session worker = sessions.adoptWorker(
                scope, ids.next("s_"), task.taskId(), main.sessionId(), null, now);
        if (title != null) {
            worker = sessions.rename(worker.sessionId(), title);
        }
        Map<String, Object> createdView = sessionView(worker);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("projectId", task.taskId());
        payload.put("title", worker.title());
        payload.put("role", "WORKER");
        payload.put("sessionId", worker.sessionId());
        recorder.append(worker.sessionId(), task.taskId(),
                SessionEventType.WORKER_CREATED, payload,
                ctx.commandId(), ctx.correlationId(),
                DeterministicIds.workerCreatedEventId(task.taskId(), worker.sessionId()));
        return new OperationOutcome(createdView);
    }

    private OperationOutcome sessionMessageAppend(Map<String, Object> args, CommandContext ctx) {
        onlyFields(args, MESSAGE_APPEND_FIELDS);
        String sessionId = requiredString(args, "sessionId");
        String message = requiredString(args, "message");
        if (message.trim().isEmpty()) {
            throw validation("message", "message 不能为空白");
        }
        if (message.getBytes(StandardCharsets.UTF_8).length > MESSAGE_MAX_BYTES) {
            throw validation("message", "message 超过 32 KiB UTF-8");
        }
        String requestId = requiredString(args, "requestId");
        if (requestId.length() > 128 || !REQUEST_ID.matcher(requestId).matches()) {
            throw validation("requestId", "requestId 格式非法");
        }
        return turns.append(sessionId, message, requestId, ctx);
    }

    private OperationOutcome sessionRename(Map<String, Object> args, CommandContext ctx) {
        onlyFields(args, SESSION_RENAME_FIELDS);
        String sessionId = requiredString(args, "sessionId");
        String title = requireTitle(args.get("title"), "title", false);
        synchronized (sessionLock(sessionId)) {
            Session current = requireSession(sessionId);
            if (title.equals(current.title())) {
                return new OperationOutcome(sessionView(current));
            }
            Session updated = sessions.rename(sessionId, title);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("title", updated.title());
            payload.put("previousTitle", current.title());
            recorder.append(sessionId, updated.taskId(),
                    SessionEventType.SESSION_TITLE_CHANGED, payload,
                    ctx.commandId(), ctx.correlationId());
            Session fresh = sessions.find(sessionId).orElse(updated);
            return new OperationOutcome(sessionView(fresh));
        }
    }

    private OperationOutcome sessionMarkRead(Map<String, Object> args, CommandContext ctx) {
        onlyFields(args, SESSION_MARK_READ_FIELDS);
        String sessionId = requiredString(args, "sessionId");
        Long upTo = optionalNonNegativeLong(args, "upToSequence");
        synchronized (sessionLock(sessionId)) {
            Session current = requireSession(sessionId);
            long latestNonRead = latestNonReadSeq(sessionId);
            long target;
            if (upTo == null) {
                target = Math.max(current.lastReadSeq(), latestNonRead);
            } else {
                // 显式值也只 clamp 到最新非 session.read 事件，避免反复用极大值推进自身簿记事件。
                target = Math.max(current.lastReadSeq(),
                        Math.min(upTo, latestNonRead));
            }
            if (target > current.lastReadSeq()) {
                Session updated = sessions.markRead(sessionId, target);
                if (updated.lastReadSeq() > current.lastReadSeq()) {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("lastReadSequence", updated.lastReadSeq());
                    recorder.append(sessionId, current.taskId(),
                            SessionEventType.SESSION_READ_MARKED, payload,
                            ctx.commandId(), ctx.correlationId());
                }
            }
            Session fresh = sessions.find(sessionId).orElse(current);
            return new OperationOutcome(sessionView(fresh));
        }
    }

    private Object sessionLock(String sessionId) {
        return sessionLocks.computeIfAbsent(sessionId, ignored -> new Object());
    }

    /** 忽略 SESSION_READ_MARKED 簿记事件后的最新事件 seq；没有时返回 0。 */
    private long latestNonReadSeq(String sessionId) {
        long cursor = 0L;
        long latest = 0L;
        while (true) {
            List<SessionEvent> batch = events.listAfter(sessionId, cursor, 500);
            if (batch.isEmpty()) {
                return latest;
            }
            for (SessionEvent event : batch) {
                if (event.type() != SessionEventType.SESSION_READ_MARKED) {
                    latest = event.seq();
                }
                cursor = event.seq();
            }
            if (batch.size() < 500) {
                return latest;
            }
        }
    }

    private OperationOutcome sessionCancel(Map<String, Object> args) {
        onlyFields(args, SESSION_CANCEL_FIELDS);
        String sessionId = requiredString(args, "sessionId");
        requireSession(sessionId);
        String reason = optionalString(args, "reason");
        if (reason != null && reason.codePointCount(0, reason.length()) > 500) {
            throw validation("reason", "reason 最多 500 字符");
        }
        return turns.cancel(sessionId, reason);
    }

    private OperationOutcome sessionEventsSubscribe(Map<String, Object> args) {
        onlyFields(args, SESSION_SUBSCRIBE_FIELDS);
        String sessionId = requiredString(args, "sessionId");
        Long since = optionalNonNegativeLong(args, "sinceSequence");
        requireSession(sessionId);
        long sinceSequence = since == null ? 0L : since;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("streamId", "session:" + sessionId);
        payload.put("sessionId", sessionId);
        payload.put("sinceSequence", sinceSequence);
        payload.put("latestSequence", events.latestSeq(sessionId));
        payload.put("replayable", true);
        return new OperationOutcome(payload);
    }

    // ---------------------------------------------------------------- todo

    private OperationOutcome todoList(Map<String, Object> args) {
        onlyFields(args, TODO_LIST_FIELDS);
        String projectId = optionalNonBlankString(args, "projectId");
        String sessionId = optionalNonBlankString(args, "sessionId");
        if (projectId != null) {
            requireProject(projectId);
        }
        if (sessionId != null) {
            requireSession(sessionId);
        }
        String stateRaw = optionalString(args, "state");
        AttentionState state;
        if (stateRaw == null || "OPEN".equals(stateRaw)) {
            state = AttentionState.OPEN;
        } else if ("all".equals(stateRaw)) {
            state = null;
        } else {
            try {
                state = AttentionState.valueOf(stateRaw);
            } catch (IllegalArgumentException invalid) {
                throw validation("state", "state 只接受 OPEN / RESOLVED / EXPIRED / CANCELLED / all");
            }
        }
        String cursorScope = "todo.list|" + (state == null ? "all" : state.name()) + "|"
                + (projectId == null ? "" : projectId) + "|"
                + (sessionId == null ? "" : sessionId);
        CursorCodec.Cursor cursor = decodeCursor(optionalCursor(args), cursorScope);
        int limit = parseLimit(args);
        AttentionQuery query = new AttentionQuery(
                state, TODO_PRODUCER, TODO_KIND, projectId, sessionId, limit + 1);
        List<AttentionItem> fetched = attention.listPage(principal, query,
                cursor == null ? null : cursor.at(),
                cursor == null ? null : cursor.id());
        List<AttentionItem> page = fetched.stream().limit(limit).toList();
        String nextCursor = fetched.size() > limit
                ? CursorCodec.encode(cursorScope, page.getLast().createdAt(),
                page.getLast().attentionId())
                : null;
        List<Object> items = page.stream()
                .map(item -> (Object) ApiViews.todo(item))
                .toList();
        return new OperationOutcome(page(items, nextCursor));
    }

    private OperationOutcome todoCreate(Map<String, Object> args) {
        onlyFields(args, TODO_CREATE_FIELDS);
        String projectId = optionalNonBlankString(args, "projectId");
        String sessionId = optionalNonBlankString(args, "sessionId");
        String title = requireTitle(args.get("title"), "title", false);
        String body = optionalString(args, "body");
        if (body != null && body.codePointCount(0, body.length()) > 4000) {
            throw validation("body", "body 最多 4000 字符");
        }
        String payloadJson = todoPayload(args.get("payload"));
        String actionsJson = todoActions(args.get("actions"));
        Boolean dismissibleValue = optionalBoolean(args, "dismissible");
        boolean dismissible = dismissibleValue == null || dismissibleValue;
        String dedupeKey = optionalString(args, "dedupeKey");
        if (dedupeKey != null) {
            if (dedupeKey.isBlank()) {
                dedupeKey = null;
            } else if (dedupeKey.length() > 200) {
                throw validation("dedupeKey", "dedupeKey 最多 200 字符");
            }
        }
        Instant expiresAt = optionalInstant(args, "expiresAt");

        if (projectId != null) {
            requireProject(projectId);
        }
        if (sessionId != null) {
            Session session = requireSession(sessionId);
            if (projectId != null
                    && (session.taskId() == null || !projectId.equals(session.taskId()))) {
                throw validation("sessionId", "session 不属于该 project");
            }
        }
        if (expiresAt != null && !expiresAt.isAfter(clock.now())) {
            throw validation("expiresAt", "expiresAt 必须晚于当前时间");
        }
        long beforeSeq = sessionId == null ? 0L : events.latestSeq(sessionId);
        AttentionItem created;
        try {
            created = attention.emit(principal, new io.github.grandtheory.moss.application.AttentionEnvelope(
                    1, TODO_PRODUCER, TODO_KIND, title, body, projectId, sessionId,
                    actionsJson, dismissible, dedupeKey, expiresAt, payloadJson, null));
        } catch (IllegalArgumentException invalid) {
            throw ErrorCodes.error(ErrorCodes.VALIDATION,
                    invalid.getMessage() == null ? "todo 参数非法" : invalid.getMessage());
        } catch (AttentionAccessException denied) {
            String message = denied.getMessage() == null ? "" : denied.getMessage();
            if (message.contains("Session")) {
                throw ErrorCodes.error(ErrorCodes.SESSION_NOT_FOUND, "会话不存在");
            }
            if (message.contains("Task")) {
                throw ErrorCodes.error(ErrorCodes.PROJECT_NOT_FOUND, "项目不存在");
            }
            throw ErrorCodes.error(ErrorCodes.VALIDATION, "关联资源非法");
        } catch (AttentionPolicyException denied) {
            throw ErrorCodes.error(ErrorCodes.UNAVAILABLE,
                    "待办策略不可用");
        }
        if (sessionId != null) {
            publishAttentionEventsQuietly(sessionId, beforeSeq);
        }
        return new OperationOutcome(ApiViews.todo(created));
    }

    private OperationOutcome todoUpdate(Map<String, Object> args, CommandContext ctx) {
        onlyFields(args, TODO_UPDATE_FIELDS);
        String todoId = requiredString(args, "todoId");
        String stateRaw = requiredString(args, "state");
        AttentionState target;
        if ("RESOLVED".equals(stateRaw)) {
            target = AttentionState.RESOLVED;
        } else if ("CANCELLED".equals(stateRaw)) {
            target = AttentionState.CANCELLED;
        } else {
            throw validation("state", "state 只接受 RESOLVED / CANCELLED");
        }
        String reason = optionalString(args, "reason");
        if (reason != null && reason.codePointCount(0, reason.length()) > 500) {
            throw validation("reason", "reason 最多 500 字符");
        }
        AttentionItem existing;
        try {
            existing = attention.get(principal, todoId);
        } catch (AttentionNotFoundException missing) {
            throw ErrorCodes.error(ErrorCodes.TODO_NOT_FOUND, "待办不存在: " + todoId);
        }
        if (!TODO_PRODUCER.equals(existing.producer())
                || !TODO_KIND.equals(existing.kind())) {
            throw ErrorCodes.error(ErrorCodes.TODO_NOT_FOUND, "待办不存在: " + todoId);
        }
        if (existing.state() != AttentionState.OPEN) {
            throw ErrorCodes.error(ErrorCodes.TODO_NOT_OPEN, "待办已不是 OPEN");
        }
        String actor = ctx.sourceRef() == null || ctx.sourceRef().isBlank()
                ? "unknown" : ctx.sourceRef();
        String sessionId = existing.sessionId();
        long beforeSeq = sessionId == null ? 0L : events.latestSeq(sessionId);
        AttentionItem updated;
        try {
            updated = attention.transition(principal, todoId, target, actor, reason);
        } catch (AttentionNotFoundException missing) {
            throw ErrorCodes.error(ErrorCodes.TODO_NOT_FOUND, "待办不存在: " + todoId);
        } catch (AttentionTransitionException notOpen) {
            throw ErrorCodes.error(ErrorCodes.TODO_NOT_OPEN, "待办已不是 OPEN");
        } catch (IllegalArgumentException invalid) {
            throw validation("state", "待办状态迁移非法");
        }
        if (sessionId != null) {
            publishAttentionEventsQuietly(sessionId, beforeSeq);
        }
        return new OperationOutcome(ApiViews.todo(updated));
    }

    // --------------------------------------------------------------- helpers

    private void publishAttentionEventsQuietly(String sessionId, long beforeSeq) {
        try {
            for (SessionEvent event : events.listAfter(sessionId, beforeSeq, 100)) {
                if (event.type() == SessionEventType.ATTENTION_CREATED
                        || event.type() == SessionEventType.ATTENTION_RESOLVED
                        || event.type() == SessionEventType.ATTENTION_CANCELLED
                        || event.type() == SessionEventType.ATTENTION_EXPIRED) {
                    recorder.publish(event);
                }
            }
        } catch (RuntimeException failure) {
            // Attention 事务提交/listener 已完成实时投影；这里只是兼容重试发布，失败不能把已提交变更报错。
            log.warn("publish attention events after commit failed session={}: {}",
                    sessionId, failure.getClass().getSimpleName());
        }
    }

    private Map<String, Object> sessionView(Session session) {
        return ApiViews.session(session, events, turns.isRunning(session.sessionId()));
    }

    private Session ensureMain() {
        return sessions.findMain(identity.tenantId(), identity.principalId())
                .filter(this::owned)
                .orElseGet(() -> sessions.adoptRoot(
                        scope(), ids.next("s_"), clock.now()));
    }

    private SessionScope scope() {
        return new SessionScope(identity.tenantId(), identity.principalId(),
                identity.workspaceId(), identity.agentId());
    }

    private boolean owned(Session session) {
        return session.scope().equals(scope())
                && identity.tenantId().equals(session.scope().tenantId())
                && identity.principalId().equals(session.scope().principalId());
    }

    private boolean ownedTask(Task task) {
        return identity.tenantId().equals(task.tenantId())
                && identity.principalId().equals(task.principalId())
                && identity.workspaceId().equals(task.workspaceId());
    }

    private Session requireSession(String sessionId) {
        return sessions.find(sessionId)
                .filter(this::owned)
                .orElseThrow(() -> ErrorCodes.error(ErrorCodes.SESSION_NOT_FOUND,
                        "会话不存在: " + sessionId));
    }

    private Task requireProject(String projectId) {
        return tasks.find(projectId)
                .filter(this::ownedTask)
                .orElseThrow(() -> ErrorCodes.error(ErrorCodes.PROJECT_NOT_FOUND,
                        "项目不存在: " + projectId));
    }

    private static Map<String, Object> page(List<Object> items, String nextCursor) {
        LinkedHashMap<String, Object> page = new LinkedHashMap<>();
        page.put("items", items);
        page.put("nextCursor", nextCursor);
        return page;
    }

    private static void onlyFields(Map<String, Object> args, Set<String> allowed) {
        for (String key : args.keySet()) {
            if (!allowed.contains(key)) {
                throw validation(key, "不支持的字段: " + key);
            }
        }
    }

    private static OperationException validation(String field, String message) {
        Map<String, Object> details = new LinkedHashMap<>();
        if (field != null) {
            details.put("field", field);
        }
        return new OperationException(ErrorCodes.VALIDATION, message, false, details);
    }

    private static String requiredString(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (!(value instanceof String text)) {
            throw validation(key, key + " 必须是字符串");
        }
        if (text.isBlank()) {
            throw validation(key, key + " 不能为空");
        }
        return text;
    }

    private static String optionalString(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw validation(key, key + " 必须是字符串");
        }
        return text;
    }

    private static String optionalNonBlankString(Map<String, Object> args, String key) {
        String value = optionalString(args, key);
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            return null;
        }
        return value;
    }

    private static String requireTitle(Object value, String field, boolean allowBlank) {
        if (!(value instanceof String raw)) {
            throw validation(field, field + " 必须是字符串");
        }
        if (raw.isBlank()) {
            if (allowBlank) {
                return null;
            }
            throw validation(field, field + " 不能为空");
        }
        String trimmed = raw.strip();
        if (trimmed.codePointCount(0, trimmed.length()) > TITLE_MAX_CODE_POINTS) {
            throw validation(field, field + " 最多 " + TITLE_MAX_CODE_POINTS + " 字符");
        }
        return trimmed;
    }

    private static String optionalTitle(Object value, String field) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String raw)) {
            throw validation(field, field + " 必须是字符串");
        }
        if (raw.isBlank()) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.codePointCount(0, trimmed.length()) > TITLE_MAX_CODE_POINTS) {
            throw validation(field, field + " 最多 " + TITLE_MAX_CODE_POINTS + " 字符");
        }
        return trimmed;
    }

    private static String optionalLongText(Map<String, Object> args, String key) {
        String value = optionalString(args, key);
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.codePointCount(0, value.length()) > TEXT_FIELD_MAX_CODE_POINTS) {
            throw validation(key, key + " 最多 " + TEXT_FIELD_MAX_CODE_POINTS + " 字符");
        }
        return value;
    }

    private static Long optionalNonNegativeLong(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte) {
            long number = ((Number) value).longValue();
            if (number < 0) {
                throw validation(key, key + " 不能为负数");
            }
            return number;
        }
        throw validation(key, key + " 必须是非负整数");
    }

    private static Boolean optionalBoolean(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Boolean flag)) {
            throw validation(key, key + " 必须是布尔值");
        }
        return flag;
    }

    private static Instant optionalInstant(Map<String, Object> args, String key) {
        String value = optionalString(args, key);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException invalid) {
            throw validation(key, key + " 不是 RFC3339 时间");
        }
    }

    private static String optionalCursor(Map<String, Object> args) {
        Object value = args.get("cursor");
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw validation("cursor", "cursor 必须是字符串");
        }
        if (text.isBlank()) {
            throw validation("cursor", "cursor 非法");
        }
        return text;
    }

    private static CursorCodec.Cursor decodeCursor(String cursor, String scope) {
        if (cursor == null) {
            return null;
        }
        try {
            return CursorCodec.decode(cursor, scope);
        } catch (OperationException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw validation("cursor", "cursor 非法");
        }
    }

    private static int parseLimit(Map<String, Object> args) {
        Object value = args.get("limit");
        if (value == null) {
            return PAGE_DEFAULT_LIMIT;
        }
        if (!(value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte)) {
            throw validation("limit", "limit 必须是整数");
        }
        long limit = ((Number) value).longValue();
        if (limit < 1 || limit > PAGE_MAX_LIMIT) {
            throw validation("limit", "limit 必须在 1.." + PAGE_MAX_LIMIT);
        }
        return (int) limit;
    }

    private static String todoPayload(Object value) {
        if (value == null) {
            return "null";
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw validation("payload", "payload 必须是 JSON 对象");
        }
        if (map.size() > TODO_PAYLOAD_MAX_KEYS) {
            throw validation("payload", "payload 最多 " + TODO_PAYLOAD_MAX_KEYS + " 个键");
        }
        String json;
        try {
            json = JsonSupport.toJson(value);
        } catch (RuntimeException invalid) {
            throw validation("payload", "payload 不是合法 JSON");
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > TODO_PAYLOAD_MAX_BYTES) {
            throw validation("payload", "payload 超过 16 KiB UTF-8");
        }
        return json;
    }

    private static String todoActions(Object value) {
        if (value == null) {
            return "[]";
        }
        if (!(value instanceof List<?> list)) {
            throw validation("actions", "actions 必须是 JSON 数组");
        }
        if (list.size() > TODO_ACTIONS_MAX_ITEMS) {
            throw validation("actions", "actions 最多 " + TODO_ACTIONS_MAX_ITEMS + " 项");
        }
        String json;
        try {
            json = JsonSupport.toJson(value);
        } catch (RuntimeException invalid) {
            throw validation("actions", "actions 不是合法 JSON");
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > TODO_ACTIONS_MAX_BYTES) {
            throw validation("actions", "actions 超过 8 KiB UTF-8");
        }
        return json;
    }

}
