package io.github.grandtheory.moss.harness;

import java.util.UUID;

import io.github.grandtheory.moss.application.port.IdGenerator;

/** 生产默认的 id：前缀 + 12 位十六进制。 */
public final class UuidIdGenerator implements IdGenerator {

    @Override
    public String next(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
