-- =====================================================================
-- Task 2.25: Note Asset PDF 영속 색인 job 및 Brain revoke outbox
-- (specs/phase-2/10-page-text-and-problem-number-index.md, ADR 0018)
-- =====================================================================

CREATE TABLE asset_index_jobs (
    job_id              UUID         PRIMARY KEY,
    note_id             BIGINT       NOT NULL,
    asset_id            BIGINT       NOT NULL REFERENCES assets(id) ON DELETE CASCADE,
    user_id             BIGINT       NOT NULL,
    sha256              VARCHAR(64)  NOT NULL
        CONSTRAINT ck_asset_index_jobs_sha256 CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    extraction_version  VARCHAR(64)  NOT NULL
        CONSTRAINT ck_asset_index_jobs_version CHECK (extraction_version ~ '^[A-Za-z0-9._-]+$'),
    total_pages         INTEGER      NOT NULL
        CONSTRAINT ck_asset_index_jobs_total_pages CHECK (total_pages >= 1),
    status              VARCHAR(32)  NOT NULL
        CONSTRAINT ck_asset_index_jobs_status CHECK (status IN (
            'PENDING', 'RUNNING', 'READY', 'READY_WITH_LIMITATIONS', 'FAILED', 'CANCELED'
        )),
    next_page           INTEGER      NOT NULL DEFAULT 1
        CONSTRAINT ck_asset_index_jobs_next_page CHECK (next_page >= 1),
    processed_pages     INTEGER      NOT NULL DEFAULT 0
        CONSTRAINT ck_asset_index_jobs_processed_pages CHECK (processed_pages >= 0),
    indexed_pages       INTEGER      NOT NULL DEFAULT 0
        CONSTRAINT ck_asset_index_jobs_indexed_pages CHECK (indexed_pages >= 0),
    succeeded_pages     INTEGER      NOT NULL DEFAULT 0
        CONSTRAINT ck_asset_index_jobs_succeeded_pages CHECK (succeeded_pages >= 0),
    limited_pages       INTEGER      NOT NULL DEFAULT 0
        CONSTRAINT ck_asset_index_jobs_limited_pages CHECK (limited_pages >= 0),
    failed_pages        INTEGER      NOT NULL DEFAULT 0
        CONSTRAINT ck_asset_index_jobs_failed_pages CHECK (failed_pages >= 0),
    attempt             INTEGER      NOT NULL DEFAULT 0
        CONSTRAINT ck_asset_index_jobs_attempt CHECK (attempt >= 0),
    batch_retry_count   INTEGER      NOT NULL DEFAULT 0
        CONSTRAINT ck_asset_index_jobs_batch_retry CHECK (batch_retry_count >= 0),
    max_batch_retries   INTEGER      NOT NULL DEFAULT 3
        CONSTRAINT ck_asset_index_jobs_max_retry CHECK (max_batch_retries >= 0),
    next_attempt_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    fence_token         VARCHAR(64),
    lease_owner         VARCHAR(128),
    lease_expires_at    TIMESTAMPTZ,
    heartbeat_at        TIMESTAMPTZ,
    last_error_code     VARCHAR(64),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    started_at          TIMESTAMPTZ,
    completed_at        TIMESTAMPTZ,
    canceled_at         TIMESTAMPTZ
);

-- 동일 (asset_id, sha256, extraction_version)에는 활성 job이 최대 하나다.
CREATE UNIQUE INDEX ux_asset_index_jobs_active
    ON asset_index_jobs (asset_id, sha256, extraction_version)
    WHERE status IN ('PENDING', 'RUNNING');

-- 자산별 최신 색인 상태 조회 (목록·상세·run snapshot)
CREATE INDEX idx_asset_index_jobs_asset_latest
    ON asset_index_jobs (asset_id, created_at DESC, job_id DESC);

CREATE INDEX idx_asset_index_jobs_note_status
    ON asset_index_jobs (note_id, status);

-- 색인 워커 claim / stale lease takeover
CREATE INDEX idx_asset_index_jobs_claimable
    ON asset_index_jobs (status, next_attempt_at, created_at)
    WHERE status IN ('PENDING', 'RUNNING');

-- =====================================================================
-- 삭제된 Note Asset PDF의 Brain revoke 멱등 전달용 영속 outbox
-- assets/notes hard-delete 이후에도 커밋 후 전달·재시도가 살아 있어야 하므로 FK를 두지 않는다.
-- =====================================================================

CREATE TABLE asset_index_revoke_outbox (
    id               BIGSERIAL    PRIMARY KEY,
    note_id          BIGINT       NOT NULL,
    asset_id         BIGINT       NOT NULL,
    job_id           UUID,
    reason           VARCHAR(32)  NOT NULL DEFAULT 'asset_deleted'
        CONSTRAINT ck_asset_index_revoke_reason CHECK (reason IN (
            'asset_deleted', 'job_canceled', 'stale_job', 'superseded'
        )),
    status           VARCHAR(16)  NOT NULL DEFAULT 'PENDING'
        CONSTRAINT ck_asset_index_revoke_status CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED')),
    attempt_count    INTEGER      NOT NULL DEFAULT 0
        CONSTRAINT ck_asset_index_revoke_attempts CHECK (attempt_count >= 0),
    next_attempt_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    lease_owner      VARCHAR(128),
    lease_expires_at TIMESTAMPTZ,
    last_error       VARCHAR(128),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ
);

CREATE INDEX idx_asset_index_revoke_outbox_pending
    ON asset_index_revoke_outbox (next_attempt_at, lease_expires_at, id)
    WHERE status = 'PENDING';
