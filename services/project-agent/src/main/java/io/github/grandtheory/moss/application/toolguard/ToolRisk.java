package io.github.grandtheory.moss.application.toolguard;

/** 工具风险级别；声明顺序就是允许上限的比较顺序。 */
public enum ToolRisk {
    READ,
    INTERNAL,
    WRITE,
    EXTERNAL,
    IRREVERSIBLE;

    public boolean exceeds(ToolRisk ceiling) {
        return ordinal() > ceiling.ordinal();
    }
}
