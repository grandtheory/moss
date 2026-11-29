package io.github.grandtheory.moss.application.port;

/** 标识符生成；前缀由调用方给，保证 p_/ws_/s_/t_ 这类可读性。 */
@FunctionalInterface
public interface IdGenerator {

    String next(String prefix);
}
