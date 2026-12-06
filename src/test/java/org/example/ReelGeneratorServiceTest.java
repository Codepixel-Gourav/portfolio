package org.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReelGeneratorServiceTest {
    @TempDir
    Path outputDirectory;

    @Test
    void fallbackStoryboardBuildsValidatedFacelessScriptAndShotPlanWithoutLeakingTitle() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ReelGeneratorService generator = new ReelGeneratorService(mapper,
            new MockEnvironment()
                .withProperty("gemini.api-key", "")
                .withProperty("reel.output-dir", outputDirectory.toString()));

        JsonNode storyboard = mapper.readTree(generator.generateMotionStoryboard(
            "OAuth token workflows", "Secure integrations", "Keep credentials private", "Use server-side secrets."));
        JsonNode lines = storyboard.path("script").path("lines");
        String narration = java.util.stream.StreamSupport.stream(lines.spliterator(), false)
            .map(line -> line.path("text").asText()).collect(java.util.stream.Collectors.joining(" "));

        assertEquals("night-file", storyboard.path("style").asText());
        assertEquals(10, lines.size());
        assertEquals(lines.size(), storyboard.path("shots").size());
        assertEquals(lines.size(), storyboard.path("cues").size());
        assertEquals("hi-IN-MadhurNeural", storyboard.path("script").path("voice").asText());
        assertTrue(!narration.toLowerCase().contains("oauth token workflows"));
        int totalWords = 0;
        for (int i = 0; i < lines.size(); i++) {
            JsonNode line = lines.get(i);
            totalWords += line.path("text").asText().trim().split("\\s+").length;
            assertTrue(line.path("caps").asText().contains("*"));
            assertEquals(i, storyboard.path("cues").get(i).path("line").asInt());
            assertTrue(List.of("hook", "diagram", "contrast", "process", "evidence",
                "reveal", "takeaway", "close").contains(storyboard.path("shots").get(i).path("kind").asText()));
        }
        assertTrue(totalWords >= 85 && totalWords <= 115);
    }

    @Test
    void fallbackStyleMatchesHistoryAndHealthTopics() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ReelGeneratorService generator = new ReelGeneratorService(mapper,
            new MockEnvironment()
                .withProperty("gemini.api-key", "")
                .withProperty("reel.output-dir", outputDirectory.toString()));

        JsonNode history = mapper.readTree(generator.generateMotionStoryboard(
            "The Great Fire of London", "A city rebuilt", "History", "A historical event."));
        JsonNode health = mapper.readTree(generator.generateMotionStoryboard(
            "What happens to the heart?", "Human biology", "Science", "A health explainer."));

        assertEquals("paper-atlas", history.path("style").asText());
        assertEquals("deep-dive", health.path("style").asText());
    }

    @Test
    void creativeDirectionReadsUsedTopicsAndAvoidsTheMostRecentStyle() {
        StubHistoryJdbcTemplate jdbc = new StubHistoryJdbcTemplate();
        ReelGeneratorService generator = new ReelGeneratorService(jdbc, new ObjectMapper(),
            new MockEnvironment().withProperty("gemini.api-key", ""));

        ReelGeneratorService.CreativeDirection direction =
            generator.generateCreativeDirection("OAuth token workflows");
        ReelGeneratorService.CreativeDirection alternated =
            generator.generateCreativeDirection("OAuth token workflows", List.of("old topic"), List.of("night-file"));

        assertTrue(jdbc.querySql.contains("FROM used_topics"));
        assertEquals("OAuth token workflows", direction.topic());
        assertEquals("night-file", direction.style());
        assertEquals("deep-dive", alternated.style());
        assertFalse(direction.hook().contains("..."));
        assertFalse(direction.angle().contains("..."));
        assertThrows(IllegalArgumentException.class, () -> generator.generateCreativeDirection(
            "OAuth token workflows", List.of("oauth TOKEN workflows"), List.of()));
    }

    @Test
    void acceptsSevenAndNineGeminiScenes() throws Exception {
        assertEquals(7, parseGeminiStoryboardSceneCount(7, true));
        assertEquals(9, parseGeminiStoryboardSceneCount(9, true));
    }

    @Test
    void rejectsShortStoryboardsAndMissingFinalCta() {
        assertThrows(InvocationTargetException.class, () -> parseGeminiStoryboard(6, true));
        assertThrows(InvocationTargetException.class, () -> parseGeminiStoryboard(7, false));
    }

    @Test
    void trimsLargeGeminiStoryboardsAndPreservesFinalTakeaway() throws Exception {
        Object parsed = parseGeminiStoryboard(12, true);
        assertEquals(9, parsedScenes(parsed).size());
        Object finalScene = parsedScenes(parsed).get(8);
        Method visualType = finalScene.getClass().getDeclaredMethod("visualType");
        visualType.setAccessible(true);
        assertEquals("cta_card", visualType.invoke(finalScene));
    }

    @Test
    void savesMp4UploadToThePostReelPath() throws Exception {
        ReelGeneratorService generator = new ReelGeneratorService(new ObjectMapper(),
            new MockEnvironment().withProperty("reel.output-dir", outputDirectory.toString()));
        byte[] mp4 = new byte[16];
        mp4[3] = 16;
        mp4[4] = 'f';
        mp4[5] = 't';
        mp4[6] = 'y';
        mp4[7] = 'p';

        Path saved = generator.saveUploadedReel(52, new ByteArrayInputStream(mp4), mp4.length);

        assertEquals(outputDirectory.resolve("reel-52.mp4"), saved);
        assertTrue(Files.isRegularFile(saved));
        assertArrayEquals(mp4, Files.readAllBytes(saved));
    }

    @Test
    void rejectsNonMp4Upload() {
        ReelGeneratorService generator = new ReelGeneratorService(new ObjectMapper(),
            new MockEnvironment().withProperty("reel.output-dir", outputDirectory.toString()));

        assertThrows(IllegalArgumentException.class,
            () -> generator.saveUploadedReel(52, new ByteArrayInputStream(new byte[16]), 16));
    }

    private int parseGeminiStoryboardSceneCount(int sceneCount, boolean finalTakeaway) throws Exception {
        return parsedScenes(parseGeminiStoryboard(sceneCount, finalTakeaway)).size();
    }

    private Object parseGeminiStoryboard(int sceneCount, boolean finalTakeaway) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ArrayNode scenes = mapper.createArrayNode();
        String[] visualTypes = {"ui_card", "flow_diagram", "comparison_ui", "code_terminal",
            "metrics_summary", "flow_diagram", "comparison_ui"};
        for (int index = 0; index < sceneCount; index++) {
            String visualType = finalTakeaway && index == sceneCount - 1
                ? "cta_card" : visualTypes[index % visualTypes.length];
            ObjectNode scene = mapper.createObjectNode()
                .put("visualType", visualType)
                .put("badge", finalTakeaway && index == sceneCount - 1 ? "YOUR TURN" : "SYSTEM FLOW")
                .put("headline", finalTakeaway && index == sceneCount - 1
                    ? "Try This On Your Workflow" : "Connect Every Moving Part")
                .put("tone", "cool")
                .put("pace", "steady")
                .put("narration", "Pehle input ko samjho, phir process ko clearly map karte hain.");
            ObjectNode visualData = mapper.createObjectNode();
            switch (visualType) {
                case "ui_card" -> {
                    visualData.put("title", "Review the request");
                    visualData.putArray("rows").addObject().put("label", "Input").put("value", "Known");
                }
                case "flow_diagram" -> {
                    visualData.putArray("nodes").addObject().put("label", "Input");
                    visualData.withArray("nodes").addObject().put("label", "Outcome");
                }
                case "comparison_ui" -> {
                    ObjectNode left = visualData.putObject("left").put("label", "Before")
                        .put("title", "Current process");
                    left.putArray("items").addObject().put("text", "Needs review");
                    ObjectNode right = visualData.putObject("right").put("label", "After")
                        .put("title", "Clear process");
                    right.putArray("items").addObject().put("text", "Easy to trace");
                }
                case "code_terminal" -> visualData.putArray("codeLines").addObject().put("text", "return true;");
                case "metrics_summary" -> visualData.putArray("metrics").addObject()
                    .put("label", "Focus").put("value", "Clear");
                case "cta_card" -> visualData.put("takeaway", "Keep the main idea clear.")
                    .put("action", "Try it on your next build.");
                default -> throw new IllegalStateException("Unexpected visual type");
            }
            scene.set("visualData", visualData);
            scenes.add(scene);
        }
        ObjectNode response = mapper.createObjectNode();
        ObjectNode part = mapper.createObjectNode().put("text", mapper.createObjectNode().set("scenes", scenes).toString());
        response.putArray("candidates").addObject()
            .putObject("content").putArray("parts").add(part);

        ReelGeneratorService generator = new ReelGeneratorService(mapper,
            new MockEnvironment().withProperty("gemini.api-key", "")
                .withProperty("reel.output-dir", outputDirectory.toString()));
        Method parser = ReelGeneratorService.class.getDeclaredMethod("parseMotionStoryboard",
            JsonNode.class, String.class, String.class, String.class, String.class);
        parser.setAccessible(true);
        return parser.invoke(generator, response, "Title", "Heading", "Subheading", "Caption");
    }
    @SuppressWarnings("unchecked")
    private List<Object> parsedScenes(Object storyboard) throws Exception {
        Method scenes = storyboard.getClass().getDeclaredMethod("scenes");
        scenes.setAccessible(true);
        return (List<Object>) scenes.invoke(storyboard);
    }

    private static class StubHistoryJdbcTemplate extends org.springframework.jdbc.core.JdbcTemplate {
        private String querySql;

        @Override
        public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper) {
            querySql = sql;
            return List.of();
        }
    }
}
