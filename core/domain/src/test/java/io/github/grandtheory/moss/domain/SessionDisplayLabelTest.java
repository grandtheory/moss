package io.github.grandtheory.moss.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class SessionDisplayLabelTest {

    private static final SessionScope SCOPE = new SessionScope("t_1", "p_1", "w_1", "a_1");

    private static Session session(String subagentLabel, String title) {
        return new Session("s_worker_label", SCOPE, SessionStatus.ACTIVE, Instant.now(),
                SessionRole.WORKER, "t_task", "s_main", subagentLabel, "nd_local", title, 0L, null);
    }

    @Test
    void prefersSubagentLabel() {
        assertThat(session("服务端会话", "自动标题").displayLabel()).isEqualTo("服务端会话");
    }

    @Test
    void fallsBackToTitleWhenSubagentLabelMissing() {
        assertThat(session(null, "本地回执与节点目录确认").displayLabel())
                .isEqualTo("本地回执与节点目录确认");
        assertThat(session("  ", "本地会话1230").displayLabel()).isEqualTo("本地会话1230");
    }

    @Test
    void fallsBackToSessionIdWhenBothMissing() {
        assertThat(session(null, null).displayLabel()).isEqualTo("s_worker_label");
    }
}
