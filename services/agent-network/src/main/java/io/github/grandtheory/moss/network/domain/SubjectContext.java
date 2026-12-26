package io.github.grandtheory.moss.network.domain;

/** 通用调用方上下文：Moss Adapter 把 Principal / MainSession 映射成 subject / contextId。 */
public record SubjectContext(String tenantId, String subjectId, String contextId) {

    public SubjectContext {
        NetworkChecks.text(tenantId, "tenantId");
        NetworkChecks.text(subjectId, "subjectId");
    }
}
