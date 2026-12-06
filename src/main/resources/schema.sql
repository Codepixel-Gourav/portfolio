CREATE TABLE IF NOT EXISTS portfolio_content (
    id SMALLINT PRIMARY KEY,
    content_json JSONB NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT portfolio_content_singleton CHECK (id = 1)
);

CREATE TABLE IF NOT EXISTS meta_instagram_connection (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    encrypted_access_token TEXT NOT NULL,
    client_business_id TEXT NOT NULL,
    instagram_accounts JSONB NOT NULL,
    configuration_id TEXT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Social automation tables follow.

CREATE TABLE IF NOT EXISTS social_automation_settings (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    publishing_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    morning_post_time TIME NOT NULL DEFAULT '11:00',
    evening_post_time TIME NOT NULL DEFAULT '19:00',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO social_automation_settings (id, publishing_enabled)
VALUES (1, FALSE)
ON CONFLICT (id) DO NOTHING;

CREATE TABLE IF NOT EXISTS instagram_posts (
    id BIGSERIAL PRIMARY KEY,
    slot_key VARCHAR(40) UNIQUE,
    title VARCHAR(180) NOT NULL,
    image_heading VARCHAR(180) NOT NULL,
    image_subheading VARCHAR(240) NOT NULL,
    caption TEXT NOT NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'DRAFT',
    media_type VARCHAR(16) NOT NULL DEFAULT 'IMAGE',
    instagram_media_id TEXT,
    failure_note TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
ALTER TABLE instagram_posts ADD COLUMN IF NOT EXISTS approval_notified_at TIMESTAMPTZ;
ALTER TABLE instagram_posts ADD COLUMN IF NOT EXISTS media_type VARCHAR(16) NOT NULL DEFAULT 'IMAGE';
ALTER TABLE instagram_posts ALTER COLUMN failure_note TYPE TEXT;
-- Existing automatically approved queue rows must be reviewed before they can publish.
UPDATE instagram_posts SET status='PENDING_APPROVAL',updated_at=CURRENT_TIMESTAMP
WHERE status='APPROVED' AND approval_notified_at IS NULL;
CREATE INDEX IF NOT EXISTS idx_instagram_posts_due ON instagram_posts (scheduled_at) WHERE status = 'APPROVED';

CREATE TABLE IF NOT EXISTS used_topics (
    id BIGSERIAL PRIMARY KEY,
    post_id BIGINT NOT NULL UNIQUE REFERENCES instagram_posts(id) ON DELETE CASCADE,
    topic VARCHAR(180) NOT NULL,
    style VARCHAR(32) NOT NULL,
    hook VARCHAR(240) NOT NULL,
    angle VARCHAR(500) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_used_topics_recent ON used_topics (created_at DESC);

CREATE TABLE IF NOT EXISTS instagram_webhook_events (
    event_id VARCHAR(240) PRIMARY KEY,
    event_type VARCHAR(24) NOT NULL,
    processing_status VARCHAR(24) NOT NULL DEFAULT 'RECEIVED',
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    processed_at TIMESTAMPTZ,
    failure_note VARCHAR(180)
);
