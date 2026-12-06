package org.example;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.core.io.InputStreamResource;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.Map;

@RestController
public class SocialAutomationController {
    private static final Logger LOG = LoggerFactory.getLogger(SocialAutomationController.class);
    private final InstagramAutomationService automation;
    private final TelegramApprovalService approvals;
    private final String reelRenderSecret;

    public SocialAutomationController(InstagramAutomationService automation, TelegramApprovalService approvals,
                                      Environment environment) {
        this.automation = automation;
        this.approvals = approvals;
        this.reelRenderSecret = environment.getProperty("reel.render-secret", "");
    }

    @GetMapping("/api/admin/social/overview")
    public InstagramAutomationService.Overview overview() {
        return automation.overview();
    }

    @PutMapping("/api/admin/social/publishing")
    public InstagramAutomationService.Overview setPublishing(@Valid @RequestBody PublishingRequest request) {
        automation.setEnabled(request.enabled());
        return automation.overview();
    }

    @PostMapping("/api/admin/social/posts")
    public ResponseEntity<Map<String, Long>> createDraft(@Valid @RequestBody DraftRequest request) {
        String mediaType = "REEL".equalsIgnoreCase(request.mediaType()) ? "REEL" : "IMAGE";
        long id = automation.createDraft(new InstagramAutomationService.Draft(
                request.title(), request.imageHeading(), request.imageSubheading(), request.caption(),
                request.scheduledAt(), mediaType));
        return ResponseEntity.status(201).body(Map.of("id", id));
    }

    @PostMapping("/api/admin/social/posts/{id}/submit-approval")
    public ResponseEntity<Void> submitApproval(@PathVariable long id) {
        automation.submitDraftForApproval(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/admin/social/posts/{id}/retry")
    public ResponseEntity<Void> retry(@PathVariable long id) {
        automation.retry(id);
        approvals.sendApprovalPreviewIfReady(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/admin/social/posts/{id}/cancel")
    public ResponseEntity<Void> cancel(@PathVariable long id) {
        automation.cancel(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping(value = "/api/public/social-card/{id}.png", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> card(@PathVariable long id) {
        byte[] image = automation.publicImage(id);
        if (image == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(image);
    }

    @GetMapping(value = "/api/admin/social-card/{id}.png", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> adminCard(@PathVariable long id) {
        byte[] image = automation.image(id);
        if (image == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(image);
    }

    @GetMapping(value = "/api/public/social-reel/{id}.mp4", produces = "video/mp4")
    public ResponseEntity<InputStreamResource> reel(@PathVariable long id) throws IOException {
        Path reelFile = automation.publicReelFile(id);
        if (reelFile == null || !Files.isRegularFile(reelFile)) {
            return ResponseEntity.notFound().build();
        }
        try {
            long contentLength = Files.size(reelFile);
            InputStreamResource resource = new InputStreamResource(Files.newInputStream(reelFile));
            return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("video/mp4"))
                .contentLength(contentLength)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                    ContentDisposition.inline().filename("reel-" + id + ".mp4").build().toString())
                .body(resource);
        } catch (NoSuchFileException e) {
            return ResponseEntity.notFound().build();
        }
    }

    @PostMapping(value = "/api/public/social-reel/{postId}/upload", consumes = "video/mp4")
    public ResponseEntity<Map<String, String>> uploadReel(
            @PathVariable long postId,
            @RequestHeader(name = "X-Reel-Secret", required = false) String receivedSecret,
            HttpServletRequest request) throws IOException {
        if (!validReelRenderSecret(receivedSecret)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("message", "Invalid Reel upload credentials."));
        }
        if (request.getContentLengthLong() > 100L * 1024L * 1024L) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Map.of("message", "Uploaded Reel exceeds the 100 MB size limit."));
        }
        try {
            automation.storeRenderedReel(postId, request.getInputStream(), request.getContentLengthLong());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
        try {
            approvals.sendUploadedReelPreview(postId);
        } catch (IllegalStateException e) {
            LOG.error("Rendered Reel was stored but approval delivery failed; postId={}", postId);
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("message", e.getMessage()));
        }
        return ResponseEntity.ok(Map.of("status", "uploaded"));
    }

    @PostMapping(value = "/api/public/social-reel/{postId}/failure", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> reportReelRenderFailure(
            @PathVariable long postId,
            @RequestHeader(name = "X-Reel-Secret", required = false) String receivedSecret,
            @Valid @RequestBody ReelRenderFailureRequest request) {
        if (!validReelRenderSecret(receivedSecret)) return invalidReelRenderCredentials();
        if (!automation.markReelRenderFailed(postId, request.message())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("message", "The Reel is no longer pending approval; its status was not changed."));
        }
        return ResponseEntity.ok(Map.of("status", "failed", "message", "Reel render failure recorded."));
    }

    private boolean validReelRenderSecret(String receivedSecret) {
        return !reelRenderSecret.isBlank() && receivedSecret != null
            && MessageDigest.isEqual(reelRenderSecret.getBytes(StandardCharsets.UTF_8),
                receivedSecret.getBytes(StandardCharsets.UTF_8));
    }

    private ResponseEntity<Map<String, String>> invalidReelRenderCredentials() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
            .body(Map.of("message", "Invalid Reel failure callback credentials."));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<Map<String, String>> invalidAction(RuntimeException exception) {
        return ResponseEntity.badRequest().body(Map.of("message", exception.getMessage()));
    }

    public record ReelRenderFailureRequest(@NotBlank @Size(max = 1000) String message) { }

    public record PublishingRequest(boolean enabled) { }

    public record DraftRequest(
            @NotBlank @Size(max = 180) String title,
            @NotBlank @Size(max = 180) String imageHeading,
            @NotBlank @Size(max = 240) String imageSubheading,
            @NotBlank @Size(max = 2200) String caption,
            @NotNull @Future OffsetDateTime scheduledAt,
            @Size(max = 16) String mediaType) { }
}

