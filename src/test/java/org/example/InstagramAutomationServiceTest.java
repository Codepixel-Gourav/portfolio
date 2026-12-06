package org.example;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstagramAutomationServiceTest {
    @Test
    void waitsForFinishedReelContainer() throws Exception {
        StubRestTemplate rest = new StubRestTemplate(Map.of("status_code", "FINISHED"));
        InstagramAutomationService automation = service(new StubJdbcTemplate(), rest);

        automation.waitForReelContainer("container-1", "token");

        assertEquals(1, rest.calls);
    }

    @Test
    void reportsContainerFailureStatuses() {
        for (String status : new String[] {"ERROR", "EXPIRED"}) {
            StubRestTemplate rest = new StubRestTemplate(Map.of("status_code", status));
            InstagramAutomationService automation = service(new StubJdbcTemplate(), rest);

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> automation.waitForReelContainer("container-1", "token"));

            assertEquals("Instagram Reel container failed with status_code: " + status,
                failure.getMessage());
        }
    }

    @Test
    void persistsSpecificPublishingFailureReason() {
        StubJdbcTemplate jdbc = new StubJdbcTemplate();
        InstagramAutomationService automation = service(jdbc, new StubRestTemplate());

        automation.markPostFailed(42, "Instagram Graph API HTTP 400: Unsupported video_url.");

        assertTrue(jdbc.sql.contains("status='FAILED'"));
        assertEquals("Instagram Graph API HTTP 400: Unsupported video_url.", jdbc.arguments[0]);
        assertEquals(42L, jdbc.arguments[1]);
    }

    @Test
    void marksPendingReelFailedWithRendererMessage() {
        StubJdbcTemplate jdbc = new StubJdbcTemplate();
        InstagramAutomationService automation = service(jdbc, new StubRestTemplate());

        assertTrue(automation.markReelRenderFailed(42, "FFmpeg frame rendering timed out."));

        assertTrue(jdbc.sql.contains("status='FAILED'"));
        assertTrue(jdbc.sql.contains("COALESCE(media_type,'IMAGE')='REEL'"));
        assertTrue(jdbc.sql.contains("status='PENDING_APPROVAL'"));
        assertEquals("FFmpeg frame rendering timed out.", jdbc.arguments[0]);
        assertEquals(42L, jdbc.arguments[1]);
    }

    @Test
    void workflowDispatchPassesCreativeDirectionAndCallbackMetadata() {
        CapturingRestTemplate rest = new CapturingRestTemplate();
        StubJdbcTemplate jdbc = new StubJdbcTemplate();
        InstagramAutomationService automation = service(jdbc, rest,
            new MockEnvironment()
                .withProperty("github.reel-token", "test-token")
                .withProperty("github.reel-repository", "Codepixel-Gourav/portfolio")
                .withProperty("github.reel-ref", "main"));

        automation.dispatchReelRendererForDraft(52,
            new InstagramAutomationService.Draft("OAuth token workflows", "Secure integrations",
                "Keep credentials private", "Use server-side secrets.", null, "REEL"));

        HttpEntity<?> entity = (HttpEntity<?>) rest.request;
        Map<?, ?> body = (Map<?, ?>) entity.getBody();
        Map<?, ?> inputs = (Map<?, ?>) body.get("inputs");

        assertEquals("52", inputs.get("post_id"));
        assertEquals("OAuth token workflows", inputs.get("topic"));
        assertEquals("night-file", inputs.get("style"));
        assertTrue(inputs.get("hook").toString().contains("OAuth token workflows"));
        assertTrue(inputs.get("angle").toString().contains("engineering guardrail"));
        assertEquals("https://portfolio-ic6d.onrender.com/api/public/social-reel/52",
            inputs.get("callback_url"));
        assertTrue(!inputs.containsKey("storyboard_b64"));
        assertTrue(jdbc.sql.contains("INSERT INTO used_topics"));
    }

    @Test
    void dispatchFailureMarksReelFailedInsteadOfGeneratingTheLegacyCard() {
        StubJdbcTemplate jdbc = new StubJdbcTemplate();
        InstagramAutomationService automation = service(jdbc, new StubRestTemplate(), new MockEnvironment());

        automation.dispatchReelRendererForDraft(52,
            new InstagramAutomationService.Draft("Topic", "Heading", "Subheading", "Caption", null, "REEL"));

        assertTrue(jdbc.sql.contains("status='FAILED'"));
        assertTrue(jdbc.arguments[0].toString().contains("token is not configured"));
    }

    private InstagramAutomationService service(JdbcTemplate jdbc, RestTemplate rest) {
        return new InstagramAutomationService(jdbc, rest, new ObjectMapper(),
            new ReelGeneratorService(jdbc, new ObjectMapper(), new MockEnvironment()), new MockEnvironment());
    }

    private InstagramAutomationService service(JdbcTemplate jdbc, RestTemplate rest, MockEnvironment env) {
        return new InstagramAutomationService(jdbc, rest, new ObjectMapper(),
            new ReelGeneratorService(jdbc, new ObjectMapper(), env), env);
    }

    private static class CapturingRestTemplate extends RestTemplate {
        private Object request;

        @Override
        public <T> ResponseEntity<T> postForEntity(URI url, Object request, Class<T> responseType) {
            this.request = request;
            return new ResponseEntity<>(HttpStatus.NO_CONTENT);
        }
    }

    private static class StubRestTemplate extends RestTemplate {
        private final List<Map<String, String>> responses = new ArrayList<>();
        private int calls;

        @SafeVarargs
        private StubRestTemplate(Map<String, String>... responses) {
            this.responses.addAll(List.of(responses));
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getForObject(URI url, Class<T> responseType) {
            calls++;
            return (T) responses.remove(0);
        }
    }

    private static class StubJdbcTemplate extends JdbcTemplate {
        private String sql;
        private Object[] arguments;

        @Override
        public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper) {
            this.sql = sql;
            return List.of();
        }

        @Override
        public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper, Object... args) {
            this.sql = sql;
            this.arguments = args;
            return List.of();
        }

        @Override
        public int update(String sql, Object... args) {
            this.sql = sql;
            this.arguments = args;
            return 1;
        }
    }
}
