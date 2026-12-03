package org.example;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@RestController
public class SocialWebhookController {
    private static final Logger LOG = LoggerFactory.getLogger(SocialWebhookController.class);
    private final String verifyToken;
    private final String appSecret;
    private final String graphVersion;
    private final String encryptionKey;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RestTemplate rest;

    public SocialWebhookController(Environment env, JdbcTemplate jdbc, ObjectMapper mapper, RestTemplate rest) {
        this.verifyToken = env.getProperty("meta.webhook-verify-token", "");
        this.appSecret = env.getProperty("meta.app-secret", "");
        this.graphVersion = env.getProperty("meta.graph-version", "v27.0");
        this.encryptionKey = env.getProperty("meta.token-encryption-key", "");
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rest = rest;
    }

    @GetMapping("/webhooks/meta/instagram")
    public ResponseEntity<String> verify(@RequestParam(name="hub.mode", required=false) String mode,
            @RequestParam(name="hub.verify_token", required=false) String token,
            @RequestParam(name="hub.challenge", required=false) String challenge) {
        if (verifyToken.isBlank()) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body("Webhook verification is not configured.");
        if ("subscribe".equals(mode) && token != null && challenge != null && safeEquals(verifyToken, token)) {
            return ResponseEntity.ok(challenge);
        }
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Verification failed.");
    }

