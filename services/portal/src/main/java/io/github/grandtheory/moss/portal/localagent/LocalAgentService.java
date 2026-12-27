package io.github.grandtheory.moss.portal.localagent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cn.grandtheory.lattice.sdk.model.OperationSummary;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;

/** 只读聚合与投影：一次请求内 read-through，不跨请求缓存项目/会话/待办元数据。 */
public final class LocalAgentService {

    private static final int DEFAULT_PAGE = 20;
    private static final int SIDEBAR_PAGE = 100;
    private static final int SIDEBAR_MAX_PAGES = 20;

    private final LocalAgentProperties properties;
    private final LocalAgentAuthorizer authorizer;
    private final ReadOnlyOperationService operations;
    private final LocalAgentCaller caller;

    public LocalAgentService(LocalAgentProperties properties,
                             LocalAgentAuthorizer authorizer,
                             ReadOnlyOperationService operations,
                             LocalAgentCaller caller) {
        this.properties = properties;
        this.authorizer = authorizer;
        this.operations = operations;
        this.caller = caller;
    }

    public LocalAgentViews.ProjectsResponse projects(String tenantId, String principalId) {
        if (!properties.usable()) {
            return new LocalAgentViews.ProjectsResponse(false, List.of(), List.of());
        }
        List<LocalAgentAuthorizer.VisibleAgent> visible =
                authorizer.visibleTargets(tenantId, principalId);
        List<LocalAgentViews.AgentSummary> agents = new ArrayList<>();
        List<LocalAgentViews.ProjectSummary> projects = new ArrayList<>();
        for (LocalAgentAuthorizer.VisibleAgent agent : visible) {
            LocalAgentStatus status = agent.status();
            List<LocalAgentViews.ProjectSummary> agentProjects = List.of();
            if (status == LocalAgentStatus.CONNECTED) {
                try {
                    agentProjects = projectListAll(tenantId, principalId, agent.agentId(),
                            agent.agentName());
                } catch (LocalAgentException failure) {
                    status = LocalAgentStatus.UNAVAILABLE;
                }
            }
            agents.add(new LocalAgentViews.AgentSummary(
                    agent.agentId(), agent.agentName(), status.wire()));
            if (status == LocalAgentStatus.CONNECTED) {
                projects.addAll(agentProjects);
            }
        }
        return new LocalAgentViews.ProjectsResponse(true, List.copyOf(agents), List.copyOf(projects));
    }

