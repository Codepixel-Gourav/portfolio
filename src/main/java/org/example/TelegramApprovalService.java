package org.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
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
    private final InstagramAutomationService automation;
    private final RestTemplate rest;
    private final ObjectMapper mapper;
    private final String botToken;
    private final String chatId;
    private final String adminUserId;
    private final String webhookSecret;
    private final String siteUrl;
    private volatile boolean webhookRegistered;

    public TelegramApprovalService(InstagramAutomationService automation, RestTemplate rest, ObjectMapper mapper, Environment env) {
        this.automation = automation;
        this.rest = rest;
        this.mapper = mapper;
        this.botToken = env.getProperty("telegram.bot-token", "");
        this.chatId = env.getProperty("telegram.chat-id", "");
        this.adminUserId = env.getProperty("telegram.admin-user-id", "");
        this.webhookSecret = env.getProperty("telegram.webhook-secret", "");
        this.siteUrl = env.getProperty("telegram.site-url", System.getenv().getOrDefault("RENDER_EXTERNAL_URL", "https://portfolio-ic6d.onrender.com"));
    }

    @Scheduled(fixedDelay = 60000L, initialDelay = 15000L)
    public void sendPendingApprovals() {
        if (!configured()) return;
        if (!webhookRegistered && !registerWebhook()) return;
        for (InstagramAutomationService.ApprovalPost post : automation.pendingApprovals()) {
            try {
                sendPhoto(post);
                automation.markApprovalSent(post.id());
            } catch (Exception e) {
                LOG.warn("Telegram post approval notice failed; postId={}, exceptionType={}", post.id(), e.getClass().getSimpleName());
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
            if (parts.length != 3 || !"post".equals(parts[0]) || !("approve".equals(parts[1]) || "reject".equals(parts[1]))) {
                answer(callbackId, "This button is invalid.");
                return true;
            }
            long id = Long.parseLong(parts[2]);
            boolean approve = "approve".equals(parts[1]);
            boolean changed = automation.resolveTelegramApproval(id, approve);
            answer(callbackId, changed ? (approve ? "Approved. It will publish at its scheduled time." : "Rejected. It will not publish.") : "This post is no longer awaiting approval.");
            return true;
        } catch (Exception e) {
            LOG.warn("Telegram approval update could not be processed; exceptionType={}", e.getClass().getSimpleName());
            return false;
        }
    }

    public boolean configured() {
        return !botToken.isBlank() && !chatId.isBlank() && !adminUserId.isBlank() && !webhookSecret.isBlank();
    }

    private void sendPhoto(InstagramAutomationService.ApprovalPost post) {
        String site = System.getenv().getOrDefault("RENDER_EXTERNAL_URL", "https://portfolio-ic6d.onrender.com");
        String caption = "Post approval needed\n" + post.title() + "\nScheduled: " + DISPLAY_TIME.format(post.scheduledAt())
                + " India time\n\n" + post.caption();
        if (caption.length() > 1000) caption = caption.substring(0, 997) + "…";
        List<List<Map<String, String>>> buttons = List.of(List.of(
                Map.of("text", "Approve & schedule", "callback_data", "post:approve:" + post.id()),
                Map.of("text", "Reject", "callback_data", "post:reject:" + post.id())));
        Map<String, Object> markup = Map.of("inline_keyboard", buttons);
        Map<String, Object> body = Map.of(
                "chat_id", chatId,
                "photo", site + "/api/public/social-card/" + post.id() + ".png",
                "caption", caption,
                "reply_markup", markup);
        Map<?, ?> response = rest.postForObject(api("sendPhoto"), body, Map.class);
        if (response == null || !Boolean.TRUE.equals(response.get("ok"))) throw new IllegalStateException("Telegram did not accept the approval notice.");
    }

    private void answer(String callbackId, String text) {
        if (callbackId.isBlank()) return;
        rest.postForObject(api("answerCallbackQuery"), Map.of("callback_query_id", callbackId, "text", text), Map.class);
    }

    private String api(String method) { return "https://api.telegram.org/bot" + botToken + "/" + method; }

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
