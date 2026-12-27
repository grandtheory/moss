package io.github.grandtheory.moss.projectagent.ops;

import io.github.grandtheory.moss.adapter.postgres.PersistenceException;
import io.github.grandtheory.moss.application.AttentionAccessException;
import io.github.grandtheory.moss.application.AttentionNotFoundException;
import io.github.grandtheory.moss.application.AttentionPolicyException;
import io.github.grandtheory.moss.application.AttentionTransitionException;
import io.github.grandtheory.moss.application.KernelSubmissionException;
import io.github.grandtheory.moss.application.SessionPendingException;
import io.github.grandtheory.moss.application.TurnExecutionException;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.projectagent.api.ErrorCodes;
import io.github.grandtheory.moss.projectagent.api.OperationException;

/** 领域/应用异常到契约 §6 稳定错误码的映射。 */
public final class CommandErrors {

    private static final int MESSAGE_MAX = 1000;

    private CommandErrors() {
    }

    public static OperationException map(Throwable failure) {
        if (failure instanceof OperationException op) {
            return op;
        }
        if (failure instanceof KernelSubmissionException
                || failure instanceof TurnExecutionException
                || failure instanceof PersistenceException
                || failure instanceof SessionPendingException
                || failure instanceof AttentionPolicyException) {
            return new OperationException(ErrorCodes.UNAVAILABLE, "运行时或存储暂不可用",
                    true, null);
        }
        if (failure instanceof TenancyAccessException access) {
            String message = access.getMessage() == null ? "" : access.getMessage();
            if (message.contains("Session") && message.contains("已结束")) {
                return ErrorCodes.error(ErrorCodes.SESSION_ENDED, "会话已结束");
            }
            if (message.contains("Session")
                    && (message.contains("不存在") || message.contains("归属不匹配"))) {
                return ErrorCodes.error(ErrorCodes.SESSION_NOT_FOUND, "会话不存在");
            }
            return ErrorCodes.error(ErrorCodes.FORBIDDEN, "主体或归属不可用");
        }
        if (failure instanceof AttentionNotFoundException) {
            return ErrorCodes.error(ErrorCodes.TODO_NOT_FOUND, "待办不存在");
        }
        if (failure instanceof AttentionTransitionException) {
            return ErrorCodes.error(ErrorCodes.TODO_NOT_OPEN, "待办已不是 OPEN");
        }
        if (failure instanceof AttentionAccessException access) {
            String message = access.getMessage() == null ? "" : access.getMessage();
            if (message.contains("Session")) {
                return ErrorCodes.error(ErrorCodes.SESSION_NOT_FOUND, "会话不存在");
            }
            if (message.contains("Task")) {
                return ErrorCodes.error(ErrorCodes.PROJECT_NOT_FOUND, "项目不存在");
            }
            return ErrorCodes.error(ErrorCodes.VALIDATION, "关联资源非法");
        }
        if (failure instanceof IllegalStateException state) {
            String message = state.getMessage() == null ? "" : state.getMessage();
            if (message.toLowerCase().contains("already in progress")) {
                return ErrorCodes.error(ErrorCodes.SESSION_BUSY, "会话已有在途轮次");
            }
            if (message.contains("已归档")) {
                return ErrorCodes.error(ErrorCodes.PROJECT_ARCHIVED, "项目已归档");
            }
            if (message.contains("Session 不存在")) {
                return ErrorCodes.error(ErrorCodes.SESSION_NOT_FOUND, "会话不存在");
            }
        }
        if (failure instanceof IllegalArgumentException invalid) {
            String message = invalid.getMessage();
            return ErrorCodes.error(ErrorCodes.VALIDATION,
                    message == null || message.isBlank() ? "参数非法" : truncate(message));
        }
        return ErrorCodes.error(ErrorCodes.INTERNAL, "内部错误");
    }

    public static String truncate(String message) {
        if (message == null) {
            return null;
        }
        if (message.codePointCount(0, message.length()) <= MESSAGE_MAX) {
            return message;
        }
        return message.substring(0, message.offsetByCodePoints(0, MESSAGE_MAX));
    }
}
