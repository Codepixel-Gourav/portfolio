package org.example;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@RestController
public class MetaOAuthController {
    private static final Logger LOGGER = LoggerFactory.getLogger(MetaOAuthController.class);
    private static final String STATE_SESSION_KEY = "meta_oauth_state";
    private static final byte[] SUCCESS_PAGE = ("<!doctype html><html><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>Instagram connected</title>"
            + "</head><body><main><h1>Instagram connection complete</h1>"
            + "<p>You can close this window and return to your portfolio.</p></main></body></html>")
            .getBytes(StandardCharsets.UTF_8);
    private static final byte[] ERROR_PAGE = ("<!doctype html><html><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>Connection incomplete</title>"
            + "</head><body><main><h1>Instagram connection was not completed</h1>"
            + "<p>Return to the portfolio admin and try again. No access token was displayed.</p></main></body></html>")
            .getBytes(StandardCharsets.UTF_8);

    private final String appId;
    private final String appSecret;
    private final String configId;
    private final String redirectUri;
    private final String graphVersion;
    private final String tokenEncryptionKey;
    private final JdbcTemplate jdbc;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom = new SecureRandom();

    public MetaOAuthController(
            @Value("${meta.app-id:}") String appId,
            @Value("${meta.app-secret:}") String appSecret,
            @Value("${meta.config-id:}") String configId,
            @Value("${meta.redirect-uri:}") String redirectUri,
            @Value("${meta.graph-version:v27.0}") String graphVersion,
            @Value("${meta.token-encryption-key:}") String tokenEncryptionKey,
            JdbcTemplate jdbc,
            RestTemplate restTemplate,
            ObjectMapper objectMapper) {
        this.appId = appId;
        this.appSecret = appSecret;
        this.configId = configId;
        this.redirectUri = redirectUri;
        this.graphVersion = graphVersion;
        this.tokenEncryptionKey = tokenEncryptionKey;
        this.jdbc = jdbc;
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
    }

    /** Starts the Meta OAuth flow. This endpoint is restricted to the portfolio admin. */
    @GetMapping("/api/admin/meta/connect")
    public ResponseEntity<Void> connect(HttpServletRequest request) {
        if (!oauthConfigurationPresent(false)) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }

        byte[] stateBytes = new byte[32];
        secureRandom.nextBytes(stateBytes);
        String state = Base64.getUrlEncoder().withoutPadding().encodeToString(stateBytes);
        request.getSession(true).setAttribute(STATE_SESSION_KEY, state);

        URI loginUri = UriComponentsBuilder.fromUriString("https://www.facebook.com/dialog/oauth")
                .queryParam("client_id", appId)
                .queryParam("config_id", configId)
                .queryParam("redirect_uri", redirectUri)
                .queryParam("response_type", "code")
                .queryParam("state", state)
                .queryParam("display", "popup")
                .queryParam("prompt", "login")
                .build()
                .encode()
                .toUri();

