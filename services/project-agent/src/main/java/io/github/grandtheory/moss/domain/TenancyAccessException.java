package io.github.grandtheory.moss.domain;

/** 归属不一致或主体已停用；入口必须拒绝，不能降级到其他 Workspace。 */
public class TenancyAccessException extends RuntimeException {

    public TenancyAccessException(String message) {
        super(message);
    }
}
