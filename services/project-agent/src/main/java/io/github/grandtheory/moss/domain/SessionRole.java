package io.github.grandtheory.moss.domain;

/** Session 在产品层的角色：一个 Principal 一个 MAIN，其余是 WORKER。 */
public enum SessionRole {
    MAIN,
    WORKER
}