        return ResponseEntity.status(HttpStatus.FOUND).location(loginUri).build();
    }

    /** Meta redirects here with a short-lived authorization code; the token never reaches the browser. */
    @GetMapping("/auth/meta/callback")
    public ResponseEntity<byte[]> callback(
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String error,
            HttpServletRequest request) {
        if (error != null || code == null || code.isBlank() || state == null || state.isBlank()) {
            LOGGER.warn("Meta OAuth callback did not contain a usable authorization code and state, or the user denied access.");
            return errorPage(HttpStatus.BAD_REQUEST);
        }

        HttpSession session = request.getSession(false);
        Object expectedState = session == null ? null : session.getAttribute(STATE_SESSION_KEY);
        if (!(expectedState instanceof String expected)
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), state.getBytes(StandardCharsets.UTF_8))) {
            LOGGER.warn("Meta OAuth callback rejected because session state was missing or did not match; sessionPresent={}", session != null);
            return errorPage(HttpStatus.BAD_REQUEST);
        }
        session.removeAttribute(STATE_SESSION_KEY);

        if (!oauthConfigurationPresent(true)) {
            LOGGER.error("Meta OAuth callback is missing required Render configuration; appIdSet={}, appSecretSet={}, configIdSet={}, redirectUriSet={}, encryptionKeySet={}",
                    !appId.isBlank(), !appSecret.isBlank(), !configId.isBlank(), !redirectUri.isBlank(), !tokenEncryptionKey.isBlank());
            return errorPage(HttpStatus.SERVICE_UNAVAILABLE);
        }

        String stage = "token_exchange";
        try {
            String accessToken = exchangeCode(code);
            stage = "business_lookup";
            String businessId = fetchClientBusinessId(accessToken);
            stage = "instagram_account_lookup";
            List<InstagramAccount> accounts = fetchInstagramAccounts(accessToken);
            if (accounts.isEmpty()) {
                LOGGER.error("Meta OAuth returned no Instagram accounts assigned to the connected business.");
                return errorPage(HttpStatus.BAD_REQUEST);
            }
            String accountsJson = objectMapper.writeValueAsString(accounts);
            stage = "encrypted_database_store";
            jdbc.update("""
                    INSERT INTO meta_instagram_connection
                        (id, encrypted_access_token, client_business_id, instagram_accounts, configuration_id)
                    VALUES (1, ?, ?, ?::jsonb, ?)
                    ON CONFLICT (id) DO UPDATE SET
                        encrypted_access_token = EXCLUDED.encrypted_access_token,
                        client_business_id = EXCLUDED.client_business_id,
                        instagram_accounts = EXCLUDED.instagram_accounts,
                        configuration_id = EXCLUDED.configuration_id,
                        updated_at = CURRENT_TIMESTAMP
                    """, encrypt(accessToken), businessId, accountsJson, configId);
            return ResponseEntity.ok().header("Cache-Control", "no-store").header("Content-Type", "text/html; charset=utf-8")
                    .body(SUCCESS_PAGE);
        } catch (Exception exception) {
            // Log only the fixed stage and exception type. Never log the code, token, request URL, or response body.
            LOGGER.error("Meta OAuth callback failed at stage={} exceptionType={}", stage, exception.getClass().getSimpleName());
            if (exception instanceof RestClientResponseException responseException) {
                LOGGER.error("Meta OAuth API returned HTTP status {} at stage={}", responseException.getStatusCode().value(), stage);
            }
            return errorPage(HttpStatus.BAD_GATEWAY);
        }
    }

    private String exchangeCode(String code) {
        URI uri = UriComponentsBuilder.fromUriString("https://graph.facebook.com/" + graphVersion + "/oauth/access_token")
                .queryParam("client_id", appId)
                .queryParam("client_secret", appSecret)
                .queryParam("redirect_uri", redirectUri)
                .queryParam("code", code)
                .build()
                .encode()
                .toUri();
        Map<?, ?> response = restTemplate.getForObject(uri, Map.class);
        Object token = response == null ? null : response.get("access_token");
        if (!(token instanceof String accessToken) || accessToken.isBlank()) {
            throw new IllegalStateException("Meta did not return an access token.");
        }
        return accessToken;
    }

    private String fetchClientBusinessId(String accessToken) {
        Map<?, ?> response = graphGet("/me", accessToken, "fields", "client_business_id");
        Object businessId = response.get("client_business_id");
        if (!(businessId instanceof String id) || id.isBlank()) {
            throw new IllegalStateException("Meta did not return the business ID.");
        }
        return id;
    }

    private List<InstagramAccount> fetchInstagramAccounts(String accessToken) {
        Map<?, ?> response = graphGet("/me/assigned_instagram_accounts", accessToken, "fields", "id,username");
        Object data = response.get("data");
        if (!(data instanceof List<?> rows)) {
            throw new IllegalStateException("Meta did not return Instagram accounts.");
        }
        List<InstagramAccount> accounts = new ArrayList<>();
        for (Object row : rows) {
            if (row instanceof Map<?, ?> account
                    && account.get("id") instanceof String id && !id.isBlank()) {
                String username = account.get("username") instanceof String value ? value : "";
                accounts.add(new InstagramAccount(id, username));
            }
        }
        return accounts;
    }

    private Map<?, ?> graphGet(String path, String accessToken, String parameter, String value) {
        URI uri = UriComponentsBuilder.fromUriString("https://graph.facebook.com/" + graphVersion + path)
                .queryParam(parameter, value)
                .queryParam("access_token", accessToken)
                .build()
                .encode()
                .toUri();
        Map<?, ?> response = restTemplate.getForObject(uri, Map.class);
        if (response == null) {
            throw new IllegalStateException("Meta returned an empty response.");
        }
        return response;
    }

    private String encrypt(String accessToken) throws Exception {
        byte[] decodedKey = Base64.getDecoder().decode(tokenEncryptionKey);
        if (decodedKey.length != 32) {
            throw new IllegalStateException("The token encryption key must decode to 32 bytes.");
        }
        byte[] nonce = new byte[12];
        secureRandom.nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(decodedKey, "AES"), new GCMParameterSpec(128, nonce));
        byte[] ciphertext = cipher.doFinal(accessToken.getBytes(StandardCharsets.UTF_8));
        byte[] payload = new byte[nonce.length + ciphertext.length];
        System.arraycopy(nonce, 0, payload, 0, nonce.length);
        System.arraycopy(ciphertext, 0, payload, nonce.length, ciphertext.length);
        return Base64.getEncoder().encodeToString(payload);
    }

    private boolean oauthConfigurationPresent(boolean includeEncryptionKey) {
        if (appId.isBlank() || appSecret.isBlank() || configId.isBlank() || redirectUri.isBlank()
                || (includeEncryptionKey && tokenEncryptionKey.isBlank())) {
            return false;
        }
        try {
            URI uri = URI.create(redirectUri);
            return "https".equalsIgnoreCase(uri.getScheme()) && "/auth/meta/callback".equals(uri.getPath());
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private ResponseEntity<byte[]> errorPage(HttpStatus status) {
        return ResponseEntity.status(status).header("Cache-Control", "no-store")
                .header("Content-Type", "text/html; charset=utf-8").body(ERROR_PAGE);
    }

    public record InstagramAccount(String id, String username) { }
}
