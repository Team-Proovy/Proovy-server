-- =====================================================================
-- Zero-Scale 사전 커밋 지연 wake 예약 테이블 (task 2.38, spec 14)
-- =====================================================================
-- admission(PENDING) 또는 cancel(CANCELING) 커밋 이전에 지연 Cloud Task의 생존을
-- 양의 증거로 확인하고, DB row lock(FOR UPDATE)으로 커밋과 worker 만료 닫기를 직렬화한다.
-- OPEN 예약은 Active Run·이벤트·차감을 생성하지 않으며, ai_runs 불변 trigger를 건드리지 않는다.

CREATE TABLE run_dispatch_reservations (
    reservation_id      UUID         PRIMARY KEY,
    operation           VARCHAR(20)  NOT NULL
        CONSTRAINT ck_rdr_operation CHECK (operation IN ('ADMIT_RUN', 'CANCEL_RUN')),
    binding_key         VARCHAR(128) NOT NULL
        CONSTRAINT ck_rdr_binding_key CHECK (length(binding_key) BETWEEN 1 AND 128),
    user_id             BIGINT       NOT NULL,
    run_id              UUID         NOT NULL,
    request_fingerprint VARCHAR(64)
        CONSTRAINT ck_rdr_fingerprint CHECK (request_fingerprint IS NULL OR request_fingerprint ~ '^[0-9a-f]{64}$'),
    generation          INTEGER      NOT NULL
        CONSTRAINT ck_rdr_generation CHECK (generation >= 1),
    state               VARCHAR(20)  NOT NULL
        CONSTRAINT ck_rdr_state CHECK (state IN ('OPEN', 'COMMITTED', 'CLOSED')),
    task_name           VARCHAR(512) NOT NULL
        CONSTRAINT ck_rdr_task_name CHECK (length(task_name) BETWEEN 1 AND 512),
    wake_proven_at      TIMESTAMPTZ,
    commit_expires_at   TIMESTAMPTZ  NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_rdr_op_binding UNIQUE (operation, binding_key)
);

-- 사용자별 동시 OPEN 예약 상한(quota) 검사 인덱스
CREATE INDEX idx_rdr_user_open
    ON run_dispatch_reservations (user_id, commit_expires_at)
    WHERE state = 'OPEN';

-- run별 확정된 wake 조회 인덱스
CREATE INDEX idx_rdr_run_op
    ON run_dispatch_reservations (run_id, operation);
