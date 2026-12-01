package com.studyagent.api.service.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaSession;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OpsAlertFormatterTest {

    private final OpsAlertFormatter formatter = new OpsAlertFormatter("https://verla.io/", new ObjectMapper());

    @Test
    void sanitize_masksSecretsAndEmails() {
        String sanitized = OpsAlertFormatter.sanitize(
                "failed with sk-abcdefgh12345678 and Authorization Bearer abc.def, token=zzz user a@b.com");

        assertThat(sanitized).doesNotContain("sk-abcdefgh12345678");
        assertThat(sanitized).contains("sk-***");
        assertThat(sanitized).contains("Bearer ***");
        assertThat(sanitized).contains("token=***");
        assertThat(sanitized).contains("***@***");
    }

    @Test
    void truncate_keepsMaxLength() {
        assertThat(OpsAlertFormatter.truncate("abcdef", 4)).hasSize(4).endsWith("…");
        assertThat(OpsAlertFormatter.truncate("abc", 4)).isEqualTo("abc");
    }

    @Test
    void buildTitle_containsLabelAndEnv() {
        OpsAlertKind kind = new OpsAlertKind("RUN_FAILED", "作业执行失败", "error", "notify.ops.run.failed", false, false);

        String title = formatter.buildTitle(kind, session(), "online");

        assertThat(title).contains("作业执行失败").contains("Assignment").contains("online");
        assertThat(title.length()).isLessThanOrEqualTo(80);
    }

    @Test
    void buildContent_containsLinksErrorAndRefund() {
        OpsAlertKind kind = new OpsAlertKind("RUN_FAILED", "作业执行失败", "error", "notify.ops.run.failed", false, false);
        VerlaSession session = session();
        VerlaConversation conversation = VerlaConversation.builder().id(10L).userId("user_1").build();

        String content = formatter.buildContent(
                kind, session, conversation,
                Map.of("errorMessage", "Missing OPENAI_API_KEY for a@b.com"),
                "ASSIGNMENT_AGENT_FLOW_FAILED");

        assertThat(content).contains("user_1");
        assertThat(content).contains("Missing OPENAI_API_KEY");
        assertThat(content).contains("***@***");
        assertThat(content).contains("已触发退款");
        assertThat(content).contains("/assignments/");
        assertThat(content).contains("/admin/conversations/10/view");
        assertThat(content.length()).isLessThanOrEqualTo(1000);
    }

    private static VerlaSession session() {
        return VerlaSession.builder()
                .id(123L)
                .conversationId(10L)
                .turnId(20L)
                .kind("ASSIGNMENT")
                .featureCode("ASSIGNMENT")
                .status("FAILED")
                .quotaLedgerId(99L)
                .startedAt(LocalDateTime.now().minusMinutes(3))
                .endedAt(LocalDateTime.now())
                .build();
    }
}
