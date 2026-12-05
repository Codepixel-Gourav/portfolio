package org.example;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.env.MockEnvironment;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
class IdeaHunterServiceTest {
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    @Test
    void fallbackAvoidsPreviouslyUsedTopicsAndSchedulesAtLeastFifteenMinutesAheadInIndia() {
        JdbcTemplate jdbc = jdbcWithHistory(List.of(new IdeaHunterService.UsedTopic(
            "The lead form nobody finishes", "FIX THE LEAD FORM")));
        IdeaHunterService hunter = new IdeaHunterService(jdbc, new ObjectMapper(),
            new MockEnvironment().withProperty("gemini.api-key", ""));

        IdeaHunterService.ContentIdea idea = hunter.huntReelIdea();

        assertEquals("REEL", idea.postType());
        assertNotEquals("The lead form nobody finishes", idea.title());
        assertNotEquals("FIX THE LEAD FORM", idea.graphicHeading());
        assertEquals(INDIA.getRules().getOffset(idea.suggestedScheduleTime().toInstant()),
            idea.suggestedScheduleTime().getOffset());
        assertTrue(idea.suggestedScheduleTime().isAfter(OffsetDateTime.now(INDIA).plusMinutes(15)));
    }

    @Test
    void reservesGeneratedFallbackTopicsSoRepeatedHuntsDoNotReuseTheSameIdea() {
        JdbcTemplate jdbc = jdbcWithHistory(List.of());
        IdeaHunterService hunter = new IdeaHunterService(jdbc, new ObjectMapper(),
            new MockEnvironment().withProperty("gemini.api-key", ""));

        IdeaHunterService.ContentIdea first = hunter.huntReelIdea();
        IdeaHunterService.ContentIdea second = hunter.huntReelIdea();

        assertNotEquals(first.title(), second.title());
        assertNotEquals(first.graphicHeading(), second.graphicHeading());
    }

    private JdbcTemplate jdbcWithHistory(List<IdeaHunterService.UsedTopic> topics) {
        return new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, RowMapper<T> rowMapper) {
                return (List<T>) (List<?>) topics;
            }
        };
    }
}
