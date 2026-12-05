package org.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReelGeneratorServiceTest {
    @TempDir
    Path outputDirectory;

    @Test
    void fallbackStoryboardHasSevenStructuredScenesAndCompleteNarration() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ReelGeneratorService generator = new ReelGeneratorService(mapper,
            new MockEnvironment()
                .withProperty("gemini.api-key", "")
                .withProperty("reel.output-dir", outputDirectory.toString()));

        JsonNode storyboard = mapper.readTree(generator.generateMotionStoryboard(
            "OAuth token workflows", "Secure integrations", "Keep credentials private", "Use server-side secrets."));

        assertEquals("OAuth token workflows", storyboard.path("topic").asText());
        assertEquals(7, storyboard.path("scenes").size());
        assertEquals("flow_diagram", storyboard.path("scenes").get(0).path("visualType").asText());
        assertTrue(storyboard.path("scenes").get(0).path("headline").asText().contains("Flow"));
        assertTrue(storyboard.path("scenes").get(0).path("visualData").path("nodes").isArray());
        assertTrue(storyboard.path("scenes").get(0).path("narration").asText().startsWith("Suno,"));
        for (JsonNode scene : storyboard.path("scenes")) {
            int narrationWords = scene.path("narration").asText().trim().split("\\s+").length;
            int headlineWords = scene.path("headline").asText().trim().split("\\s+").length;
            int badgeWords = scene.path("badge").asText().trim().split("\\s+").length;
            assertTrue(narrationWords >= 10 && narrationWords <= 14);
            assertTrue(headlineWords >= 3 && headlineWords <= 6);
            assertTrue(badgeWords >= 1 && badgeWords <= 2);
            assertTrue(scene.path("visualData").isObject());
            assertTrue(scene.path("pace").isTextual());
        }
    }

    @Test
    void richerTopicContextPreservesAllSuppliedFields() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ReelGeneratorService generator = new ReelGeneratorService(mapper,
            new MockEnvironment()
                .withProperty("gemini.api-key", "")
                .withProperty("reel.output-dir", outputDirectory.toString()));

        JsonNode storyboard = mapper.readTree(generator.generateMotionStoryboard(
            "Desert night sky", "Find the Milky Way", "Dark adaptation matters",
            "Protect night vision. Use red light. Check the moon phase."));
        String encodedScenes = storyboard.path("scenes").toString();

        assertEquals(7, storyboard.path("scenes").size());
        assertTrue(encodedScenes.contains("Desert night sky"));
        assertTrue(encodedScenes.contains("Find the Milky Way"));
        assertTrue(encodedScenes.contains("Dark adaptation"));
        assertTrue(encodedScenes.contains("red light"));
        assertEquals("Desert night sky",
            storyboard.path("scenes").get(0).path("visualData").path("nodes").get(0).path("label").asText());
        assertEquals("Protect night vision. Use red light. Check the moon phase.",
            storyboard.path("scenes").get(3).path("visualData").path("before").path("text").asText());
    }

    @Test
    void acceptsThreeAndFiveGeminiScenes() throws Exception {
        assertEquals(3, parseGeminiStoryboardSceneCount(3, false));
        assertEquals(5, parseGeminiStoryboardSceneCount(5, false));
    }

    @Test
    void trimsLargeGeminiStoryboardsAndPreservesFinalTakeaway() throws Exception {
        Object parsed = parseGeminiStoryboard(12, true);
        assertEquals(8, parsedScenes(parsed).size());
        Object finalScene = parsedScenes(parsed).get(7);
        Method visualType = finalScene.getClass().getDeclaredMethod("visualType");
        visualType.setAccessible(true);
        assertEquals("big_takeaway", visualType.invoke(finalScene));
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
        String[] visualTypes = {"flow_diagram", "code_card", "metric_bar", "before_after",
            "checklist", "big_takeaway"};
        for (int index = 0; index < sceneCount; index++) {
            String visualType = finalTakeaway && index == sceneCount - 1
                ? "big_takeaway" : visualTypes[index % (finalTakeaway ? visualTypes.length - 1 : visualTypes.length)];
            ObjectNode scene = mapper.createObjectNode()
                .put("visualType", visualType)
                .put("badge", finalTakeaway && index == sceneCount - 1 ? "TAKEAWAY" : "SYSTEM FLOW")
                .put("headline", finalTakeaway && index == sceneCount - 1
                    ? "One Last Thought" : "Connect Every Moving Part")
                .put("tone", "cool")
                .put("pace", "steady")
                .put("narration", "Pehle input ko samjho, phir process ko clearly map karte hain.");
            ObjectNode visualData = mapper.createObjectNode();
            switch (visualType) {
                case "flow_diagram" -> visualData.putArray("nodes").addObject().put("label", "Input");
                case "code_card" -> visualData.putArray("codeLines").add("const input = true;");
                case "metric_bar" -> visualData.putArray("metrics").addObject().put("label", "Focus").put("value", 75);
                case "before_after" -> visualData.putObject("before").put("label", "Before");
                case "checklist" -> visualData.putArray("items").addObject().put("label", "Check input");
                case "big_takeaway" -> visualData.put("takeaway", "Keep the main idea clear.");
                default -> throw new IllegalStateException("Unexpected visual type");
            }
            if ("before_after".equals(visualType)) visualData.putObject("after").put("label", "After");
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
}
