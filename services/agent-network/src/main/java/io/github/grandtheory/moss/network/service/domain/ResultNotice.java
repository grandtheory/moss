package io.github.grandtheory.moss.network.service.domain;

import java.util.List;
import java.util.Map;

public record ResultNotice(
        String resultId,
        List<String> commandIds,
        String correlationId,
        Map<String, Object> result,
        String errorCode,
        String errorMessage) {

    public ResultNotice {
        commandIds = commandIds == null ? List.of() : List.copyOf(commandIds);
        result = Checks.immutableMap(result);
    }

    public ResultNotice(String resultId, List<String> commandIds, String correlationId,
                        Map<String, Object> result, String errorCode) {
        this(resultId, commandIds, correlationId, result, errorCode, null);
    }
}
