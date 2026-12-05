package org.example;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.util.UriComponentsBuilder;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

@Service
public class ReelGeneratorService {
    private static final Logger LOG = LoggerFactory.getLogger(ReelGeneratorService.class);
    private static final String GEMINI_ENDPOINT =
        "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent";
    private static final String DEFAULT_MODEL = "gemini-3.5-flash-lite";
    private static final String DEFAULT_VOICE = "en-us";
    private static final String DEFAULT_OUTPUT_DIR = "/tmp/systemcraft-reels";
    private static final int WIDTH = 1080;
    private static final int HEIGHT = 1920;
    private static final long MAX_REEL_UPLOAD_BYTES = 100L * 1024L * 1024L;
    private static final Set<String> STORY_VISUAL_TYPES =
        Set.of("flow_diagram", "code_card", "metric_bar", "before_after", "checklist", "big_takeaway");
    private static final Set<String> STORY_TONES = Set.of("warm", "cool", "dark", "bright");
    private static final Set<String> STORY_PACES = Set.of("quick", "steady", "linger");

    private final ObjectMapper mapper;
    private final RestTemplate geminiClient;
    private final String geminiApiKey;
    private final String geminiModel;
    private final String voice;
    private final Path outputDirectory;

    public ReelGeneratorService(ObjectMapper mapper, Environment environment) {
        this.mapper = mapper;
        this.geminiApiKey = valueOrDefault(environment.getProperty("gemini.api-key"), "").trim();
        this.geminiModel = resolveGeminiModel(environment);
        this.voice = valueOrDefault(environment.getProperty("reel.voice"), DEFAULT_VOICE).trim();
        this.outputDirectory = Path.of(valueOrDefault(
            environment.getProperty("reel.output-dir"), DEFAULT_OUTPUT_DIR)).toAbsolutePath().normalize();

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(30));
        this.geminiClient = new RestTemplate(requestFactory);
    }

    public Path generateReel(long postId, String title, String heading, String subheading, String caption) {
        Path workDirectory = null;
        boolean interruptedDuringVoiceover = false;
        try {
            Files.createDirectories(outputDirectory);
            workDirectory = Files.createTempDirectory(outputDirectory, ".reel-" + postId + "-");

            ReelScript script = createScript(title, heading, subheading, caption);
            String narration = narrationFor(script);
            Path sourceAudioFile = workDirectory.resolve("voiceover-source.wav");
            try {
                createVoiceover(narration, sourceAudioFile, workDirectory);
            } catch (IOException | RuntimeException e) {
                LOG.warn("espeak-ng voiceover failed for postId={}; generating a silent audio track. message={}",
                    postId, e.getMessage(), e);
                createSilentAudio(sourceAudioFile, workDirectory);
            } catch (InterruptedException e) {
                interruptedDuringVoiceover = true;
                LOG.warn("espeak-ng voiceover was interrupted for postId={}; generating a silent audio track. message={}",
                    postId, e.getMessage(), e);
                createSilentAudio(sourceAudioFile, workDirectory);
            }
            Path audioFile = workDirectory.resolve("voiceover.m4a");
            normalizeAudio(sourceAudioFile, audioFile, workDirectory);

            List<Path> slides = new ArrayList<>();
            for (int i = 0; i < script.scenes().size(); i++) {
                Path slide = workDirectory.resolve(String.format(Locale.ROOT, "scene-%02d.png", i + 1));
                renderSlide(slide, script, i);
                slides.add(slide);
            }
            System.gc();

            double audioDuration = probeDuration(audioFile, workDirectory);
            double videoDuration = audioDuration + 0.25;
            Path concatFile = workDirectory.resolve("slides.txt");
            writeConcatList(concatFile, slides, script, videoDuration);

            Path temporaryReel = workDirectory.resolve("reel.mp4");
            String videoFilter = "scale=1080:1920:force_original_aspect_ratio=decrease,"
                + "pad=1080:1920:(ow-iw)/2:(oh-ih)/2,format=yuv420p";
            runProcess(List.of(
                "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                "-f", "concat", "-safe", "0", "-i", concatFile.toString(),
                "-i", audioFile.toString(),
                "-map", "0:v:0", "-map", "1:a:0",
                "-vf", videoFilter, "-r", "24",
                "-c:v", "libx264", "-profile:v", "main",
                "-preset", "ultrafast", "-crf", "28", "-threads", "1",
                "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k", "-ar", "44100", "-ac", "2",
                "-shortest", "-movflags", "+faststart", temporaryReel.toString()
            ), workDirectory, workDirectory.resolve("ffmpeg.log"), Duration.ofMinutes(3));
            if (!Files.isRegularFile(temporaryReel) || Files.size(temporaryReel) == 0) {
                throw new IOException("FFmpeg did not create the Reel file.");
            }

            Path reelFile = getOutputFile(postId);
            moveIntoPlace(temporaryReel, reelFile);
            if (interruptedDuringVoiceover) Thread.currentThread().interrupt();
            return reelFile;
        } catch (IOException e) {
            throw new IllegalStateException(
                "Unable to generate Reel for post " + postId + ": " + failureMessage(e), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                "Reel generation was interrupted for post " + postId + ": " + failureMessage(e), e);
        } finally {
            if (workDirectory != null) deleteTemporaryDirectory(workDirectory);
        }
    }

    public Path getReelFile(long postId) {
        Path reelFile = getOutputFile(postId);
        return Files.isRegularFile(reelFile) ? reelFile : null;
    }

    public String generateMotionStoryboard(String title, String heading, String subheading, String caption) {
        MotionStoryboard storyboard = geminiApiKey.isBlank()
            ? fallbackStoryboard(title, heading, subheading, caption)
            : createMotionStoryboard(title, heading, subheading, caption);
        try {
            return mapper.writeValueAsString(storyboard);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialize the Reel storyboard.", e);
        }
    }

    public Path saveUploadedReel(long postId, InputStream input, long contentLength) throws IOException {
        if (postId <= 0) throw new IllegalArgumentException("Invalid Reel post id.");
        if (contentLength > MAX_REEL_UPLOAD_BYTES) {
            throw new IllegalArgumentException("Uploaded Reel exceeds the 100 MB size limit.");
        }
        Files.createDirectories(outputDirectory);
        Path temporaryFile = Files.createTempFile(outputDirectory, ".reel-upload-" + postId + "-", ".mp4");
        boolean stored = false;
        try {
            long totalBytes = 0;
            byte[] buffer = new byte[8192];
            try (var output = Files.newOutputStream(temporaryFile)) {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    totalBytes += count;
                    if (totalBytes > MAX_REEL_UPLOAD_BYTES) {
                        throw new IllegalArgumentException("Uploaded Reel exceeds the 100 MB size limit.");
                    }
                    output.write(buffer, 0, count);
                }
            }
            if (totalBytes < 12 || !hasMp4FileTypeBox(temporaryFile)) {
                throw new IllegalArgumentException("Uploaded file is not a valid MP4 video.");
            }
            Path reelFile = getOutputFile(postId);
            moveIntoPlace(temporaryFile, reelFile);
            stored = true;
            return reelFile;
        } finally {
            if (!stored) Files.deleteIfExists(temporaryFile);
        }
    }

    private boolean hasMp4FileTypeBox(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            byte[] header = input.readNBytes(8);
            return header.length == 8
                && header[4] == 'f' && header[5] == 't' && header[6] == 'y' && header[7] == 'p';
        }
    }

    private MotionStoryboard createMotionStoryboard(String title, String heading, String subheading, String caption) {
        try {
            URI uri = UriComponentsBuilder.fromUriString(GEMINI_ENDPOINT)
                .queryParam("key", geminiApiKey)
                .buildAndExpand(geminiModel)
                .encode()
                .toUri();
            Map<String, Object> request = Map.of(
                "contents", List.of(Map.of("parts", List.of(Map.of(
                    "text", buildMotionStoryboardPrompt(title, heading, subheading, caption))))),
                "generationConfig", Map.of("responseMimeType", "application/json", "temperature", 0.7)
            );
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            JsonNode response = geminiClient.postForObject(uri, new HttpEntity<>(request, headers), JsonNode.class);
            return parseMotionStoryboard(response, title, heading, subheading, caption);
        } catch (RestClientResponseException e) {
            LOG.warn("Gemini Motion-UI storyboard request failed; model={}, status={}, responseBody={}",
                geminiModel, e.getStatusCode().value(), geminiErrorBody(e.getResponseBodyAsString()));
            return fallbackStoryboard(title, heading, subheading, caption);
        } catch (RestClientException | JsonProcessingException | IllegalArgumentException e) {
            LOG.warn("Gemini storyboard generation or parsing failed; using structured fallback. model={}, "
                + "exceptionType={}, message={}", geminiModel, e.getClass().getName(), e.getMessage(), e);
            return fallbackStoryboard(title, heading, subheading, caption);
        }
    }

    private String resolveGeminiModel(Environment environment) {
        String configuredModel = valueOrDefault(environment.getProperty("gemini.model"), DEFAULT_MODEL).trim();
        if (configuredModel.isBlank()) return DEFAULT_MODEL;
        String model = configuredModel.startsWith("models/")
            ? configuredModel.substring("models/".length()) : configuredModel;
        return model.isBlank() ? DEFAULT_MODEL : model;
    }

    private String geminiErrorBody(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) return "(empty)";
        return responseBody.replaceAll("[\\r\\n\\t]+", " ").trim();
    }

    private MotionStoryboard parseMotionStoryboard(JsonNode response, String title, String heading,
                                                     String subheading, String caption)
            throws JsonProcessingException {
        JsonNode responseText = response == null ? null
            : response.path("candidates").path(0).path("content").path("parts").path(0).path("text");
        if (responseText == null || !responseText.isTextual()) {
            throw new IllegalArgumentException("Gemini response did not contain a storyboard.");
        }
        String json = extractJsonObject(responseText.textValue());
        ObjectMapper lenientMapper = mapper.copy();
        lenientMapper.configure(JsonReadFeature.ALLOW_TRAILING_COMMA.mappedFeature(), true);
        lenientMapper.configure(JsonReadFeature.ALLOW_SINGLE_QUOTES.mappedFeature(), true);
        lenientMapper.configure(JsonReadFeature.ALLOW_UNQUOTED_FIELD_NAMES.mappedFeature(), true);
        lenientMapper.configure(JsonReadFeature.ALLOW_JAVA_COMMENTS.mappedFeature(), true);
        JsonNode storyboardNode = lenientMapper.readTree(json);
        JsonNode scenesNode = storyboardNode == null ? null : storyboardNode.path("scenes");
        if (scenesNode == null || !scenesNode.isArray() || scenesNode.size() < 3) {
            throw new IllegalArgumentException("Gemini storyboard must contain at least three scenes.");
        }

        List<JsonNode> selectedScenes = selectStoryboardScenes(scenesNode);
        List<MotionScene> scenes = new ArrayList<>();
        String previousVisualType = "";
        for (JsonNode scene : selectedScenes) {
            String visualType = cleanText(scene.path("visualType").asText(""), 32).toLowerCase(Locale.ROOT);
            String badge = cleanText(scene.path("badge").asText(""), 32);
            String headline = cleanText(scene.path("headline").asText(""), 5000);
            String narration = cleanText(scene.path("narration").asText(""), 5000);
            JsonNode visualDataNode = scene.path("visualData");
            if (!STORY_VISUAL_TYPES.contains(visualType) || visualType.equals(previousVisualType) || badge.isBlank()
                    || wordCount(badge) < 1 || wordCount(badge) > 2
                    || wordCount(headline) < 3 || wordCount(headline) > 6
                    || !hasVisualData(visualType, visualDataNode)
                    || wordCount(narration) < 10 || wordCount(narration) > 14
                    || !narration.matches("(?s).*\\p{Punct}$")
                    || narration.matches("(?i).*\\b(scene|storyboard|narration|video)\\b.*")) {
                throw new IllegalArgumentException("Gemini storyboard contains an invalid scene: visualType="
                    + visualType + ", badge=" + badge + ", headline=" + headline
                    + ", narrationWords=" + wordCount(narration));
            }
            String tone = cleanText(scene.path("tone").asText("warm"), 16).toLowerCase(Locale.ROOT);
            if (!STORY_TONES.contains(tone)) tone = "warm";
            String pace = cleanText(scene.path("pace").asText("steady"), 16).toLowerCase(Locale.ROOT);
            if (!STORY_PACES.contains(pace)) pace = "steady";
            Map<String, Object> visualData = lenientMapper.convertValue(
                visualDataNode, new TypeReference<>() {});
            scenes.add(new MotionScene(visualType, badge, tone, pace, headline, visualData, narration));
            previousVisualType = visualType;
        }
        String topic = firstNonBlank(cleanText(title, 140), cleanText(heading, 140),
            cleanText(subheading, 140), cleanText(caption, 140));
        return new MotionStoryboard(topic, List.copyOf(scenes));
    }

    private List<JsonNode> selectStoryboardScenes(JsonNode scenesNode) {
        List<JsonNode> selected = new ArrayList<>();
        for (int index = 0; index < Math.min(8, scenesNode.size()); index++) {
            selected.add(scenesNode.get(index));
        }
        JsonNode finalScene = scenesNode.get(scenesNode.size() - 1);
        if (scenesNode.size() > 8 && isStrongClosingScene(finalScene)) {
            selected.set(7, finalScene);
        }
        return selected;
    }

    private boolean isStrongClosingScene(JsonNode scene) {
        String visualType = scene.path("visualType").asText("");
        String closingText = (scene.path("badge").asText("") + " "
            + scene.path("headline").asText("")).toLowerCase(Locale.ROOT);
        return "big_takeaway".equals(visualType)
            || closingText.matches("(?s).*\\b(cta|takeaway|your turn|next step)\\b.*");
    }

    private boolean hasVisualData(String visualType, JsonNode data) {
        if (data == null || !data.isObject()) return false;
        return switch (visualType) {
            case "flow_diagram" -> data.path("nodes").isArray() && !data.path("nodes").isEmpty();
            case "code_card" -> data.path("codeLines").isArray() && !data.path("codeLines").isEmpty();
            case "metric_bar" -> data.path("metrics").isArray() && !data.path("metrics").isEmpty();
            case "before_after" -> data.path("before").isObject() && data.path("after").isObject();
            case "checklist" -> data.path("items").isArray() && !data.path("items").isEmpty();
            case "big_takeaway" -> data.path("takeaway").isTextual()
                && !data.path("takeaway").asText().isBlank();
            default -> false;
        };
    }

    private String extractJsonObject(String responseText) {
        String unfenced = responseText.replaceAll("(?s)```(?:json)?\\s*", "")
            .replace("```", "").trim();
        int start = unfenced.indexOf('{');
        if (start < 0) throw new IllegalArgumentException("Gemini response contains no JSON object.");
        boolean inString = false;
        boolean escaped = false;
        int depth = 0;
        for (int index = start; index < unfenced.length(); index++) {
            char current = unfenced.charAt(index);
            if (inString) {
                if (escaped) escaped = false;
                else if (current == '\\') escaped = true;
                else if (current == '"') inString = false;
                continue;
            }
            if (current == '"' || current == '\'') inString = true;
            else if (current == '{') depth++;
            else if (current == '}' && --depth == 0) return unfenced.substring(start, index + 1);
        }
        throw new IllegalArgumentException("Gemini response contains an incomplete JSON object.");
    }

    private MotionStoryboard fallbackStoryboard(String title, String heading, String subheading, String caption) {
        String topic = firstNonBlank(cleanSourceText(title), cleanSourceText(heading),
            cleanSourceText(subheading), cleanSourceText(caption), "A useful new idea");
        String fullTitle = firstNonBlank(cleanSourceText(title), "Your idea");
        String fullHeading = firstNonBlank(cleanSourceText(heading), fullTitle);
        String fullSubheading = firstNonBlank(cleanSourceText(subheading), fullHeading);
        String fullCaption = firstNonBlank(cleanSourceText(caption), fullSubheading);
        List<String> details = List.of(fullCaption);
        Map<String, Object> flowData = Map.of(
            "nodes", List.of(
                Map.of("id", "input", "label", fullTitle),
                Map.of("id", "focus", "label", fullHeading),
                Map.of("id", "result", "label", fullSubheading)),
            "edges", List.of(Map.of("from", "input", "to", "focus"),
                Map.of("from", "focus", "to", "result")));
        List<MotionScene> scenes = new ArrayList<>();
        scenes.add(fallbackScene("flow_diagram", "OVERVIEW", "bright", "Make The Flow Clear",
            flowData, "Suno, aaj ek useful idea ko simple tareeke se samajhte hain."));
        scenes.add(fallbackScene("code_card", "CODE", "cool", "Code With A Purpose",
            Map.of("language", "Concept", "codeLines", List.of(
                Map.of("text", "// " + fullTitle, "kind", "comment"),
                Map.of("text", "const focus = \"" + fullHeading + "\";", "kind", "keyword"),
                Map.of("text", "return focus;", "kind", "function"))),
            "Pehle, zaroori cheezon ko connect karo, tab poora flow aasaani se dikhega."));
        scenes.add(fallbackScene("metric_bar", "SIGNAL", "dark", "Progress Starts With Focus",
            Map.of("illustrative", true, "metrics", List.of(
                Map.of("label", "Focus", "value", 72),
                Map.of("label", "Clarity", "value", 88))),
            "Progress ko clearly dekho, chhote improvements milkar bada farq laate hain."));
        scenes.add(fallbackScene("before_after", "COMPARE", "warm", "Before Meets Better",
            Map.of("before", Map.of("label", "Before", "text", fullCaption),
                "after", Map.of("label", "After", "text", fullSubheading)),
            "Pehle aur baad ka farq dekho, clarity se behtar choices nikalti hain."));
        scenes.add(fallbackScene("checklist", "CHECKLIST", "cool", "Small Checks, Strong Results",
            Map.of("items", List.of(
                Map.of("label", fullHeading, "done", true),
                Map.of("label", fullSubheading, "done", true),
                Map.of("label", details.get(0), "done", false))),
            "Ek-ek check complete karo, phir result ko calmly verify kar lena."));
        scenes.add(fallbackScene("flow_diagram", "SYSTEM", "bright", "Connect Every Moving Part",
            Map.of("nodes", List.of(
                Map.of("id", "context", "label", fullHeading),
                Map.of("id", "action", "label", fullCaption),
                Map.of("id", "outcome", "label", fullSubheading)),
            "edges", List.of(Map.of("from", "context", "to", "action"),
                    Map.of("from", "action", "to", "outcome"))),
            "Is chhoti si baat ko yaad rakho, consistency se results improve hote hain."));
        scenes.add(fallbackScene("big_takeaway", "TAKEAWAY", "warm", "Clarity Changes Everything",
            Map.of("takeaway", fullSubheading, "supportingItems", List.of(fullTitle, details.get(0))),
            "Aap ise apne kaam mein try karo, phir apna experience zaroor share karna."));
        return new MotionStoryboard(topic, List.copyOf(scenes));
    }

    private MotionScene fallbackScene(String visualType, String badge, String tone, String headline,
                                      Map<String, Object> visualData, String narration) {
        String safeNarration = cleanText(narration, 500);
        if (wordCount(safeNarration) < 10 || wordCount(safeNarration) > 14) {
            throw new IllegalStateException("Fallback Reel narration must contain ten to fourteen spoken words.");
        }
        return new MotionScene(visualType, badge, tone, "steady", cleanText(headline, 100),
            visualData, safeNarration);
    }

    private String buildMotionStoryboardPrompt(String title, String heading, String subheading, String caption) {
        return """
            Create an engaging creator-grade vertical tech Reel storyboard grounded only in supplied information.
            Return JSON with 6 to 8 scenes. Every scene must have visualType (flow_diagram, code_card, metric_bar,
            before_after, checklist, or big_takeaway), badge (one or two words), headline (complete, punchy 3-6 words),
            visualData (a structured object with nodes/edges, codeLines, metrics, before/after, checklist items, or takeaway),
            narration, tone (warm, cool, dark, or bright), and pace (quick, steady, or linger).
            Use all six visual types across the storyboard when possible, and never repeat adjacent visual types.
            Narration must be a complete, conversational Hinglish sentence in Roman script with 10-14 words.
            Avoid fragments, filler, meta words, unsupported numbers, invented results, and generic repeated advice.
            If no factual metrics were supplied, metric bars must be marked illustrative and must not imply real results.
            Preserve meaningful input wording in visualData; do not shorten source sentences into fragments.
            Return only JSON. Do not wrap it in markdown fences.
            Example scene: {"visualType":"flow_diagram","badge":"SYSTEM FLOW","headline":"Connect Every Moving Part",
              "visualData":{"nodes":[{"id":"a","label":"Input"},{"id":"b","label":"Process"}],
              "edges":[{"from":"a","to":"b"}]},"narration":"Pehle input ko samjho, phir process ko clearly map karte hain.",
              "tone":"cool","pace":"steady"}.
            Title: %s
            Image heading: %s
            Image subheading: %s
            Caption: %s
            """.formatted(cleanSourceText(title), cleanSourceText(heading),
                cleanSourceText(subheading), cleanSourceText(caption));
    }

    private ReelScript createScript(String title, String heading, String subheading, String caption) {
        if (geminiApiKey.isBlank()) return fallbackScript(title, heading, subheading, caption);
        MotionStoryboard storyboard = createMotionStoryboard(title, heading, subheading, caption);
        return new ReelScript(storyboard.topic(), storyboard.scenes());
    }

    private ReelScript fallbackScript(String title, String heading, String subheading, String caption) {
        MotionStoryboard storyboard = fallbackStoryboard(title, heading, subheading, caption);
        return new ReelScript(storyboard.topic(), storyboard.scenes());
    }

    private void renderSlide(Path output, ReelScript script, int sceneIndex) throws IOException {
        MotionScene scene = script.scenes().get(sceneIndex);
        Color accent = switch (scene.tone()) {
            case "cool" -> new Color(73, 208, 255);
            case "dark" -> new Color(151, 124, 255);
            case "warm" -> new Color(255, 177, 80);
            default -> new Color(65, 224, 184);
        };
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setPaint(new GradientPaint(0, 0, new Color(11, 17, 34),
                WIDTH, HEIGHT, new Color(19, 27, 49)));
            graphics.fillRect(0, 0, WIDTH, HEIGHT);
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            graphics.setColor(new Color(24, 35, 61));
            graphics.fillOval(720, 210, 500, 500);
            graphics.setColor(new Color(15, 23, 42));
            graphics.fillOval(775, 265, 390, 390);
            graphics.setColor(accent);
            graphics.fillRoundRect(76, 230, 14, 1370, 7, 7);

            graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 30));
            graphics.setColor(new Color(220, 229, 244));
            graphics.drawString("SYSTEMCRAFT", 112, 124);
            graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 22));
            graphics.setColor(new Color(142, 158, 185));
            drawWrapped(graphics, script.topic(), 112, 164, 680, 30, 2);
            graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 24));
            graphics.setColor(accent);
            graphics.drawString(String.format(Locale.ROOT, "%02d  /  %02d",
                sceneIndex + 1, script.scenes().size()), 850, 124);

            int cursorY = 350;
            graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 26));
            graphics.setColor(accent);
            graphics.drawString(scene.badge().toUpperCase(Locale.ROOT), 112, cursorY);
            cursorY += 80;
            graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 72));
            graphics.setColor(Color.WHITE);
            cursorY = drawWrapped(graphics, scene.headline(), 112, cursorY, 830, 92, 3) + 54;

            graphics.setColor(accent);
            graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 27));
            graphics.drawString(scene.visualType().replace('_', ' ').toUpperCase(Locale.ROOT), 112, cursorY);
            cursorY += 48;
            graphics.setColor(new Color(208, 218, 235));
            graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 30));
            drawWrapped(graphics, scene.badge(), 112, cursorY, 830, 40, 2);

            graphics.setColor(new Color(28, 39, 64));
            graphics.fillRoundRect(112, 1660, 850, 2, 1, 1);
            graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 27));
            graphics.setColor(accent);
            drawWrapped(graphics, scene.narration(), 112, 1730, 850, 36, 2);
            graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 24));
            graphics.setColor(new Color(183, 195, 216));
            graphics.drawString("@systemcraft2026", 112, 1790);
        } finally {
            graphics.dispose();
        }
        if (!ImageIO.write(image, "png", output.toFile())) {
            throw new IOException("No PNG image writer is available.");
        }
    }

    private int drawWrapped(Graphics2D graphics, String text, int x, int y,
                            int maxWidth, int lineHeight, int maxLines) {
        String normalized = cleanText(text, 360);
        if (normalized.isBlank()) return y;
        Font originalFont = graphics.getFont();
        List<String> lines = List.of();
        int originalSize = originalFont.getSize();
        for (int size = originalSize; size >= 14; size -= 2) {
            graphics.setFont(originalFont.deriveFont((float) size));
            lines = wrapLines(normalized, maxWidth, graphics.getFontMetrics());
            if (lines.size() <= maxLines) break;
        }
        int scaledLineHeight = Math.max(graphics.getFontMetrics().getHeight(),
            Math.round(lineHeight * graphics.getFont().getSize2D() / originalSize));
        for (String line : lines) {
            graphics.drawString(line, x, y);
            y += scaledLineHeight;
        }
        graphics.setFont(originalFont);
        return y;
    }

    private List<String> wrapLines(String text, int maxWidth, java.awt.FontMetrics metrics) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : text.split("\\s+")) {
            if (metrics.stringWidth(word) > maxWidth) {
                if (!line.isEmpty()) {
                    lines.add(line.toString());
                    line.setLength(0);
                }
                StringBuilder fragment = new StringBuilder();
                for (int offset = 0; offset < word.length();) {
                    int codePoint = word.codePointAt(offset);
                    String character = new String(Character.toChars(codePoint));
                    if (!fragment.isEmpty()
                            && metrics.stringWidth(fragment.toString() + character) > maxWidth) {
                        lines.add(fragment.toString());
                        fragment.setLength(0);
                    }
                    fragment.append(character);
                    offset += Character.charCount(codePoint);
                }
                line.append(fragment);
                continue;
            }
            String candidate = line.isEmpty() ? word : line + " " + word;
            if (!line.isEmpty() && metrics.stringWidth(candidate) > maxWidth) {
                lines.add(line.toString());
                line.setLength(0);
            }
            if (!line.isEmpty()) line.append(' ');
            line.append(word);
        }
        if (!line.isEmpty()) lines.add(line.toString());
        return lines;
    }

    private void writeConcatList(Path concatFile, List<Path> slides, ReelScript script,
                                 double totalDuration) throws IOException {
        int totalWords = 0;
        List<Integer> sceneWeights = new ArrayList<>();
        for (MotionScene scene : script.scenes()) {
            int weight = wordCount(scene.narration());
            sceneWeights.add(Math.max(1, weight));
            totalWords += weight;
        }

        StringBuilder contents = new StringBuilder();
        double assignedDuration = 0;
        for (int i = 0; i < slides.size(); i++) {
            double sceneDuration = i == slides.size() - 1
                ? totalDuration - assignedDuration
                : totalDuration * sceneWeights.get(i) / totalWords;
            assignedDuration += sceneDuration;
            contents.append("file '").append(concatPath(slides.get(i))).append("'\n")
                .append("duration ")
                .append(String.format(Locale.ROOT, "%.6f", sceneDuration))
                .append('\n');
        }
        contents.append("file '").append(concatPath(slides.get(slides.size() - 1))).append("'\n");
        Files.writeString(concatFile, contents, StandardCharsets.UTF_8);
    }

    private double probeDuration(Path audioFile, Path workDirectory) throws IOException, InterruptedException {
        String output = runProcess(List.of(
            "ffprobe", "-v", "error", "-show_entries", "format=duration",
            "-of", "default=noprint_wrappers=1:nokey=1", audioFile.toString()
        ), workDirectory, workDirectory.resolve("ffprobe.log"), Duration.ofSeconds(30)).trim();
        try {
            double duration = Double.parseDouble(output);
            if (!Double.isFinite(duration) || duration <= 0) {
                throw new NumberFormatException("duration must be positive");
            }
            return duration;
        } catch (NumberFormatException e) {
            throw new IOException("Unable to determine generated voiceover duration.", e);
        }
    }

    private void createSilentAudio(Path audioFile, Path workDirectory)
            throws IOException, InterruptedException {
        runProcess(List.of(
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-f", "lavfi", "-i", "anullsrc=r=44100:cl=mono",
            "-t", "20", "-c:a", "pcm_s16le", audioFile.toString()
        ), workDirectory, workDirectory.resolve("silent-audio.log"), Duration.ofMinutes(1));
        if (!Files.isRegularFile(audioFile) || Files.size(audioFile) == 0) {
            throw new IOException("FFmpeg did not create the fallback audio file.");
        }
    }

    private void createVoiceover(String narration, Path audioFile, Path workDirectory)
            throws IOException, InterruptedException {
        runProcess(List.of(
            "espeak-ng", "-v", voice, "-w", audioFile.toString(), narration
        ), workDirectory, workDirectory.resolve("espeak-ng.log"), Duration.ofMinutes(2));
        if (!Files.isRegularFile(audioFile) || Files.size(audioFile) == 0) {
            throw new IOException("espeak-ng did not create a WAV audio file.");
        }
    }

    private void normalizeAudio(Path sourceAudioFile, Path audioFile, Path workDirectory)
            throws IOException, InterruptedException {
        runProcess(List.of(
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-i", sourceAudioFile.toString(), "-vn", "-af", "loudnorm=I=-16:TP=-1.5:LRA=11",
            "-ar", "44100", "-ac", "2", "-c:a", "aac", "-b:a", "128k",
            audioFile.toString()
        ), workDirectory, workDirectory.resolve("audio-normalize.log"), Duration.ofMinutes(1));
        if (!Files.isRegularFile(audioFile) || Files.size(audioFile) == 0) {
            throw new IOException("FFmpeg did not create the normalized AAC audio file.");
        }
    }

    private String runProcess(List<String> command, Path workDirectory, Path logFile,
                              Duration timeout) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command)
            .directory(workDirectory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(logFile.toFile())
            .start();
        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            throw e;
        }
        if (!finished) {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
            throw new IOException(command.get(0) + " timed out.");
        }

        String output = Files.exists(logFile)
            ? Files.readString(logFile, StandardCharsets.UTF_8).trim() : "";
        if (process.exitValue() != 0) {
            if (output.length() > 1200) output = output.substring(output.length() - 1200);
            throw new IOException(command.get(0) + " exited with code "
                + process.exitValue() + (output.isBlank() ? "." : ": " + output));
        }
        return output;
    }

    private String narrationFor(ReelScript script) {
        StringBuilder narration = new StringBuilder();
        for (MotionScene scene : script.scenes()) {
            narration.append(' ').append(scene.narration());
        }
        return narration.toString().trim();
    }

    private String concatPath(Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/').replace("'", "'\\''");
    }

    private void moveIntoPlace(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void deleteTemporaryDirectory(Path directory) {
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            LOG.warn("Unable to remove temporary Reel files; directory={}", directory, e);
        }
    }

    private Path getOutputFile(long postId) {
        return outputDirectory.resolve("reel-" + postId + ".mp4");
    }

    private int wordCount(String text) {
        String normalized = cleanText(text, 5000);
        return normalized.isBlank() ? 0 : normalized.split("\\s+").length;
    }

    private String cleanText(String value, int maxLength) {
        if (value == null) return "";
        String normalized = value.replaceAll("\\s+", " ").trim();
        return normalized.length() <= maxLength ? normalized : normalized.substring(0, maxLength).trim();
    }

    private String cleanSourceText(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }

    private String valueOrDefault(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private String failureMessage(Exception exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank() ? exception.getClass().getSimpleName() : message;
    }

    private record ReelScript(String topic, List<MotionScene> scenes) {}
    private record MotionStoryboard(String topic, List<MotionScene> scenes) {}
    private record MotionScene(String visualType, String badge, String tone, String pace,
                               String headline, Map<String, Object> visualData, String narration) {}
}
