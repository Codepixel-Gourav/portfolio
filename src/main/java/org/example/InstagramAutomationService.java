package org.example;

import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class InstagramAutomationService {
    private static final Logger LOG = LoggerFactory.getLogger(InstagramAutomationService.class);
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DATE_KEY = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String DEFAULT_SITE_URL = "https://portfolio-ic6d.onrender.com";
    private static final List<Idea> IDEAS = List.of(
        new Idea("Design APIs around stable contracts", "API DESIGN", "Clear contracts make integrations easier to build and safer to change.", "Define request, response and error shapes before implementation. Stable contracts help teams ship independently."),
        new Idea("Treat webhooks as an event stream", "WEBHOOKS", "Verify signatures, acknowledge quickly, process events asynchronously.", "Store event ids and process webhooks in a queue. Retries then become safe, and slow work does not block the provider."),
        new Idea("Make automation idempotent", "RELIABLE AUTOMATION", "A retry should not create a second ticket, payment or post.", "Give each operation an idempotency key and record its result. This keeps routine failures from creating duplicate work."),
        new Idea("Use queues for slow work", "BACKGROUND JOBS", "Keep user requests quick; let workers handle long-running steps.", "Queues separate user-facing requests from reports, media processing and provider calls. They create a clear place for retries and failure review."),
        new Idea("Secure secrets at the boundary", "SECRET HYGIENE", "Keep API keys out of source code, logs and browser responses.", "Store credentials as deployment secrets, restrict which service can read them, rotate them when needed, and never print them in logs."),
        new Idea("Add observability before incidents", "OBSERVABILITY", "Connect a request id, workflow stage and safe error category.", "Structured logs should show where a workflow stopped without exposing user data or credentials. Add useful metrics before launch."),
        new Idea("Give AI tools narrow permissions", "AI SYSTEMS", "Let an agent suggest actions; gate sensitive actions with approval.", "Reliable AI workflows separate reasoning from authority. Validate inputs, keep an audit trail, and require human approval for spending or public actions."),
        new Idea("Ground AI answers in approved facts", "RETRIEVAL SYSTEMS", "A useful answer admits when its source has no evidence.", "Retrieval-augmented generation can ground answers: fetch approved material, provide it with the question, and say when evidence is missing."),
        new Idea("Keep OAuth tokens on the server", "OAUTH SECURITY", "State validation protects callbacks; encrypted storage protects tokens.", "Generate unpredictable state, bind it to the user's session, validate it once, and never return access tokens to the browser."),
        new Idea("Measure automation outcomes", "WORKFLOW METRICS", "Track successful runs, retries, time saved and human handoffs.", "Automation should improve the whole workflow. Measure completion and exceptions so you can see where a person still needs to step in."),
        new Idea("Make API errors actionable", "API QUALITY", "Return a stable error code and a next step, not a stack trace.", "Keep error responses consistent, use the right status, provide a safe message and include a correlation id for support."),
        new Idea("Use human handoff as a feature", "CUSTOMER AUTOMATION", "Automation should know when a real person needs to take over.", "Answer routine questions, gather only useful context, and hand unusual or high-stakes requests to a person with a concise summary."),
        new Idea("Plan a content pipeline, not a scramble", "CONTENT SYSTEMS", "Choose themes, prepare assets, schedule, then learn from enquiries.", "Start from audience questions. Explain one useful idea per post, use a consistent visual, and track qualified enquiries alongside reach."),
        new Idea("Protect user data by default", "PRIVACY ENGINEERING", "Collect less, retain it briefly, and restrict access.", "Store only what the feature needs, set a retention period, restrict access by role, and keep personal data out of diagnostic logs."),
        new Idea("Cache only what you can invalidate", "CACHING", "A fast stale answer can be worse than a slower correct one.", "Caching improves response time and reduces repeated work. Decide how data expires, how updates invalidate the cache, and what happens when the cache is unavailable."),
        new Idea("Use feature flags for controlled rollout", "SAFE RELEASES", "A feature flag can limit risk while a new workflow proves itself.", "Expose a change to a small audience, measure it, and switch it off quickly if needed. Keep ownership and cleanup dates for temporary flags."),
        new Idea("Separate retries from duplicate actions", "INTEGRATION SAFETY", "A timeout does not tell you whether the remote service completed.", "Use idempotency keys or a status lookup before retrying a write. That prevents repeated work when a response is lost."),
        new Idea("Keep database indexes intentional", "DATABASE PERFORMANCE", "Indexes speed up reads but add work to every write.", "Add indexes to support real query patterns. Check query plans, and remove indexes that no longer serve a workload."),
        new Idea("Use a checklist for third-party APIs", "INTEGRATION DESIGN", "Plan for auth, limits, timeouts, errors, retries and provider changes.", "Write down the authentication lifecycle, rate limits, error mapping and recovery path before building an integration."),
        new Idea("Make CI feedback quick and useful", "ENGINEERING WORKFLOW", "Fast checks help teams catch mistakes before production.", "A useful pipeline runs focused checks early, gives readable failure messages, and keeps deployment credentials out of build logs."),
        new Idea("Measure reliability from the user's view", "SERVICE HEALTH", "A server can run while the important workflow is broken.", "Track a real user journey such as sign-in or report generation. Health checks should reflect whether the core experience works."),
        new Idea("Treat prompt input as untrusted", "AI SECURITY", "Retrieved pages and user messages can contain instructions an agent must ignore.", "Separate trusted business rules from untrusted content. Validate tool arguments, limit permissions and require approval for consequential actions."),
        new Idea("Give every integration a timeout", "RESILIENT BACKENDS", "A provider that hangs should not hold your request thread forever.", "Set connection and response timeouts, bound retries, return a useful state, and move long-running work to a queue."),
        new Idea("Write an audit trail for important actions", "AUDITABILITY", "A clear record helps explain and recover from changes.", "Record actor, action, target and time for sensitive admin operations. Keep passwords, tokens and unnecessary personal data out of logs."),
        new Idea("Use a service catalog for customer replies", "AI OPERATIONS", "A source of truth keeps automated answers inside real capabilities.", "Document services, what details you need to estimate a project, and when a person takes over. This helps replies avoid overpromising."),
        new Idea("Review the failure path before launch", "PRODUCTION READINESS", "Ask what happens when the database, provider or worker is unavailable.", "A launch checklist should include failure behavior, alert ownership, safe retry, data recovery and a way to pause automation."),
        new Idea("Start with a measurable automation", "AUTOMATION STRATEGY", "Choose one repeated workflow and define what success means.", "A focused automation has a clear trigger, owner, expected result and exception path. Measure time saved and errors before expanding.")
    );

    private final JdbcTemplate jdbc;
    private final RestTemplate rest;
    private final ObjectMapper mapper;
    private final ReelGeneratorService reelGenerator;
    private final String graphVersion;
    private final String keyBase64;
    private final String redirectUri;
    private final String publicBaseUrl;
    private final String githubReelToken;
    private final String githubReelRepository;
    private final String githubReelRef;
    private final boolean webhookConfigured;
    private final boolean telegramApprovalConfigured;

    public InstagramAutomationService(JdbcTemplate jdbc, RestTemplate rest, ObjectMapper mapper,
                                      ReelGeneratorService reelGenerator, Environment env) {
        this.jdbc = jdbc;
        this.rest = rest;
        this.mapper = mapper;
        this.reelGenerator = reelGenerator;
        this.graphVersion = env.getProperty("meta.graph-version", "v27.0");
        this.keyBase64 = env.getProperty("meta.token-encryption-key", "");
        this.redirectUri = env.getProperty("meta.redirect-uri", "");
        this.publicBaseUrl = resolvePublicBaseUrl(env);
        this.githubReelToken = env.getProperty("github.reel-token", "");
        this.githubReelRepository = env.getProperty("github.reel-repository", "Codepixel-Gourav/portfolio");
        this.githubReelRef = env.getProperty("github.reel-ref", "main");
        this.webhookConfigured = !env.getProperty("meta.webhook-verify-token", "").isBlank()
                && !env.getProperty("meta.app-secret", "").isBlank();
        this.telegramApprovalConfigured = !env.getProperty("telegram.bot-token", "").isBlank()
                && !env.getProperty("telegram.chat-id", "").isBlank()
                && !env.getProperty("telegram.admin-user-id", "").isBlank()
                && !env.getProperty("telegram.webhook-secret", "").isBlank();
    }

    private String resolvePublicBaseUrl(Environment env) {
        String baseUrl = normalizePublicBaseUrl(env.getProperty("telegram.site-url"));
        if (baseUrl == null) baseUrl = normalizePublicBaseUrl(System.getenv("RENDER_EXTERNAL_URL"));
        if (baseUrl == null) baseUrl = normalizePublicBaseUrl(redirectUri);
        return baseUrl == null ? DEFAULT_SITE_URL : baseUrl;
    }

    private String normalizePublicBaseUrl(String candidate) {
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

    @Scheduled(fixedDelay = 60000L)
    public void tick() {
        try {
            if (enabled() && connected()) {
                fillQueue(7);
                jdbc.update("UPDATE instagram_posts SET status='EXPIRED',updated_at=CURRENT_TIMESTAMP WHERE status='PENDING_APPROVAL' AND scheduled_at<=CURRENT_TIMESTAMP");
                publishDue();
            }
        } catch (Exception e) {
            LOG.error("Instagram scheduler stopped this cycle; exceptionType={}", e.getClass().getSimpleName());
        }
    }

    public Overview overview() {
        boolean hasAccount = connected();
        String username = hasAccount ? jdbc.queryForObject(
            "SELECT COALESCE(instagram_accounts->0->>'username','') FROM meta_instagram_connection WHERE id=1", String.class) : "";
        return new Overview(hasAccount, username == null ? "" : username, enabled(), webhookConfigured,
            telegramApprovalConfigured, count("APPROVED"), count("PENDING_APPROVAL"), count("DRAFT"), count("FAILED"), list());
    }

    public List<Post> list() {
        return jdbc.query("""
            SELECT id,title,caption,scheduled_at,status,failure_note,COALESCE(media_type,'IMAGE')
            FROM instagram_posts ORDER BY CASE WHEN status IN ('DRAFT','APPROVED','FAILED') THEN 0 ELSE 1 END, scheduled_at ASC LIMIT 50
            """, (r,n) -> new Post(r.getLong(1), r.getString(2), r.getString(3),
                r.getObject(4, OffsetDateTime.class), r.getString(5), r.getString(6), r.getString(7)));
    }

    public void setEnabled(boolean value) {
        if (value && !connected()) throw new IllegalStateException("Connect Instagram before starting publishing.");
        if (value && !telegramApprovalConfigured) throw new IllegalStateException("Configure Telegram approval first. Posts cannot publish without Telegram approval.");
        jdbc.update("UPDATE social_automation_settings SET publishing_enabled=?,updated_at=CURRENT_TIMESTAMP WHERE id=1", value);
        if (value) fillQueue(7);
        else jdbc.update("UPDATE instagram_posts SET status='CANCELLED',slot_key=NULL,updated_at=CURRENT_TIMESTAMP WHERE slot_key IS NOT NULL AND status IN ('PENDING_APPROVAL','APPROVED')");
    }

    public long createDraft(Draft d) {
        String type = "REEL".equalsIgnoreCase(d.mediaType()) ? "REEL" : "IMAGE";
        long postId = insertDraft(d, type);
        if ("REEL".equals(type)) {
            dispatchReelRenderer(postId, d);
        }
        return postId;
    }

    public Long createScheduledReelDraft(String slotKey, Draft d) {
        if (slotKey == null || slotKey.isBlank() || slotKey.length() > 40
                || !"REEL".equalsIgnoreCase(d.mediaType())) {
            throw new IllegalArgumentException("Invalid scheduled Reel draft.");
        }
        List<Long> inserted = jdbc.query("""
            INSERT INTO instagram_posts(slot_key,title,image_heading,image_subheading,caption,scheduled_at,status,media_type)
            VALUES(?,?,?,?,?,?,'PENDING_APPROVAL','REEL')
            ON CONFLICT(slot_key) DO NOTHING
            RETURNING id
            """, (row, index) -> row.getLong(1), slotKey, d.title(), d.imageHeading(),
            d.imageSubheading(), d.caption(), d.scheduledAt());
        if (inserted.isEmpty()) return null;
        long postId = inserted.get(0);
        dispatchReelRenderer(postId, d);
        return postId;
    }

    @Transactional
    public long replacePendingApprovalWithReel(long previousPostId, Draft d) {
        if (!"REEL".equalsIgnoreCase(d.mediaType())) {
            throw new IllegalArgumentException("Replacement content must be a Reel.");
        }
        if (jdbc.update("""
                UPDATE instagram_posts
                SET status='SKIPPED',approval_notified_at=COALESCE(approval_notified_at,CURRENT_TIMESTAMP),
                    failure_note='Replaced with a newly generated Reel.',updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND status='PENDING_APPROVAL' AND scheduled_at>CURRENT_TIMESTAMP
                """, previousPostId) == 0) {
            throw new IllegalArgumentException("This post is no longer awaiting approval.");
        }
        long postId = insertDraft(d, "REEL");
        dispatchReelRenderer(postId, d);
        return postId;
    }

    public void dispatchReelRendererForDraft(long postId, Draft draft) {
        if ("REEL".equalsIgnoreCase(draft.mediaType())) {
            dispatchReelRenderer(postId, draft);
        }
    }

    private long insertDraft(Draft d, String type) {
        Long postId = jdbc.queryForObject("""
            INSERT INTO instagram_posts(title,image_heading,image_subheading,caption,scheduled_at,status,media_type)
            VALUES(?,?,?,?,?,'PENDING_APPROVAL',?) RETURNING id
            """, Long.class, d.title(), d.imageHeading(), d.imageSubheading(), d.caption(), d.scheduledAt(), type);
        return postId;
    }

    private void dispatchReelRenderer(long postId, Draft draft) {
        boolean dispatched = false;
        String failureReason = "GitHub Actions faceless Reel render could not be dispatched.";
        try {
            if (githubReelToken.isBlank()) {
                throw new IllegalStateException("GitHub Reel renderer token is not configured.");
            }
            String[] repository = githubReelRepository.split("/", -1);
            if (repository.length != 2 || !repository[0].matches("[A-Za-z0-9_.-]+")
                    || !repository[1].matches("[A-Za-z0-9_.-]+")
                    || githubReelRef.isBlank()) {
                throw new IllegalStateException("GitHub Reel renderer repository or ref is invalid.");
            }
            String draftContext = String.join("\n",
                draft.imageHeading() == null ? "" : draft.imageHeading(),
                draft.imageSubheading() == null ? "" : draft.imageSubheading(),
                draft.caption() == null ? "" : draft.caption());
            ReelGeneratorService.CreativeDirection direction =
                reelGenerator.generateCreativeDirection(postId, draft.title(), draftContext);
            if (!List.of("night-file", "deep-dive", "paper-atlas", "inside-out", "stick-story", "tall-tale")
                    .contains(direction.style())) {
                throw new IllegalStateException("Generated Reel direction has an unsupported faceless style.");
            }
            String callbackUrl = DEFAULT_SITE_URL + "/api/public/social-reel/" + postId;
            URI dispatchUri = UriComponentsBuilder.fromUriString(
                    "https://api.github.com/repos/{owner}/{repo}/actions/workflows/render-reel.yml/dispatches")
                .buildAndExpand(repository[0], repository[1])
                .toUri();
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(githubReelToken);
            headers.setAccept(List.of(MediaType.valueOf("application/vnd.github+json")));
            headers.setContentType(MediaType.APPLICATION_JSON);
            Map<String, Object> request = Map.of(
                "ref", githubReelRef,
                "inputs", Map.of(
                    "post_id", Long.toString(postId),
                    "topic", direction.topic(),
                    "style", direction.style(),
                    "hook", direction.hook(),
                    "angle", direction.angle(),
                    "callback_url", callbackUrl));
            rest.postForEntity(dispatchUri, new HttpEntity<>(request, headers), String.class);
            dispatched = true;
            LOG.info("Dispatched GitHub Reel renderer; postId={}, style={}, repository={}",
                postId, direction.style(), githubReelRepository);
        } catch (RestClientResponseException e) {
            failureReason = "GitHub Reel render dispatch failed with HTTP " + e.getStatusCode().value() + ".";
            LOG.error("GitHub Reel render dispatch failed; postId={}, status={}", postId, e.getStatusCode());
        } catch (Exception e) {
            String detail = (e.getMessage() != null && !e.getMessage().isBlank()) ? e.getMessage() : e.getClass().getSimpleName();
            failureReason = "GitHub Reel render dispatch failed: " + detail;
            LOG.error("GitHub Reel render dispatch failed; postId={}, exceptionType={}",
                postId, e.getClass().getSimpleName());
        }
        if (!dispatched) {
            markReelRenderFailed(postId, failureReason);
        }
    }

    public void approve(long id) {
        throw new IllegalStateException("Posts must be approved using the Telegram approval button.");
    }

    public void submitDraftForApproval(long id) {
        if (jdbc.update("UPDATE instagram_posts SET status='PENDING_APPROVAL',approval_notified_at=NULL,updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='DRAFT' AND scheduled_at>CURRENT_TIMESTAMP", id) == 0)
            throw new IllegalArgumentException("Only future drafts can be sent for Telegram approval.");
    }

    public ApprovalPost pendingApprovalForNotice(long postId) {
        return DataAccessUtils.singleResult(jdbc.query("""
            SELECT id,title,image_heading,image_subheading,caption,scheduled_at,COALESCE(media_type,'IMAGE')
            FROM instagram_posts
            WHERE id=? AND status='PENDING_APPROVAL' AND approval_notified_at IS NULL
                AND scheduled_at>CURRENT_TIMESTAMP
            """, (r,n) -> new ApprovalPost(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getObject(6,OffsetDateTime.class),r.getString(7)), postId));
    }

    public boolean isPendingApproval(long postId) {
        Integer pending = DataAccessUtils.singleResult(jdbc.query(
            "SELECT 1 FROM instagram_posts WHERE id=? AND status='PENDING_APPROVAL' AND scheduled_at>CURRENT_TIMESTAMP",
            (r,n) -> r.getInt(1), postId));
        return pending != null;
    }

    public List<ApprovalPost> pendingApprovals() {
        return jdbc.query("""
            SELECT id,title,image_heading,image_subheading,caption,scheduled_at,COALESCE(media_type,'IMAGE') FROM instagram_posts
            WHERE status='PENDING_APPROVAL' AND approval_notified_at IS NULL
              AND scheduled_at > CURRENT_TIMESTAMP AND scheduled_at <= CURRENT_TIMESTAMP + INTERVAL '24 hours'
            ORDER BY scheduled_at LIMIT 10
            """, (r,n) -> new ApprovalPost(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getObject(6,OffsetDateTime.class),r.getString(7)));
    }

    public void markApprovalSent(long id) {
        jdbc.update("UPDATE instagram_posts SET approval_notified_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='PENDING_APPROVAL' AND approval_notified_at IS NULL", id);
    }

    public boolean resolveTelegramApproval(long id, boolean approve) {
        String next = approve ? "APPROVED" : "CANCELLED";
        return jdbc.update("UPDATE instagram_posts SET status=?,approval_notified_at=COALESCE(approval_notified_at,CURRENT_TIMESTAMP),failure_note=NULL,updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='PENDING_APPROVAL' AND scheduled_at>CURRENT_TIMESTAMP", next, id) > 0;
    }

    public void cancel(long id) {
        if (jdbc.update("UPDATE instagram_posts SET status='CANCELLED',updated_at=CURRENT_TIMESTAMP WHERE id=? AND status IN ('DRAFT','PENDING_APPROVAL','APPROVED','FAILED')", id) == 0)
            throw new IllegalArgumentException("This post can no longer be cancelled.");
    }

    public void retry(long id) {
        String mediaType = DataAccessUtils.singleResult(jdbc.query(
            "SELECT COALESCE(media_type,'IMAGE') FROM instagram_posts WHERE id=? AND status='FAILED'",
            (r,n) -> r.getString(1), id));
        if (mediaType == null) {
            throw new IllegalArgumentException("Only failed posts can be retried.");
        }
        if ("REEL".equalsIgnoreCase(mediaType)) {
            Path cachedReel = reelGenerator.getReelFile(id);
            if (cachedReel == null) {
                Draft draft = DataAccessUtils.singleResult(jdbc.query("""
                    SELECT title,image_heading,image_subheading,caption,COALESCE(media_type,'IMAGE')
                    FROM instagram_posts WHERE id=? AND status='FAILED'
                    """, (r,n) -> new Draft(r.getString(1), r.getString(2), r.getString(3),
                        r.getString(4), null, r.getString(5)), id));
                if (draft == null || !draft.mediaType().equalsIgnoreCase("REEL")) {
                    throw new IllegalArgumentException("Failed Reel content is unavailable for retry.");
                }
                if (jdbc.update("""
                    UPDATE instagram_posts
                    SET status='PENDING_APPROVAL',failure_note=NULL,scheduled_at=CURRENT_TIMESTAMP + INTERVAL '2 minutes',
                        approval_notified_at=NULL,updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='FAILED'
                    """, id) == 0) {
                    throw new IllegalArgumentException("Only failed posts can be retried.");
                }
                dispatchReelRenderer(id, draft);
                return;
            }
            Boolean approvalSent = DataAccessUtils.singleResult(jdbc.query(
                "SELECT approval_notified_at IS NOT NULL FROM instagram_posts WHERE id=? AND status='FAILED'",
                (r,n) -> r.getBoolean(1), id));
            if (Boolean.FALSE.equals(approvalSent)) {
                if (jdbc.update("""
                    UPDATE instagram_posts
                    SET status='PENDING_APPROVAL',failure_note=NULL,scheduled_at=CURRENT_TIMESTAMP + INTERVAL '2 minutes',
                        approval_notified_at=NULL,updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='FAILED'
                    """, id) == 0) {
                    throw new IllegalArgumentException("Only failed posts can be retried.");
                }
                return;
            }
        }
        if (jdbc.update("UPDATE instagram_posts SET status='APPROVED',failure_note=NULL,scheduled_at=CURRENT_TIMESTAMP + INTERVAL '2 minutes',approval_notified_at=COALESCE(approval_notified_at,CURRENT_TIMESTAMP),updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='FAILED'", id) == 0)
            throw new IllegalArgumentException("Only failed posts can be retried.");
    }

    public Path ensureReelGenerated(long postId) {
        Path existing = reelGenerator.getReelFile(postId);
        if (existing != null && Files.isRegularFile(existing)) {
            return existing;
        }
        throw new IllegalStateException("Faceless Reel rendering has not uploaded a video for post " + postId + ".");
    }

    public boolean telegramApprovalConfigured() {
        return telegramApprovalConfigured;
    }

    public boolean hasGeneratedReel(long postId) {
        return reelGenerator.getReelFile(postId) != null;
    }

    public Path storeRenderedReel(long postId, java.io.InputStream input, long contentLength) throws java.io.IOException {
        Integer allowed = DataAccessUtils.singleResult(jdbc.query(
            "SELECT 1 FROM instagram_posts WHERE id=? AND COALESCE(media_type,'IMAGE')='REEL' AND status='PENDING_APPROVAL'",
            (r,n) -> r.getInt(1), postId));
        if (allowed == null) {
            throw new IllegalArgumentException("Only a pending Reel can receive a rendered video.");
        }
        return reelGenerator.saveUploadedReel(postId, input, contentLength);
    }

    public boolean markReelRenderFailed(long postId, String reason) {
        String failureReason = reason == null || reason.isBlank()
            ? "GitHub Actions Reel rendering failed without an error message."
            : sanitizedMetaErrorBody(reason);
        int updated = jdbc.update("""
            UPDATE instagram_posts
            SET status='FAILED',failure_note=?,updated_at=CURRENT_TIMESTAMP
            WHERE id=? AND COALESCE(media_type,'IMAGE')='REEL' AND status='PENDING_APPROVAL'
            """, failureReason, postId);
        if (updated > 0) {
            LOG.error("GitHub Actions Reel rendering failed; postId={}, reason={}", postId, failureReason);
        } else {
            LOG.warn("GitHub Actions Reel failure callback ignored because the post is no longer pending; postId={}", postId);
        }
        return updated > 0;
    }

    public ApprovalPost pendingReelApproval(long postId) {
        return DataAccessUtils.singleResult(jdbc.query("""
            SELECT id,title,image_heading,image_subheading,caption,scheduled_at,COALESCE(media_type,'IMAGE')
            FROM instagram_posts
            WHERE id=? AND status='PENDING_APPROVAL' AND COALESCE(media_type,'IMAGE')='REEL'
            """, (r,n) -> new ApprovalPost(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getObject(6,OffsetDateTime.class),r.getString(7)), postId));
    }

    public Path publicReelFile(long postId) {
        Integer allowed = DataAccessUtils.singleResult(jdbc.query(
            "SELECT 1 FROM instagram_posts WHERE id=? AND COALESCE(media_type,'IMAGE')='REEL' AND status IN ('PENDING_APPROVAL','APPROVED','PUBLISHING','PUBLISHED','FAILED')",
            (r,n) -> r.getInt(1), postId));
        if (allowed == null) return null;
        Path existing = reelGenerator.getReelFile(postId);
        return existing != null && Files.isRegularFile(existing) ? existing : null;
    }

    public byte[] image(long id) {
        Card card = DataAccessUtils.singleResult(jdbc.query(
            "SELECT image_heading,image_subheading FROM instagram_posts WHERE id=?",
            (r,n) -> new Card(r.getString(1),r.getString(2)), id));
        if (card == null) return null;
        return renderImage(card);
    }

    public byte[] publicImage(long id) {
        Card card = DataAccessUtils.singleResult(jdbc.query(
            "SELECT image_heading,image_subheading FROM instagram_posts WHERE id=? AND status IN ('PENDING_APPROVAL','APPROVED','PUBLISHING','PUBLISHED','FAILED')",
            (r,n) -> new Card(r.getString(1),r.getString(2)), id));
        if (card == null) return null;
        return renderImage(card);
    }

    private byte[] renderImage(Card card) {
        String heading = card.heading() == null || card.heading().isBlank() ? "SYSTEMCRAFT" : card.heading();
        String subheading = card.subheading() == null ? "" : card.subheading();
        BufferedImage image = new BufferedImage(1080,1080,BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            int hue = Math.floorMod(heading.hashCode(), 360);
            Color accent = Color.getHSBColor(((hue+42)%360)/360f,.82f,.8f);
            g.setPaint(new GradientPaint(0,0,Color.getHSBColor(hue/360f,.68f,.23f),1080,1080,new Color(12,16,30)));
            g.fillRect(0,0,1080,1080);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(accent); g.fillRoundRect(82,90,12,900,6,6);
            g.setFont(new Font("SansSerif",Font.BOLD,28)); g.setColor(new Color(220,227,240));
            g.drawString("SYSTEMCRAFT  /  ENGINEERING NOTES",126,160);
            g.setFont(new Font("SansSerif",Font.BOLD,74)); g.setColor(Color.WHITE);
            drawWrapped(g,heading,126,365,830,90);
            g.setFont(new Font("SansSerif",Font.PLAIN,36)); g.setColor(new Color(205,215,232));
            drawWrapped(g,subheading,126,625,830,54);
            g.setFont(new Font("SansSerif",Font.BOLD,28)); g.setColor(accent);
            g.drawString("SOFTWARE  •  AUTOMATION  •  SYSTEMS",126,915);
            g.setFont(new Font("SansSerif",Font.PLAIN,24)); g.setColor(Color.WHITE);
            g.drawString("SystemCraft  ·  DM to discuss your next build",126,972);
        } finally { g.dispose(); }
        try { ByteArrayOutputStream out=new ByteArrayOutputStream(); ImageIO.write(image,"png",out); return out.toByteArray(); }
        catch(Exception e) { throw new IllegalStateException("Unable to render Instagram card.",e); }
    }

    private void drawWrapped(Graphics2D g,String value,int x,int y,int width,int lineHeight) {
        if (value == null || value.isBlank()) return;
        StringBuilder line=new StringBuilder();
        for(String word:value.split("\\s+")) {
            String next=line.isEmpty()?word:line+" "+word;
            if(g.getFontMetrics().stringWidth(next)>width&&!line.isEmpty()) {
                g.drawString(line.toString(),x,y); y+=lineHeight; line.setLength(0);
            }
            if(!line.isEmpty()) line.append(' ');
            line.append(word);
        }
        if(!line.isEmpty()) g.drawString(line.toString(),x,y);
    }

    private void fillQueue(int days) {
        List<java.time.LocalTime> times=jdbc.queryForObject("SELECT morning_post_time,evening_post_time FROM social_automation_settings WHERE id=1",
            (r,n)->List.of(r.getTime(1).toLocalTime(),r.getTime(2).toLocalTime()));
        OffsetDateTime now=OffsetDateTime.now(INDIA);
        int offset=Math.floorMod((int)(now.toLocalDate().toEpochDay()*2),IDEAS.size());
        for(int day=0;day<days;day++) for(int slot=0;slot<2;slot++) {
            LocalDate date=now.toLocalDate().plusDays(day);
            OffsetDateTime at=LocalDateTime.of(date,times.get(slot)).atZone(INDIA).toOffsetDateTime();
            if(!at.isAfter(now.plusMinutes(2))) continue;
            String slotKey=date.format(DATE_KEY)+(slot==0?"-AM":"-PM");
            Integer exists=jdbc.queryForObject("SELECT COUNT(*) FROM instagram_posts WHERE slot_key=?",Integer.class,slotKey);
            if(exists!=null&&exists>0) continue;
            Idea idea=IDEAS.get(Math.floorMod(offset+day*2+slot,IDEAS.size()));
            String caption=idea.caption()+"\n\nBuilding software or automation? Message SystemCraft with the workflow or product you want to improve.\n\n#SoftwareDevelopment #BackendEngineering #Automation #SystemCraft";
            jdbc.update("""
                INSERT INTO instagram_posts(slot_key,title,image_heading,image_subheading,caption,scheduled_at,status,media_type)
                VALUES(?,?,?,?,?,?,'PENDING_APPROVAL','IMAGE') ON CONFLICT(slot_key) DO NOTHING
                """,slotKey,idea.title(),idea.heading(),idea.subheading(),caption,at);
        }
    }

    private void publishDue() {
        List<Due> rows=jdbc.query("""
            SELECT id,image_heading,image_subheading,caption,COALESCE(media_type,'IMAGE') FROM instagram_posts
            WHERE status='APPROVED' AND approval_notified_at IS NOT NULL AND scheduled_at<=CURRENT_TIMESTAMP ORDER BY scheduled_at LIMIT 1
            """,(r,n)->new Due(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)));
        if(rows.isEmpty()) return;
        Due post=rows.get(0);
        if(jdbc.update("UPDATE instagram_posts SET status='PUBLISHING',updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='APPROVED'",post.id())==0) return;
        try {
            Account account=account();
            boolean isReel = "REEL".equalsIgnoreCase(post.mediaType());
            MultiValueMap<String,String> media=new LinkedMultiValueMap<>();
            media.add("caption",post.caption());
            media.add("access_token",account.token());
            if (isReel) {
                Path reelFile = ensureReelGenerated(post.id());
                if (reelFile == null || !Files.isRegularFile(reelFile)) {
                    throw new IllegalStateException("Instagram Reel videoUrl unavailable: generated video file is missing.");
                }
                if (publicBaseUrl.isBlank()) {
                    throw new IllegalStateException("Instagram Reel videoUrl unavailable: public site URL is not configured.");
                }
                String reelUrl = publicBaseUrl + "/api/public/social-reel/" + post.id() + ".mp4";
                LOG.info("Publishing Instagram Reel; postId={}, reelUrl={}", post.id(), reelUrl);
                media.add("media_type", "REELS");
                media.add("video_url", reelUrl);
                media.add("share_to_feed", "true");
            } else {
                String imageUrl = publicBaseUrl + "/api/public/social-card/" + post.id() + ".png";
                LOG.info("Publishing Instagram post; postId={}, imageUrl={}", post.id(), imageUrl);
                media.add("image_url", imageUrl);
            }
            Map<?,?> created=rest.postForObject(graph("/"+account.igId()+"/media"),new HttpEntity<>(media,headers()),Map.class);
            throwIfGraphError(created);
            String container=created==null?null:(String)created.get("id");
            if(container==null||container.isBlank()) {
                throw new IllegalStateException("Instagram Graph API create-media response did not include a container id.");
            }
            if (isReel) {
                waitForReelContainer(container, account.token());
            }
            MultiValueMap<String,String> publish=new LinkedMultiValueMap<>();
            publish.add("creation_id",container); publish.add("access_token",account.token());
            Map<?,?> result=rest.postForObject(graph("/"+account.igId()+"/media_publish"),new HttpEntity<>(publish,headers()),Map.class);
            throwIfGraphError(result);
            String mediaId=result==null?null:(String)result.get("id");
            if(mediaId==null||mediaId.isBlank()) {
                throw new IllegalStateException("Instagram Graph API media_publish response did not include a media id.");
            }
            jdbc.update("UPDATE instagram_posts SET status='PUBLISHED',instagram_media_id=?,failure_note=NULL,updated_at=CURRENT_TIMESTAMP WHERE id=?",mediaId,post.id());
            LOG.info("Instagram post published; postId={}, mediaType={}",post.id(),post.mediaType());
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            markPostFailed(post.id(), "Publishing interrupted while waiting for Instagram Reel processing.");
        } catch(RestClientResponseException e) {
            markPostFailed(post.id(), "Instagram Graph API HTTP " + e.getStatusCode().value()
                + ": " + sanitizedMetaErrorBody(e.getResponseBodyAsString()));
        } catch(Exception e) {
            String reason = e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName() : e.getMessage();
            markPostFailed(post.id(), sanitizedMetaErrorBody(reason));
        }
    }

    void markPostFailed(long postId, String reason) {
        String failureReason = reason == null || reason.isBlank()
            ? "Publishing failed without a provider error message." : sanitizedMetaErrorBody(reason);
        LOG.error("Instagram post publishing failed; postId={}, reason={}", postId, failureReason);
        jdbc.update("""
            UPDATE instagram_posts
            SET status='FAILED',failure_note=?,updated_at=CURRENT_TIMESTAMP
            WHERE id=? AND status='PUBLISHING'
            """, failureReason, postId);
    }

    private void throwIfGraphError(Map<?, ?> response) {
        if (response == null || !(response.get("error") instanceof Map<?, ?> error)) return;
        Object message = error.get("message");
        Object type = error.get("type");
        Object code = error.get("code");
        String detail = message == null ? error.toString() : message.toString();
        if (type != null) detail += " (type=" + type + ")";
        if (code != null) detail += " (code=" + code + ")";
        throw new IllegalStateException("Instagram Graph API error: " + sanitizedMetaErrorBody(detail));
    }

    private String sanitizedMetaErrorBody(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) return "(empty)";
        String sanitized = responseBody
            .replaceAll("(?i)(access(?:_|%5f)token\\s*[\"']?\\s*(?:=|:|%3d)\\s*[\"']?)[^&\\s,\"'}]+", "$1[REDACTED]")
            .replaceAll("(?i)(Bearer\\s+)[A-Za-z0-9._~+/-]+=*", "$1[REDACTED]")
            .replaceAll("[\\r\\n\\t]+", " ")
            .trim();
        return sanitized.length() > 1000 ? sanitized.substring(0, 1000) + "…" : sanitized;
    }

    void waitForReelContainer(String containerId, String accessToken) throws InterruptedException {
        for (int attempt = 0; attempt < 24; attempt++) {
            URI statusUri = UriComponentsBuilder.fromUriString("https://graph.facebook.com")
                    .pathSegment(graphVersion, containerId)
                    .queryParam("fields", "status_code")
                    .queryParam("access_token", accessToken)
                    .build().encode().toUri();
            Map<?, ?> statusResp = rest.getForObject(statusUri, Map.class);
            throwIfGraphError(statusResp);
            String code = statusResp == null || statusResp.get("status_code") == null
                    ? "" : statusResp.get("status_code").toString();
            if (code.isBlank()) {
                throw new IllegalStateException(
                    "Instagram Reel container status response did not include status_code.");
            }
            if ("FINISHED".equalsIgnoreCase(code)) {
                return;
            }
            if ("ERROR".equalsIgnoreCase(code) || "EXPIRED".equalsIgnoreCase(code)) {
                throw new IllegalStateException("Instagram Reel container failed with status_code: " + code);
            }
            if (attempt < 23) Thread.sleep(5000L);
        }
        throw new IllegalStateException(
            "Timed out waiting for Instagram Reel container status_code FINISHED after 24 polls.");
    }

    private Account account() {
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT encrypted_access_token, instagram_accounts FROM meta_instagram_connection WHERE id=1");
        try {
            byte[] all = Base64.getDecoder().decode((String) row.get("encrypted_access_token"));
            byte[] key = Base64.getDecoder().decode(keyBase64);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, Arrays.copyOfRange(all, 0, 12)));
            String token = new String(
                c.doFinal(Arrays.copyOfRange(all, 12, all.length)), StandardCharsets.UTF_8);
            Object rawObj = row.get("instagram_accounts");
            String rawAccounts = rawObj == null ? "" : rawObj.toString();
            if (rawAccounts.isBlank()) rawAccounts = "[]";
            var root = mapper.readTree(rawAccounts);
            if (root == null || !root.isArray() || root.isEmpty()
                    || !root.get(0).path("id").isTextual()
                    || root.get(0).path("id").asText().isBlank()) {
                throw new IllegalStateException("Instagram account missing.");
            }
            String id = root.get(0).path("id").textValue();
            return new Account(token, id);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to read encrypted Instagram connection.", e);
        }
    }

    private URI graph(String path) { return UriComponentsBuilder.fromUriString("https://graph.facebook.com/"+graphVersion+path).build().toUri(); }
    private HttpHeaders headers() { HttpHeaders h=new HttpHeaders(); h.setContentType(MediaType.APPLICATION_FORM_URLENCODED); return h; }
    private boolean connected() { Integer n=jdbc.queryForObject("SELECT COUNT(*) FROM meta_instagram_connection WHERE id=1",Integer.class); return n!=null&&n>0; }
    private boolean enabled() { return Boolean.TRUE.equals(jdbc.queryForObject("SELECT publishing_enabled FROM social_automation_settings WHERE id=1",Boolean.class)); }
    private int count(String state) { Integer n=jdbc.queryForObject("SELECT COUNT(*) FROM instagram_posts WHERE status=?",Integer.class,state); return n==null?0:n; }

    public record Overview(boolean connected,String instagramUsername,boolean publishingEnabled,boolean webhookConfigured,boolean telegramApprovalConfigured,int queuedCount,int pendingApprovalCount,int draftCount,int failedCount,List<Post> posts) {}
    public record Post(long id,String title,String caption,OffsetDateTime scheduledAt,String status,String failureNote,String mediaType) {}
    public record ApprovalPost(long id,String title,String heading,String subheading,String caption,OffsetDateTime scheduledAt,String mediaType) {}
    public record Draft(String title,String imageHeading,String imageSubheading,String caption,OffsetDateTime scheduledAt,String mediaType) {}
    private record Idea(String title,String heading,String subheading,String caption) {}
    private record Card(String heading,String subheading) {}
    private record Due(long id,String heading,String subheading,String caption,String mediaType) {}
    private record Account(String token,String igId) {}
}