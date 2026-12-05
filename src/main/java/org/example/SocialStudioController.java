package org.example;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class SocialStudioController {
    private final AutoContentService autoContent;
    private final TelegramApprovalService approvals;

    public SocialStudioController(AutoContentService autoContent, TelegramApprovalService approvals) {
        this.autoContent = autoContent;
        this.approvals = approvals;
    }

    @PostMapping("/admin/social-studio/auto-generate")
    public ResponseEntity<AutoContentService.GeneratedReel> autoGenerate() {
        AutoContentService.GeneratedReel reel = autoContent.generateReel();
        approvals.sendApprovalPreviewIfReady(reel.postId());
        return ResponseEntity.status(HttpStatus.CREATED).body(reel);
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<Map<String, String>> invalidAction(RuntimeException exception) {
        return ResponseEntity.badRequest().body(Map.of("message", exception.getMessage()));
    }
}
