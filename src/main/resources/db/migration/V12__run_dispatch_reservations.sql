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

-- =====================================================================
-- Cascade 독립 Brain runtime cleanup 영속 outbox (task 2.38 / Slice B 보강)
-- =====================================================================
-- notes/users FK ON DELETE CASCADE로 ai_runs가 제거되더라도 attempt >= 1인 run의
-- Brain runtime cleanup 대상이 유실되지 않도록 cascade 바깥에 내구 기록한다.
-- source_terminal=FALSE(활성 run 삭제)는 불변 request_deadline_at·attempt·fence_token을 보존하고
-- request_deadline_at 이후로 cleanup 가능 시각을 보수적으로 지연해 이른 NOOP 완료를 차단한다.
CREATE TABLE run_runtime_cleanup_outbox (
    run_id              UUID         PRIMARY KEY,
    source_terminal     BOOLEAN      NOT NULL DEFAULT TRUE,
    request_deadline_at TIMESTAMPTZ,
    attempt             INTEGER      NOT NULL DEFAULT 1 CONSTRAINT ck_rrco_attempt CHECK (attempt >= 1),
    fence_token         VARCHAR(128),
    available_at        TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp(),
    attempts            INTEGER      NOT NULL DEFAULT 0 CONSTRAINT ck_rrco_attempts CHECK (attempts >= 0),
    last_error          VARCHAR(256),
    completed_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX idx_rrco_pending
    ON run_runtime_cleanup_outbox (available_at, run_id)
    WHERE completed_at IS NULL;

CREATE FUNCTION ai_runs_preserve_runtime_cleanup_on_delete() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    is_terminal BOOLEAN;
    ready_at    TIMESTAMPTZ;
BEGIN
    IF OLD.attempt >= 1 THEN
        is_terminal := OLD.status IN ('COMPLETED', 'FAILED', 'CANCELED');
        IF is_terminal THEN
            ready_at := COALESCE(OLD.runtime_cleanup_at, clock_timestamp());
        ELSE
            -- 활성 run의 cascade 삭제: 아직 메모리 snapshot을 쥔 워커가 deadline 전에 POST할 수 있으므로
            -- 불변 request_deadline_at 이후로 cleanup 가능 시각을 보수적으로 지연한다.
            ready_at := GREATEST(clock_timestamp(), COALESCE(OLD.request_deadline_at, clock_timestamp()));
        END IF;
        INSERT INTO run_runtime_cleanup_outbox
            (run_id, source_terminal, request_deadline_at, attempt, fence_token, available_at, created_at, updated_at)
        VALUES (
            OLD.run_id,
            is_terminal,
            OLD.request_deadline_at,
            OLD.attempt,
            OLD.fence_token,
            ready_at,
            clock_timestamp(),
            clock_timestamp()
        )
        ON CONFLICT (run_id) DO NOTHING;
    END IF;
    RETURN OLD;
END;
$$;

CREATE TRIGGER trg_ai_runs_preserve_runtime_cleanup_on_delete
    BEFORE DELETE ON ai_runs
    FOR EACH ROW EXECUTE FUNCTION ai_runs_preserve_runtime_cleanup_on_delete();
