package org.example;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TelegramApprovalWebhookController {
    private final TelegramApprovalService approvals;

    public TelegramApprovalWebhookController(TelegramApprovalService approvals) {
        this.approvals = approvals;
    }

    @PostMapping(value = "/webhooks/telegram/instagram", consumes = "application/json")
    public ResponseEntity<Void> receive(@RequestBody byte[] payload,
            @RequestHeader(name = "X-Telegram-Bot-Api-Secret-Token", required = false) String secret) {
        if (!approvals.handleUpdate(payload, secret)) return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        return ResponseEntity.ok().build();
    }
}
