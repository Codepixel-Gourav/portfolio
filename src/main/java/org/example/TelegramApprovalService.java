package org.example;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

@Service
public class TelegramApprovalService {
    private static final Logger LOG = LoggerFactory.getLogger(TelegramApprovalService.class);
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DISPLAY_TIME = DateTimeFormatter.ofPattern("EEE, d MMM · h:mm a").withZone(INDIA);
    private static final String DEFAULT_SITE_URL = "https://portfolio-ic6d.onrender.com";
    private final InstagramAutomationService automation;
    private final AutoContentService autoContent;
    private final RestTemplate rest;
    private final ObjectMapper mapper;
    private final String botToken;
    private final String chatId;
    private final String adminUserId;
    private final String webhookSecret;
    private final String siteUrl;
    private volatile boolean webhookRegistered;

    public TelegramApprovalService(InstagramAutomationService automation, AutoContentService autoContent,
                                   RestTemplate rest, ObjectMapper mapper, Environment env) {
        this.automation = automation;
        this.autoContent = autoContent;
        this.rest = rest;
        this.mapper = mapper;
        this.botToken = env.getProperty("telegram.bot-token", "");
        this.chatId = env.getProperty("telegram.chat-id", "");
        this.adminUserId = env.getProperty("telegram.admin-user-id", "");
        this.webhookSecret = env.getProperty("telegram.webhook-secret", "");
        this.siteUrl = resolveSiteUrl(env);
    }

    @Scheduled(fixedDelay = 60000L, initialDelay = 15000L)
    public void sendPendingApprovals() {
        if (!configured()) return;
        if (!webhookRegistered && !registerWebhook()) return;
        for (InstagramAutomationService.ApprovalPost post : automation.pendingApprovals()) {
            if ("REEL".equalsIgnoreCase(post.mediaType())
                    && automation.externalReelRendererConfigured()
                    && !automation.hasGeneratedReel(post.id())) {
                continue;
            }
            try {
                sendApprovalNotice(post);
                automation.markApprovalSent(post.id());
            } catch (Exception e) {
                LOG.warn("Telegram post approval notice failed; postId={}, message={}, cause={}",
                    post.id(), e.getMessage(), e.getCause(), e);
            }
        }
    }

    public boolean handleUpdate(byte[] payload, String receivedSecret) {
        if (!configured() || receivedSecret == null || !constantTimeEquals(webhookSecret, receivedSecret)) return false;
        try {
            JsonNode callback = mapper.readTree(payload).path("callback_query");
            if (callback.isMissingNode()) return true;
            String callbackId = callback.path("id").asText("");
            String senderId = callback.path("from").path("id").asText("");
            String callbackChatId = callback.path("message").path("chat").path("id").asText("");
            String data = callback.path("data").asText("");
            if (callbackId.isBlank() || !adminUserId.equals(senderId) || !chatId.equals(callbackChatId)) {
                answer(callbackId, "This approval button is not assigned to your account.");
                return true;
            }
            String[] parts = data.split(":", -1);
            if (parts.length != 3 || !"post".equals(parts[0])
                    || !List.of("approve", "reject", "regenerate").contains(parts[1])) {
                answer(callbackId, "This button is invalid.");
                return true;
            }
            long id = Long.parseLong(parts[2]);
            if ("regenerate".equals(parts[1])) {
                if (!automation.isPendingApproval(id)) {
                    answer(callbackId, "This post is no longer awaiting approval.");
                    return true;
                }
                answer(callbackId, "Hunting a fresh topic and creating a new Reel for approval.");
                try {
                    AutoContentService.GeneratedReel replacement = autoContent.regeneratePendingPost(id);
                    sendApprovalPreviewIfReady(replacement.postId());
                } catch (Exception e) {
                    LOG.error("Telegram Reel regeneration failed; postId={}, exceptionType={}, message={}",
                        id, e.getClass().getSimpleName(), e.getMessage(), e);
                }
                return true;
            }
            boolean approve = "approve".equals(parts[1]);
            boolean changed = automation.resolveTelegramApproval(id, approve);
            answer(callbackId, changed
                ? (approve ? "Approved. It publishes at the scheduled time if Instagram publishing is enabled."
                    : "Rejected. It will not publish.")
                : "This post is no longer awaiting approval.");
            return true;
        } catch (Exception e) {
            LOG.warn("Telegram approval update could not be processed; exceptionType={}", e.getClass().getSimpleName());
            return false;
        }
    }

    public boolean sendApprovalPreviewIfReady(long postId) {
        if (!configured()) {
            throw new IllegalStateException("Telegram approval is not configured.");
        }
        InstagramAutomationService.ApprovalPost post = automation.pendingApprovalForNotice(postId);
        if (post == null) return false;
        if ("REEL".equalsIgnoreCase(post.mediaType())
                && automation.externalReelRendererConfigured()
                && !automation.hasGeneratedReel(postId)) {
            return false;
        }
        try {
            sendApprovalNotice(post);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to encode Telegram approval buttons.", e);
        }
        automation.markApprovalSent(postId);
        return true;
    }

