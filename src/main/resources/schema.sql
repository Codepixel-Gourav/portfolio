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
