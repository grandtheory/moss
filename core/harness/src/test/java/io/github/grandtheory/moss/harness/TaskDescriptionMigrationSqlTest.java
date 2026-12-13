package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/**
 * V10 的数据变换在本机没有 PG 时也要有守卫：回填表达式被删掉/改坏时，
 * CI 即使跳过 PG 用例也不至于全绿。
 */
class TaskDescriptionMigrationSqlTest {

    @Test
    void backfillsDescriptionFromGoalAndAcceptanceWithTruncation() throws Exception {
        String sql;
        try (InputStream input = TaskDescriptionMigrationSqlTest.class
                .getResourceAsStream("/db/migration/V10__task_description.sql")) {
            assertThat(input).as("V10 migration resource").isNotNull();
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertThat(sql)
                .contains("ADD COLUMN description TEXT")
                .contains("concat_ws(E'\\n\\n'")
                .contains("left(btrim(concat_ws")
                .contains("NULLIF(btrim(goal), '')")
                .contains("NULLIF(btrim(acceptance), '')")
                .contains("8000")
                .contains("tasks_description_length")
                .contains("CHECK (description IS NULL OR length(description) <= 8000)");
    }
}
