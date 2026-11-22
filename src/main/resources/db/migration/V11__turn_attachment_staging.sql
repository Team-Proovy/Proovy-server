-- 2.20: TURN_ATTACHMENT 확정 업로드의 불투명 UUID attachment_id 스테이징 및 run/turn 원자적 귀속
CREATE TABLE turn_attachment_staging (
    attachment_id               UUID         PRIMARY KEY,
    asset_id                    BIGINT       NOT NULL UNIQUE REFERENCES assets (id) ON DELETE CASCADE,
    user_id                     BIGINT       NOT NULL REFERENCES users (user_id) ON DELETE CASCADE,
    note_id                     BIGINT       NOT NULL REFERENCES notes (note_id) ON DELETE CASCADE,
    object_key                  VARCHAR(500) NOT NULL,
    thumbnail_object_key        VARCHAR(500),
    sha256                      VARCHAR(64)  NOT NULL
        CONSTRAINT ck_turn_attachment_staging_sha256 CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    mime_type                   VARCHAR(100) NOT NULL
        CONSTRAINT ck_turn_attachment_staging_mime CHECK (mime_type IN ('application/pdf', 'image/jpeg', 'image/png', 'image/webp')),
    byte_size                   BIGINT       NOT NULL
        CONSTRAINT ck_turn_attachment_staging_byte_size CHECK (byte_size > 0),
    page_count                  INTEGER,
    pixel_width                 INTEGER,
    pixel_height                INTEGER,
    pixel_count                 BIGINT,
    upload_policy_version       VARCHAR(64)  NOT NULL,
    page_understanding_version  VARCHAR(64)  NOT NULL,
    image_normalization_version VARCHAR(64)  NOT NULL,
    display_label               VARCHAR(200),
    expires_at                  TIMESTAMPTZ  NOT NULL,
    bound_run_id                UUID         REFERENCES ai_runs (run_id) ON DELETE SET NULL,
    bound_message_id            UUID,
    bound_at                    TIMESTAMPTZ,
    created_at                  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_turn_attachment_staging_bound CHECK (bound_run_id IS NULL OR bound_at IS NOT NULL)
);

CREATE INDEX idx_turn_attachment_staging_user_note
    ON turn_attachment_staging (user_id, note_id, expires_at);

CREATE INDEX idx_turn_attachment_staging_unbound_expires
    ON turn_attachment_staging (expires_at)
    WHERE bound_run_id IS NULL AND bound_at IS NULL;

ALTER TABLE turn_attachments
    ADD COLUMN source_asset_id BIGINT;