    @PostMapping(value="/webhooks/meta/instagram", consumes="application/json")
    public ResponseEntity<Void> receive(@RequestBody byte[] payload,
            @RequestHeader(name="X-Hub-Signature-256", required=false) String signature) {
        if (appSecret.isBlank() || !validSignature(payload, signature)) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        try {
            JsonNode root = mapper.readTree(payload);
            if (!"instagram".equals(root.path("object").asText())) return ResponseEntity.ok().build();
            boolean complete = true;
            for (JsonNode entry : root.path("entry")) {
                for (JsonNode item : entry.path("messaging")) {
                    boolean ok = processMessage(entry.path("id").asText(), item);
                    complete = complete && ok;
                }
                for (JsonNode item : entry.path("changes")) {
                    boolean ok = processComment(entry.path("id").asText(), item);
                    complete = complete && ok;
                }
            }
            return complete ? ResponseEntity.ok().build() : ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        } catch (Exception exception) {
            LOG.error("Instagram webhook payload handling failed; exceptionType={}", exception.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    private boolean processMessage(String accountId, JsonNode event) {
        JsonNode message = event.path("message");
        String eventId = message.path("mid").asText("");
        String senderId = event.path("sender").path("id").asText("");
        String text = message.path("text").asText("");
        if (eventId.isBlank() || senderId.isBlank() || text.isBlank() || message.path("is_echo").asBoolean(false)) return true;
        if (!claim(eventId, "DM")) return true;
        try {
            Account account = account();
            MultiValueMap<String,String> form = new LinkedMultiValueMap<>();
            form.add("recipient", mapper.writeValueAsString(Map.of("id", senderId)));
            form.add("message", mapper.writeValueAsString(Map.of("text", replyFor(text))));
            form.add("access_token", account.token());
            rest.postForObject(graph("/" + account.instagramUserId() + "/messages"), form, Map.class);
            processed(eventId);
            return true;
        } catch (Exception exception) {
            failed(eventId);
            LOG.error("Instagram DM reply failed; exceptionType={}", exception.getClass().getSimpleName());
            return false;
        }
    }

    private boolean processComment(String accountId, JsonNode change) {
        if (!"comments".equals(change.path("field").asText())) return true;
        JsonNode value = change.path("value");
        String commentId = value.path("id").asText("");
        String text = value.path("text").asText("");
        String senderId = value.path("from").path("id").asText("");
        if (commentId.isBlank() || text.isBlank() || senderId.isBlank() || accountId.equals(senderId)) return true;
        String eventId = "comment:" + commentId;
        if (!claim(eventId, "COMMENT")) return true;
        try {
            Account account = account();
            MultiValueMap<String,String> form = new LinkedMultiValueMap<>();
            form.add("message", "Thanks for engaging! If you are planning a software, API or automation project, send us a DM with the problem you want to solve.");
            form.add("access_token", account.token());
            rest.postForObject(graph("/" + commentId + "/replies"), form, Map.class);
            processed(eventId);
            return true;
        } catch (Exception exception) {
            failed(eventId);
            LOG.error("Instagram comment reply failed; exceptionType={}", exception.getClass().getSimpleName());
            return false;
        }
    }

    private String replyFor(String incoming) {
        String text = incoming.toLowerCase(java.util.Locale.ROOT);
        if (contains(text, "price", "pricing", "cost", "budget", "quote", "quotation")) {
            return "Thanks for reaching out to SystemCraft. Project pricing depends on scope and integrations, so we do not guess a quote in DMs. Share what you want to build, the key features and your target timeline; Gourav will review it and follow up.";
        }
        if (contains(text, "api", "backend", "automation", "software", "website", "app", "development", "service")) {
            return "Hi, thanks for contacting SystemCraft. We work on custom software development, backend systems, APIs and business automation. What are you trying to build or improve, which tools are involved, and what timeline are you targeting? Gourav can review the details and follow up.";
        }
        if (contains(text, "hi", "hello", "hey", "namaste")) {
            return "Hi! Thanks for messaging SystemCraft. We help with custom software, APIs, backend development and automation. Tell us what you are looking to build and we will point you in the right direction.";
        }
        return "Thanks for contacting SystemCraft. We provide custom software development, backend and API development, and automation services. What problem are you trying to solve? A short description and target timeline will help Gourav respond.";
    }

    private boolean claim(String eventId, String type) {
        int retry = jdbc.update("UPDATE instagram_webhook_events SET processing_status='RECEIVED',failure_note=NULL WHERE event_id=? AND processing_status='FAILED'", eventId);
        if (retry > 0) return true;
        return jdbc.update("INSERT INTO instagram_webhook_events(event_id,event_type) VALUES(?,?) ON CONFLICT(event_id) DO NOTHING",
                eventId, type) > 0;
    }

    private void processed(String id) {
        jdbc.update("UPDATE instagram_webhook_events SET processing_status='PROCESSED',processed_at=CURRENT_TIMESTAMP WHERE event_id=?", id);
    }

    private void failed(String id) {
        jdbc.update("UPDATE instagram_webhook_events SET processing_status='FAILED',failure_note='Provider reply failed.' WHERE event_id=?", id);
    }

    private boolean validSignature(byte[] body, String provided) {
        if (provided == null || !provided.startsWith("sha256=")) return false;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(appSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return safeEquals("sha256=" + HexFormat.of().formatHex(mac.doFinal(body)), provided);
        } catch (Exception exception) {
            return false;
        }
    }

    private boolean safeEquals(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    private Account account() throws Exception {
        Map<String,Object> row=jdbc.queryForMap("SELECT encrypted_access_token,instagram_accounts FROM meta_instagram_connection WHERE id=1");
        byte[] all=Base64.getDecoder().decode((String)row.get("encrypted_access_token"));
        byte[] key=Base64.getDecoder().decode(encryptionKey);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,java.util.Arrays.copyOfRange(all,0,12)));
        String token=new String(cipher.doFinal(java.util.Arrays.copyOfRange(all,12,all.length)),StandardCharsets.UTF_8);
        List<Map<String,Object>> accounts=mapper.readValue(row.get("instagram_accounts").toString(),new TypeReference<>() {});
        if(accounts.isEmpty()||!(accounts.getFirst().get("id") instanceof String id)) throw new IllegalStateException("Instagram account missing.");
        return new Account(token,id);
    }

    private URI graph(String path) {
        return UriComponentsBuilder.fromUriString("https://graph.facebook.com/" + graphVersion + path).build().toUri();
    }

    private boolean contains(String text,String... values) {
        for(String value:values) if(text.contains(value)) return true;
        return false;
    }

    private record Account(String token,String instagramUserId) {}
}
