-- Preserve a retired run's matching Brain terminal before asserting receipt via /cleanup.
-- Clear the payload upon completion and retain only the time at which it was stored.
ALTER TABLE run_runtime_cleanup_outbox
    ADD COLUMN retired_terminal JSONB,
    ADD COLUMN retired_terminal_stored_at TIMESTAMPTZ;
