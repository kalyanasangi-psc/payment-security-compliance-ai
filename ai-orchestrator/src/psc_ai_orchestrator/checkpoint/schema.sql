-- Checkpoint store of the AI service (ADR-0003): a separate database and role (psc_checkpoints).
-- Payload columns hold AES-256-GCM ciphertext under per-tenant data keys; metadata holds identifiers only.
CREATE TABLE IF NOT EXISTS ckpt_tenant_key (
    tenant_id uuid PRIMARY KEY,
    key_version integer NOT NULL,
    wrapped bytea NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS ckpt_thread (
    thread_id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    graph text NOT NULL CHECK (graph ~ '^[a-z][a-z0-9_]{0,63}$'),
    graph_version text NOT NULL CHECK (graph_version ~ '^[0-9]{1,4}\.[0-9]{1,4}\.[0-9]{1,4}$'),
    assessment_version_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    last_activity_at timestamptz NOT NULL DEFAULT now(),
    closed_at timestamptz
);
-- ADR-0003 amendment 2: the segment fence. Writes, closes and deletes of an execution carry its
-- segment and are refused unless it is the thread's current one, it is not stopped and not closed.
ALTER TABLE ckpt_thread ADD COLUMN IF NOT EXISTS segment integer NOT NULL DEFAULT 1 CHECK (segment >= 1);
ALTER TABLE ckpt_thread ADD COLUMN IF NOT EXISTS stopped boolean NOT NULL DEFAULT false;
CREATE INDEX IF NOT EXISTS ckpt_thread_retention ON ckpt_thread (COALESCE(closed_at, last_activity_at));
CREATE TABLE IF NOT EXISTS ckpt_checkpoint (
    thread_id uuid NOT NULL REFERENCES ckpt_thread (thread_id) ON DELETE CASCADE,
    checkpoint_ns text NOT NULL,
    checkpoint_id text NOT NULL,
    parent_checkpoint_id text,
    type text NOT NULL,
    payload bytea NOT NULL,
    metadata jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id)
);
CREATE TABLE IF NOT EXISTS ckpt_write (
    thread_id uuid NOT NULL REFERENCES ckpt_thread (thread_id) ON DELETE CASCADE,
    checkpoint_ns text NOT NULL,
    checkpoint_id text NOT NULL,
    task_id text NOT NULL,
    idx integer NOT NULL,
    channel text NOT NULL,
    type text NOT NULL,
    payload bytea NOT NULL,
    task_path text NOT NULL DEFAULT '',
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id, task_id, idx)
);
