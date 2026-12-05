package org.example;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

@Service
public class AutoContentService {
    private static final Logger LOG = LoggerFactory.getLogger(AutoContentService.class);
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter SLOT_KEY_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HH");

    private final IdeaHunterService ideaHunter;
    private final InstagramAutomationService automation;
    private final boolean scheduledContentEnabled;

    public AutoContentService(IdeaHunterService ideaHunter, InstagramAutomationService automation,
                              Environment environment) {
        this.ideaHunter = ideaHunter;
        this.automation = automation;
        this.scheduledContentEnabled =
            environment.getProperty("social.auto-content.enabled", Boolean.class, true);
    }

    public GeneratedReel generateReel() {
        requireTelegramApproval();
        IdeaHunterService.ContentIdea idea = ideaHunter.huntReelIdea();
        InstagramAutomationService.Draft draft = toDraft(idea);
        long postId = automation.createDraft(draft);
        return generated(postId, idea);
    }

    public GeneratedReel regeneratePendingPost(long previousPostId) {
        requireTelegramApproval();
        if (!automation.isPendingApproval(previousPostId)) {
            throw new IllegalArgumentException("This post is no longer awaiting approval.");
        }
        IdeaHunterService.ContentIdea idea = ideaHunter.huntReelIdea();
        InstagramAutomationService.Draft draft = toDraft(idea);
        long postId = automation.replacePendingApprovalWithReel(previousPostId, draft);
        automation.dispatchReelRendererForDraft(postId, draft);
        return generated(postId, idea);
    }

    @Scheduled(cron = "${social.auto-content.cron:0 0 11,19 * * *}", zone = "Asia/Kolkata")
    public void generateScheduledReel() {
        if (!scheduledContentEnabled) return;
        if (!automation.telegramApprovalConfigured()) {
            LOG.warn("Automatic content generation skipped because Telegram approval is not configured.");
            return;
        }

        String slotKey = "AUTO-" + ZonedDateTime.now(INDIA).format(SLOT_KEY_FORMAT);
        try {
            IdeaHunterService.ContentIdea idea = ideaHunter.huntReelIdea();
            InstagramAutomationService.Draft draft = toDraft(idea);
            Long postId = automation.createScheduledReelDraft(slotKey, draft);
            if (postId == null) {
                LOG.info("Automatic Reel already exists for schedule slot; slotKey={}", slotKey);
                return;
            }
            LOG.info("Created scheduled Reel for Telegram approval; postId={}, scheduledAt={}",
                postId, idea.suggestedScheduleTime());
        } catch (Exception e) {
            LOG.error("Automatic Reel generation failed; slotKey={}, exceptionType={}, message={}",
                slotKey, e.getClass().getSimpleName(), e.getMessage(), e);
        }
    }

    private void requireTelegramApproval() {
        if (!automation.telegramApprovalConfigured()) {
            throw new IllegalStateException(
                "Configure Telegram approval before creating autonomous Reel drafts.");
        }
    }

    private InstagramAutomationService.Draft toDraft(IdeaHunterService.ContentIdea idea) {
        OffsetDateTime schedule = idea.suggestedScheduleTime();
        if (!"REEL".equals(idea.postType()) || schedule == null
                || !schedule.isAfter(OffsetDateTime.now(INDIA).plusMinutes(15))) {
            throw new IllegalStateException("Idea Hunter returned an invalid Reel schedule.");
        }
        return new InstagramAutomationService.Draft(
            idea.title(), idea.graphicHeading(), idea.graphicSubheading(), idea.caption(), schedule, "REEL");
    }

    private GeneratedReel generated(long postId, IdeaHunterService.ContentIdea idea) {
        return new GeneratedReel(postId, idea.postType(), idea.title(), idea.graphicHeading(),
            idea.graphicSubheading(), idea.caption(), idea.suggestedScheduleTime());
    }

    public record GeneratedReel(
            long postId,
            String postType,
            String title,
            String graphicHeading,
            String graphicSubheading,
            String caption,
            OffsetDateTime suggestedScheduleTime) { }
}
