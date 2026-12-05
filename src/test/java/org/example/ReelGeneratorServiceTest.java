package org.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReelGeneratorServiceTest {
    @TempDir
    Path outputDirectory;

    @Test
    void fallbackStoryboardHasEightTopicMatchedBeatsWithLayoutAndNarration() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ReelGeneratorService generator = new ReelGeneratorService(mapper,
            new MockEnvironment()
                .withProperty("gemini.api-key", "")
                .withProperty("reel.output-dir", outputDirectory.toString()));

        JsonNode storyboard = mapper.readTree(generator.generateMotionStoryboard(
            "OAuth token workflows", "Secure integrations", "Keep credentials private", "Use server-side secrets."));

        assertEquals("OAuth token workflows", storyboard.path("topic").asText());
        assertEquals(8, storyboard.path("scenes").size());
        assertEquals("hook", storyboard.path("scenes").get(0).path("layout").asText());
        assertEquals("cta", storyboard.path("scenes").get(7).path("layout").asText());
        assertTrue(storyboard.path("scenes").get(0).path("headline").asText().contains("Secure"));
        assertTrue(storyboard.path("scenes").get(0).path("supportingPoints").isArray());
        assertTrue(storyboard.path("scenes").get(0).path("narration").asText().startsWith("Suno,"));
        for (JsonNode scene : storyboard.path("scenes")) {
            int words = scene.path("narration").asText().trim().split("\\s+").length;
            assertTrue(words >= 5 && words <= 10);
            assertTrue(scene.path("supportingPoints").size() >= 1);
            assertTrue(scene.path("pace").isTextual());
        }
    }

    @Test
    void richerTopicContextProducesTenBeatsAndUsesAllSuppliedFields() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ReelGeneratorService generator = new ReelGeneratorService(mapper,
            new MockEnvironment()
                .withProperty("gemini.api-key", "")
                .withProperty("reel.output-dir", outputDirectory.toString()));

        JsonNode storyboard = mapper.readTree(generator.generateMotionStoryboard(
            "Desert night sky", "Find the Milky Way", "Dark adaptation matters",
            "Protect night vision. Use red light. Check the moon phase."));
        String encodedScenes = storyboard.path("scenes").toString();

        assertEquals(10, storyboard.path("scenes").size());
        assertTrue(encodedScenes.contains("Desert night sky"));
        assertTrue(encodedScenes.contains("Find the Milky Way"));
        assertTrue(encodedScenes.contains("Dark adaptation"));
        assertTrue(encodedScenes.contains("red light"));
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
}
