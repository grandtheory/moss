package io.github.grandtheory.moss.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ProjectDirRulesTest {

    @Test
    void slugKeepsChineseAndNormalizesPunctuation() {
        assertThat(ProjectDirRules.slug("周报整理")).isEqualTo("周报整理");
        assertThat(ProjectDirRules.slug("  Hello, World!  ")).isEqualTo("Hello-World");
        assertThat(ProjectDirRules.slug("a/b:c*d?e\"f<g>h|i")).isEqualTo("a-b-c-d-e-f-g-h-i");
        assertThat(ProjectDirRules.slug("!!!")).isEqualTo("project");
        assertThat(ProjectDirRules.autoDir("周报整理")).isEqualTo("projects/周报整理");
        assertThat(ProjectDirRules.slug("x".repeat(60))).hasSize(40);
    }

    @Test
    void validateRelativeRejectsUnsafePaths() {
        assertThat(ProjectDirRules.validateRelative("projects/a-b"))
                .isEqualTo(new ProjectDirRules.Validation(true, "projects/a-b", null));
        assertThat(ProjectDirRules.validateRelative("/etc/passwd").code())
                .isEqualTo(ProjectDirRules.ABSOLUTE);
        assertThat(ProjectDirRules.validateRelative("C:\\Users\\x").code())
                .isEqualTo(ProjectDirRules.ABSOLUTE);
        assertThat(ProjectDirRules.validateRelative("projects/../x").code())
                .isEqualTo(ProjectDirRules.TRAVERSAL);
        assertThat(ProjectDirRules.validateRelative("./x").code())
                .isEqualTo(ProjectDirRules.TRAVERSAL);
        assertThat(ProjectDirRules.validateRelative("~/.ssh").code())
                .isEqualTo(ProjectDirRules.INVALID);
        assertThat(ProjectDirRules.validateRelative("a\0b").code())
                .isEqualTo(ProjectDirRules.INVALID);
        assertThat(ProjectDirRules.validateRelative("a//b").code())
                .isEqualTo(ProjectDirRules.INVALID);
        assertThat(ProjectDirRules.validateRelative("1/2/3/4/5/6/7/8/9").code())
                .isEqualTo(ProjectDirRules.INVALID);
        assertThat(ProjectDirRules.validateRelative("a".repeat(256)).code())
                .isEqualTo(ProjectDirRules.INVALID);
    }
}
