package org.example;

import com.fasterxml.jackson.core.JsonProcessingException;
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
    private static final Set<String> STORY_LAYOUTS =
        Set.of("hook", "stat", "compare", "steps", "showcase", "callout", "cta");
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
            LOG.warn("Gemini Motion-UI storyboard generation failed; using topic-matched fallback. exceptionType={}",
                e.getClass().getSimpleName());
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
        String sanitized = responseBody.replaceAll("[\\r\\n\\t]+", " ").trim();
        return sanitized.length() > 1000 ? sanitized.substring(0, 1000) + "…" : sanitized;
    }

    private MotionStoryboard parseMotionStoryboard(JsonNode response, String title, String heading,
                                                     String subheading, String caption)
            throws JsonProcessingException {
        JsonNode responseText = response == null ? null
            : response.path("candidates").path(0).path("content").path("parts").path(0).path("text");
        if (responseText == null || !responseText.isTextual()) {
            throw new IllegalArgumentException("Gemini response did not contain a storyboard.");
        }
        JsonNode storyboardNode = mapper.readTree(responseText.textValue());
        JsonNode scenesNode = storyboardNode == null ? null : storyboardNode.path("scenes");
        if (scenesNode == null || !scenesNode.isArray()
                || scenesNode.size() < 8 || scenesNode.size() > 10) {
            throw new IllegalArgumentException("Gemini storyboard must contain eight to ten scenes.");
        }

        List<MotionScene> scenes = new ArrayList<>();
        Set<String> layouts = new java.util.HashSet<>();
        String previousLayout = "";
        for (JsonNode scene : scenesNode) {
            String layout = cleanText(scene.path("layout").asText(""), 24).toLowerCase(Locale.ROOT);
            String headline = cleanText(scene.path("headline").asText(""), 100);
            String narration = cleanText(scene.path("narration").asText(""), 320);
            List<String> points = new ArrayList<>();
            JsonNode pointNodes = scene.path("supportingPoints");
            if (pointNodes.isArray()) {
                for (JsonNode point : pointNodes) {
                    String text = cleanText(point.asText(""), 110);
                    if (!text.isBlank() && points.size() < 3) points.add(text);
                }
            }
            if (!STORY_LAYOUTS.contains(layout) || layout.equals(previousLayout)
                    || headline.isBlank() || points.isEmpty()
                    || wordCount(narration) < 5 || wordCount(narration) > 10) {
                throw new IllegalArgumentException("Gemini storyboard contains an incomplete or repetitive scene.");
            }
            String tone = cleanText(scene.path("tone").asText("warm"), 16).toLowerCase(Locale.ROOT);
            if (!STORY_TONES.contains(tone)) tone = "warm";
            String pace = cleanText(scene.path("pace").asText("steady"), 16).toLowerCase(Locale.ROOT);
            if (!STORY_PACES.contains(pace)) pace = "steady";
            layouts.add(layout);
            previousLayout = layout;
            scenes.add(new MotionScene(layout, tone, pace, headline, List.copyOf(points), narration));
        }
        if (layouts.size() < 5) {
            throw new IllegalArgumentException("Gemini storyboard does not use enough distinct visual layouts.");
        }
        if (!"hook".equals(scenes.get(0).layout())
                || !"cta".equals(scenes.get(scenes.size() - 1).layout())) {
            throw new IllegalArgumentException("Gemini storyboard must open with a hook and close with a CTA.");
        }
        String topic = firstNonBlank(cleanText(title, 140), cleanText(heading, 140),
            cleanText(subheading, 140), cleanText(caption, 140));
        return new MotionStoryboard(topic, List.copyOf(scenes));
    }

    private MotionStoryboard fallbackStoryboard(String title, String heading, String subheading, String caption) {
        String topic = firstNonBlank(cleanText(title, 180), cleanText(heading, 180),
            cleanText(subheading, 180), cleanText(caption, 180), "the submitted subject");
        String titlePhrase = shortPhrase(firstNonBlank(cleanText(title, 180), topic), 4);
        String headingPhrase = shortPhrase(firstNonBlank(cleanText(heading, 180), titlePhrase), 4);
        String subheadingPhrase = shortPhrase(firstNonBlank(cleanText(subheading, 180), headingPhrase), 4);
        List<String> captionPoints = extractContentPoints(caption);
        String firstPoint = shortPhrase(firstNonBlank(captionPoints.isEmpty() ? "" : captionPoints.get(0),
            subheadingPhrase), 4);
        String secondPoint = shortPhrase(firstNonBlank(captionPoints.size() < 2 ? "" : captionPoints.get(1),
            headingPhrase), 4);
        String thirdPoint = shortPhrase(firstNonBlank(captionPoints.size() < 3 ? "" : captionPoints.get(2),
            titlePhrase), 4);

        MotionScene hook = fallbackScene("hook", "bright", "quick", headingPhrase,
            List.of(titlePhrase, subheadingPhrase),
            "Suno, " + titlePhrase + " ka scene samajhte hain.");
        List<MotionScene> middleCandidates = List.of(
            fallbackScene("stat", "cool", "linger", subheadingPhrase, List.of(firstPoint, secondPoint),
                "Dekho, " + firstPoint + " yahan kaam aata hai."),
            fallbackScene("compare", "dark", "steady", titlePhrase, List.of(firstPoint, headingPhrase),
                "Agar " + titlePhrase + ", toh pehle ye check karo."),
            fallbackScene("steps", "warm", "quick", headingPhrase, List.of(firstPoint, secondPoint, thirdPoint),
                "Bas " + firstPoint + ", phir process smooth chalega."),
            fallbackScene("showcase", "cool", "linger", titlePhrase, List.of(subheadingPhrase, thirdPoint),
                "Yahin " + headingPhrase + " kaam aata hai."),
            fallbackScene("callout", "bright", "linger", firstPoint, List.of(headingPhrase, secondPoint),
                "Aap bhi " + secondPoint + " try karke dekho."),
            fallbackScene("stat", "dark", "steady", secondPoint, List.of(thirdPoint, subheadingPhrase),
                "Chhota sa change, aur kaafi kam tension."),
            fallbackScene("compare", "warm", "quick", thirdPoint, List.of(subheadingPhrase, firstPoint),
                "Is idea ko apne workflow mein test karke dekho."),
            fallbackScene("steps", "cool", "linger", secondPoint, List.of(headingPhrase, thirdPoint),
                "Ek baar " + thirdPoint + " try karo.")
        );
        int sceneCount = captionPoints.size() >= 3 ? 10 : captionPoints.size() == 2 ? 9 : 8;
        int start = Math.floorMod((title + heading + subheading + caption).hashCode(), middleCandidates.size());
        List<MotionScene> scenes = new ArrayList<>();
        scenes.add(hook);
        for (int index = 0; index < sceneCount - 2; index++) {
            scenes.add(middleCandidates.get((start + index) % middleCandidates.size()));
        }
        scenes.add(fallbackScene("cta", "warm", "steady", "Keep exploring " + titlePhrase,
            List.of(headingPhrase, firstPoint),
            "Aapke workflow mein ye chalega? Comment karke batao."));
        return new MotionStoryboard(topic, List.copyOf(scenes));
    }

    private MotionScene fallbackScene(String layout, String tone, String pace, String headline,
                                      List<String> points, String narration) {
        String safeNarration = cleanText(narration, 500);
        if (wordCount(safeNarration) < 5 || wordCount(safeNarration) > 10) {
            throw new IllegalStateException("Fallback Reel narration must contain five to ten spoken words.");
        }
        return new MotionScene(layout, tone, pace, cleanText(headline, 100),
            points.stream().filter(point -> !point.isBlank()).map(point -> cleanText(point, 110))
                .distinct().limit(3).toList(), safeNarration);
    }

    private List<String> extractContentPoints(String caption) {
        String text = cleanText(caption, 2200);
        if (text.isBlank()) return List.of();
        List<String> points = new ArrayList<>();
        for (String part : text.split("(?<=[.!?;])\\s+|\\s*[|•]\\s*")) {
            String point = cleanText(part, 110);
            if (!point.isBlank()) points.add(point);
            if (points.size() == 3) break;
        }
        return points.isEmpty() ? List.of(text) : List.copyOf(points);
    }

    private String shortPhrase(String text, int maxWords) {
        String normalized = cleanText(text, 220);
        if (normalized.isBlank()) return "this topic";
        String[] words = normalized.split("\\s+");
        String phrase = String.join(" ", java.util.Arrays.copyOf(words, Math.min(words.length, maxWords)))
            .replaceAll("^[\\p{Punct}]+|[\\p{Punct}]+$", "");
        return phrase.isBlank() ? "this topic" : phrase;
    }

    private String buildMotionStoryboardPrompt(String title, String heading, String subheading, String caption) {
        return """
            Create an original vertical video storyboard for the exact subject described in the supplied fields.
            This is a general topic-to-video generator: do not assume the subject is software, engineering, automation, or a product.
            Write spoken narration like a warm, engaging Indian creator talking naturally to the camera in conversational
            Hinglish: Hindi conversational phrasing with familiar English terms where they fit. Use Roman script, short
            complete lines, and punctuation for natural pauses. Keep each line to 5-10 spoken words so it can be delivered
            clearly and unhurriedly. Avoid formal language, robotic or meta phrases, filler, and long compound sentences.
            Choose the visual tone, rhythm, and scene sequence to fit this subject; vary layouts and avoid repeated boilerplate.
            Return only JSON shaped as {"scenes":[{"layout":"hook","tone":"bright","pace":"quick","headline":"...","supportingPoints":["..."],"narration":"..."}]}.
            Create 8 to 10 scenes, opening with a hook and closing with a topic-specific CTA. Each scene must use a different
            layout from its immediate neighbors, have one crisp headline,
            one to three short supporting points, and one conversational narration line of 5 to 10 spoken words.
            Set pace to quick, steady, or linger as a gentle delivery hint, not a fixed scene duration.
            Choose layouts only from hook, stat, compare, steps, showcase, callout, cta. Use a stat layout only for a supplied
            verifiable number or as a clearly labeled key signal; never invent metrics, sources, outcomes, or claims.
            Make every line directly specific to the title, heading, subheading, or caption. Preserve the user's language and names.
            Do not repeat generic hooks, workflow advice, calls to action, or unsupported facts. Keep text concise and legible.
            The scene order and pacing are yours to choose; vary the visual tone with warm, cool, dark, or bright.
            Title: %s
            Image heading: %s
            Image subheading: %s
            Caption: %s
            """.formatted(cleanText(title, 500), cleanText(heading, 500),
                cleanText(subheading, 700), cleanText(caption, 1200));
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
            graphics.drawString(scene.layout().toUpperCase(Locale.ROOT), 112, cursorY);
            cursorY += 80;
            graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 72));
            graphics.setColor(Color.WHITE);
            cursorY = drawWrapped(graphics, scene.headline(), 112, cursorY, 830, 92, 3) + 54;

            List<String> points = scene.supportingPoints();
            if ("stat".equals(scene.layout()) || "callout".equals(scene.layout())) {
                graphics.setColor(accent);
                graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 48));
                cursorY = drawWrapped(graphics, points.get(0), 112, cursorY, 830, 62, 4) + 32;
            } else if ("compare".equals(scene.layout())) {
                int columnWidth = 390;
                graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 24));
                graphics.setColor(accent);
                graphics.drawString("CONTEXT", 112, cursorY);
                graphics.drawString("DETAIL", 555, cursorY);
                cursorY += 44;
                graphics.setColor(new Color(208, 218, 235));
                graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 34));
                cursorY = Math.max(
                    drawWrapped(graphics, points.get(0), 112, cursorY, columnWidth, 48, 5),
                    drawWrapped(graphics, points.get(Math.min(1, points.size() - 1)),
                        555, cursorY, columnWidth, 48, 5)) + 36;
            } else {
                for (int i = 0; i < points.size(); i++) {
                    graphics.setColor(accent);
                    graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 29));
                    graphics.drawString(String.format(Locale.ROOT, "%02d", i + 1), 112, cursorY);
                    graphics.setColor(new Color(208, 218, 235));
                    graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 38));
                    cursorY = drawWrapped(graphics, points.get(i), 170, cursorY,
                        770, 52, 3) + 34;
                }
            }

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
    private record MotionScene(String layout, String tone, String pace, String headline,
                               List<String> supportingPoints, String narration) {}
}
