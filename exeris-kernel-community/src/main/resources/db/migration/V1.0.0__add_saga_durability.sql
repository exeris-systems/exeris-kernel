-- ADR-116: what a flow instance persists to survive a restart under its own scope, with one owner.
--
-- Isolation scope: isolation_strategy NULL means no scope. Trace context (ADR-117): trace_parent,
-- trace_state and causation_id. Time and retry state: due_at, suspended_at, step_attempts.
-- Ownership: lease_owner, lease_until and wake_pending. lease_until NULL means never leased, which
-- is what every row written before this migration reads as.
--
-- Rows written before this migration read as no scope, no trace context, no time state, no failed
-- attempts, no lease and no recorded wake.
--
-- One column per statement and IF NOT EXISTS, which PostgreSQL and H2 both accept.

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS isolation_strategy TEXT;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS isolation_key TEXT;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS isolation_schema TEXT;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS isolation_datasource_key TEXT;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS shared_scope_key TEXT;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS trace_parent TEXT;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS trace_state TEXT;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS causation_id TEXT;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS due_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS suspended_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS lease_until TIMESTAMP WITH TIME ZONE;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS step_attempts INT NOT NULL DEFAULT 0;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS lease_owner TEXT;

ALTER TABLE exeris_saga_state ADD COLUMN IF NOT EXISTS wake_pending BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX IF NOT EXISTS idx_exeris_saga_state_lease ON exeris_saga_state (state, lease_until);

CREATE INDEX IF NOT EXISTS idx_exeris_saga_state_due ON exeris_saga_state (state, due_at);