    private List<LocalAgentViews.ProjectSummary> projectListAll(String tenantId,
                                                                String principalId,
                                                                String agentId,
                                                                String agentName) {
        List<LocalAgentViews.ProjectSummary> out = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < SIDEBAR_MAX_PAGES; page++) {
            Map<String, Object> args = new java.util.LinkedHashMap<>();
            args.put("archived", "all");
            args.put("limit", SIDEBAR_PAGE);
            if (cursor != null && !cursor.isBlank()) {
                args.put("cursor", cursor);
            }
            Map<String, Object> payload = operations.invokeReadOnly(
                    tenantId, principalId, agentId, "project.list", args);
            for (Map<String, Object> item : LocalAgentViews.list(payload, "items")) {
                out.add(LocalAgentViews.projectSummary(agentId, agentName, item));
            }
            String next = LocalAgentViews.string(payload, "nextCursor");
            if (next == null || next.isBlank()) {
                return out;
            }
            cursor = next;
        }
        return out;
    }

    public LocalAgentViews.AgentInfoResponse agentInfo(String tenantId, String principalId,
                                                       String agentId) {
        if (!properties.usable()) {
            throw LocalAgentException.disabled();
        }
        LocalAgentAuthorizer.TargetAccess target =
                authorizer.requireVisibleTarget(tenantId, principalId, agentId);
        String status = target.status().wire();
        LocalAgentViews.Capabilities capabilities =
                new LocalAgentViews.Capabilities(false, List.of());
        if (target.status() == LocalAgentStatus.CONNECTED) {
            try {
                capabilities = new LocalAgentViews.Capabilities(
                        true, capabilities(caller.help(agentId)));
            } catch (LocalAgentException failure) {
                // 能力 help 失败不阻塞 Agent 基本信息；前端显示「能力信息暂不可用」+ 重试。
                capabilities = new LocalAgentViews.Capabilities(false, List.of());
            }
        }
        return new LocalAgentViews.AgentInfoResponse(
                target.descriptor().agentId(),
                LocalAgentAuthorizer.agentName(target.descriptor()),
                status,
                capabilities);
    }

    static List<String> capabilities(List<OperationSummary> help) {
        Set<String> found = new LinkedHashSet<>();
        if (help != null) {
            for (OperationSummary summary : help) {
                if (summary == null || summary.name() == null) {
                    continue;
                }
                switch (summary.name()) {
                    case "project.list", "project.get" -> found.add("project");
                    case "session.list", "session.get" -> found.add("session");
                    case "todo.list" -> found.add("todo");
                    default -> {
                        // 写 operation / 其它不进入只读能力展示
                    }
                }
            }
        }
        List<String> ordered = new ArrayList<>();
        for (String item : List.of("project", "session", "todo")) {
            if (found.contains(item)) {
                ordered.add(item);
            }
        }
        return List.copyOf(ordered);
    }

    public LocalAgentViews.ProjectDetailResponse projectDetail(String tenantId,
                                                               String principalId,
                                                               String agentId,
                                                               String projectId) {
        requireId(projectId, "projectId");
        LocalAgentViews.AgentSummary agent = agentSummary(
                authorizer.requireOnlineTarget(tenantId, principalId, agentId));
        try {
            Map<String, Object> payload = operations.invokeReadOnly(
                    tenantId, principalId, agentId, "project.get",
                    Map.of("projectId", projectId));
            return new LocalAgentViews.ProjectDetailResponse(
                    agent, LocalAgentViews.project(payload));
        } catch (LocalAgentException failure) {
            throw decorate(failure, agent);
        }
    }

    public LocalAgentViews.Page<LocalAgentViews.SessionDto> sessions(String tenantId,
                                                                     String principalId,
                                                                     String agentId,
                                                                     String projectId,
                                                                     String cursor,
                                                                     Integer limit) {
        requireId(projectId, "projectId");
        int pageSize = limit(limit);
        LocalAgentViews.AgentSummary agent = agentSummary(
                authorizer.requireOnlineTarget(tenantId, principalId, agentId));
        Map<String, Object> args = new java.util.LinkedHashMap<>();
        args.put("projectId", projectId);
        args.put("limit", pageSize);
        putCursor(args, cursor);
        try {
            Map<String, Object> payload = operations.invokeReadOnly(
                    tenantId, principalId, agentId, "session.list", args);
            List<LocalAgentViews.SessionDto> items = new ArrayList<>();
            for (Map<String, Object> item : LocalAgentViews.list(payload, "items")) {
                items.add(LocalAgentViews.session(item));
            }
            return new LocalAgentViews.Page<>(List.copyOf(items),
                    LocalAgentViews.string(payload, "nextCursor"));
        } catch (LocalAgentException failure) {
            throw decorate(failure, agent);
        }
    }

    public LocalAgentViews.Page<LocalAgentViews.TodoDto> todos(String tenantId,
                                                               String principalId,
                                                               String agentId,
                                                               String projectId,
                                                               String state,
                                                               String cursor,
                                                               Integer limit) {
        requireId(projectId, "projectId");
        String normalizedState = state == null || state.isBlank() ? "OPEN" : state;
        if (!"OPEN".equals(normalizedState) && !"all".equals(normalizedState)) {
            throw LocalAgentException.validation("待办筛选只支持 OPEN 或 all");
        }
        int pageSize = limit(limit);
        LocalAgentViews.AgentSummary agent = agentSummary(
                authorizer.requireOnlineTarget(tenantId, principalId, agentId));
        Map<String, Object> args = new java.util.LinkedHashMap<>();
        args.put("projectId", projectId);
        args.put("state", normalizedState);
        args.put("limit", pageSize);
        putCursor(args, cursor);
        try {
            Map<String, Object> payload = operations.invokeReadOnly(
                    tenantId, principalId, agentId, "todo.list", args);
            List<LocalAgentViews.TodoDto> items = new ArrayList<>();
            for (Map<String, Object> item : LocalAgentViews.list(payload, "items")) {
                items.add(LocalAgentViews.todo(item));
            }
            return new LocalAgentViews.Page<>(List.copyOf(items),
                    LocalAgentViews.string(payload, "nextCursor"));
        } catch (LocalAgentException failure) {
            throw decorate(failure, agent);
        }
    }

    public LocalAgentViews.SessionDetailResponse sessionDetail(String tenantId,
                                                               String principalId,
                                                               String agentId,
                                                               String sessionId) {
        requireId(sessionId, "sessionId");
        LocalAgentViews.AgentSummary agent = agentSummary(
                authorizer.requireOnlineTarget(tenantId, principalId, agentId));
        try {
            Map<String, Object> payload = operations.invokeReadOnly(
                    tenantId, principalId, agentId, "session.get",
                    Map.of("sessionId", sessionId));
            return new LocalAgentViews.SessionDetailResponse(
                    agent, LocalAgentViews.session(payload));
        } catch (LocalAgentException failure) {
            throw decorate(failure, agent);
        }
    }

    private static LocalAgentViews.AgentSummary agentSummary(
            LocalAgentAuthorizer.TargetAccess target) {
        return new LocalAgentViews.AgentSummary(
                target.descriptor().agentId(),
                LocalAgentAuthorizer.agentName(target.descriptor()),
                target.status().wire());
    }

    private static void requireId(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 200
                || value.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) {
            throw LocalAgentException.validation(field + " 不合法");
        }
    }

    private static int limit(Integer limit) {
        if (limit == null) {
            return DEFAULT_PAGE;
        }
        if (limit < 1 || limit > 100) {
            throw LocalAgentException.validation("limit 超出范围");
        }
        return limit;
    }

    private static void putCursor(Map<String, Object> args, String cursor) {
        if (cursor != null && !cursor.isBlank()) {
            args.put("cursor", cursor);
        }
    }

    private static LocalAgentException decorate(LocalAgentException failure,
                                                LocalAgentViews.AgentSummary agent) {
        if (failure.extra().isEmpty()
                && (failure.code() == LocalAgentErrorCode.OFFLINE
                    || failure.code() == LocalAgentErrorCode.UNAVAILABLE)) {
            return new LocalAgentException(failure.code(), failure.getMessage(),
                    failure.isRetryable(),
                    Map.of("agent", Map.of("agentId", agent.agentId(),
                            "agentName", agent.agentName(), "status", agent.status())));
        }
        return failure;
    }
}
