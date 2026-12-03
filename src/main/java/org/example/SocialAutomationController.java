package org.example;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.util.Map;

@RestController
public class SocialAutomationController {
    private final InstagramAutomationService automation;

    public SocialAutomationController(InstagramAutomationService automation) {
        this.automation = automation;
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
        long id = automation.createDraft(new InstagramAutomationService.Draft(
                request.title(), request.imageHeading(), request.imageSubheading(), request.caption(), request.scheduledAt()));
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
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/admin/social/posts/{id}/cancel")
    public ResponseEntity<Void> cancel(@PathVariable long id) {
        automation.cancel(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping(value = "/api/public/social-card/{id}.png", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> card(@PathVariable long id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(automation.publicImage(id));
    }

    @GetMapping(value = "/api/admin/social-card/{id}.png", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> adminCard(@PathVariable long id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(automation.image(id));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<Map<String, String>> invalidAction(RuntimeException exception) {
        return ResponseEntity.badRequest().body(Map.of("message", exception.getMessage()));
    }

    public record PublishingRequest(boolean enabled) { }

    public record DraftRequest(
            @NotBlank @Size(max = 180) String title,
            @NotBlank @Size(max = 180) String imageHeading,
            @NotBlank @Size(max = 240) String imageSubheading,
            @NotBlank @Size(max = 2200) String caption,
            @NotNull @Future OffsetDateTime scheduledAt) { }
}