    public boolean configured() {
        return !botToken.isBlank() && !chatId.isBlank() && !adminUserId.isBlank() && !webhookSecret.isBlank();
    }

    public void sendUploadedReelPreview(long postId) {
        if (!configured()) {
            LOG.warn("Uploaded Reel preview was not sent because Telegram approval is not configured; postId={}", postId);
            return;
        }
        InstagramAutomationService.ApprovalPost post = automation.pendingReelApproval(postId);
        if (post == null) {
            throw new IllegalStateException("Uploaded Reel is no longer awaiting approval.");
        }
        try {
            sendApprovalNotice(post);
            automation.markApprovalSent(postId);
        } catch (Exception e) {
            LOG.error("Uploaded Reel Telegram preview failed; postId={}, exceptionType={}",
                postId, e.getClass().getSimpleName());
            throw new IllegalStateException("Reel uploaded, but the Telegram approval preview could not be sent.");
        }
    }

    private void sendApprovalNotice(InstagramAutomationService.ApprovalPost post)
            throws JsonProcessingException {
        boolean reel = "REEL".equalsIgnoreCase(post.mediaType());
        String caption = "Post approval needed\n" + post.title() + "\nScheduled: " + DISPLAY_TIME.format(post.scheduledAt())
                + " India time\n\n" + post.caption();
        if (caption.length() > 1000) caption = caption.substring(0, 997) + "…";
        List<List<Map<String, String>>> buttons = List.of(
            List.of(Map.of("text", "Approve & schedule", "callback_data", "post:approve:" + post.id())),
            List.of(
                Map.of("text", "Regenerate fresh Reel", "callback_data", "post:regenerate:" + post.id()),
                Map.of("text", "Reject", "callback_data", "post:reject:" + post.id())));
        Map<String, Object> markup = Map.of("inline_keyboard", buttons);
        Map<?, ?> response;
        if (reel) {
            Path reelFile = automation.ensureReelGenerated(post.id());
            if (reelFile == null || !Files.isRegularFile(reelFile)) {
                throw new IllegalStateException("Generated Reel file is missing for post " + post.id() + ".");
            }
            LinkedMultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            body.add("chat_id", chatId);
            body.add("video", new FileSystemResource(reelFile));
            body.add("caption", caption);
            body.add("supports_streaming", "true");
            body.add("reply_markup", mapper.writeValueAsString(markup));
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.MULTIPART_FORM_DATA);
            response = rest.postForObject(api("sendVideo"),
                new HttpEntity<>(body, headers), Map.class);
        } else {
            Map<String, Object> body = Map.of(
                "chat_id", chatId,
                "photo", siteUrl + "/api/public/social-card/" + post.id() + ".png",
                "caption", caption,
                "reply_markup", markup);
            response = rest.postForObject(api("sendPhoto"), body, Map.class);
        }
        if (response == null || !Boolean.TRUE.equals(response.get("ok"))) throw new IllegalStateException("Telegram did not accept the approval notice.");
    }

    private void answer(String callbackId, String text) {
        if (callbackId.isBlank()) return;
        rest.postForObject(api("answerCallbackQuery"), Map.of("callback_query_id", callbackId, "text", text), Map.class);
    }

    private String api(String method) { return "https://api.telegram.org/bot" + botToken + "/" + method; }

    private String resolveSiteUrl(Environment env) {
        String site = normalizeSiteUrl(env.getProperty("telegram.site-url"));
        if (site == null) site = normalizeSiteUrl(System.getenv("RENDER_EXTERNAL_URL"));
        return site == null ? DEFAULT_SITE_URL : site;
    }

    private String normalizeSiteUrl(String candidate) {
        if (candidate == null || candidate.isBlank()) return null;
        try {
            URI uri = URI.create(candidate.trim());
            String host = uri.getHost();
            int port = uri.getPort();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null
                    || uri.getRawUserInfo() != null || port == 0 || port > 65535) {
                return null;
            }
            return new URI("https", null, host, port, null, null, null).toASCIIString();
        } catch (IllegalArgumentException | URISyntaxException e) {
            return null;
        }
    }

    private boolean registerWebhook() {
        try {
            Map<?, ?> response = rest.postForObject(api("setWebhook"), Map.of(
                    "url", siteUrl + "/webhooks/telegram/instagram",
                    "secret_token", webhookSecret,
                    "allowed_updates", List.of("callback_query")), Map.class);
            webhookRegistered = response != null && Boolean.TRUE.equals(response.get("ok"));
        } catch (Exception e) {
            LOG.warn("Telegram webhook registration failed; exceptionType={}", e.getClass().getSimpleName());
        }
        return webhookRegistered;
    }

    private boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }
}
