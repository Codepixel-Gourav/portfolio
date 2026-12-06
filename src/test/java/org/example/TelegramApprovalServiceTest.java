package org.example;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestTemplate;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;

class TelegramApprovalServiceTest {
    @TempDir
    Path outputDirectory;

    @Test
    void doesNotSendReelApprovalBeforeRenderedFileExistsWhenCallbackSecretIsMissing() {
        ObjectMapper mapper = new ObjectMapper();
        MockEnvironment env = new MockEnvironment()
            .withProperty("github.reel-token", "configured-token")
            .withProperty("telegram.bot-token", "configured-bot-token")
            .withProperty("telegram.chat-id", "chat")
            .withProperty("telegram.admin-user-id", "admin")
            .withProperty("telegram.webhook-secret", "webhook-secret")
            .withProperty("reel.output-dir", outputDirectory.toString());
        InstagramAutomationService automation = new InstagramAutomationService(
            new PendingReelJdbcTemplate(), new RestTemplate(), mapper,
            new ReelGeneratorService(mapper, env), env);
        TelegramApprovalService approvals = new TelegramApprovalService(
            automation, null, new RestTemplate(), mapper, env);

        assertFalse(approvals.sendApprovalPreviewIfReady(7));
    }

    private static final class PendingReelJdbcTemplate extends JdbcTemplate {
        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            return (List<T>) List.of(new InstagramAutomationService.ApprovalPost(
                7, "Title", "Heading", "Subheading", "Caption",
                OffsetDateTime.now().plusDays(1), "REEL"));
        }
    }
}
