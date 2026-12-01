package io.github.grandtheory.moss.application.toolguard;

import java.time.Instant;

/** 当前在途的一轮；只存服务端解析所需的 turn id。 */
public record ActiveTurn(String turnId, Instant startedAt) {

    public ActiveTurn {
        if (turnId == null || turnId.isBlank()) {
            throw new IllegalArgumentException("turnId 不能为空");
        }
        if (startedAt == null) {
            throw new IllegalArgumentException("startedAt 不能为空");
        }
    }
}
