CREATE TABLE knowledge_base (
    id uuid PRIMARY KEY,
    name varchar(64) NOT NULL UNIQUE CHECK (btrim(name) <> ''),
    embedding_model_id uuid NOT NULL,
    space_id uuid NOT NULL,
    dimension integer CHECK (dimension BETWEEN 1 AND 16000),
    metric text NOT NULL DEFAULT 'COSINE' CHECK (metric = 'COSINE'),
    enabled boolean NOT NULL DEFAULT true,
    state text NOT NULL DEFAULT 'READY' CHECK (state IN ('READY','REBUILDING','BLOCKED')),
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE knowledge_document (
    id uuid PRIMARY KEY,
    base_id uuid NOT NULL REFERENCES knowledge_base(id),
    file_id uuid NOT NULL UNIQUE,
    file_name varchar(128) NOT NULL CHECK (btrim(file_name) <> ''),
    byte_count bigint CHECK (byte_count >= 0),
    state text NOT NULL CHECK (state IN ('UPLOADING','PENDING','READY','FAILED','INTERRUPTED','DELETED')),
    deleted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((state = 'DELETED') = (deleted_at IS NOT NULL)),
    CHECK (state NOT IN ('PENDING','READY') OR byte_count IS NOT NULL)
);
CREATE INDEX idx_knowledge_document_base ON knowledge_document (base_id, created_at DESC, id DESC);

CREATE TABLE knowledge_task (
    id uuid PRIMARY KEY,
    base_id uuid NOT NULL REFERENCES knowledge_base(id),
    document_id uuid REFERENCES knowledge_document(id),
    owner_id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('IMPORT','REBUILD')),
    status text NOT NULL CHECK (status IN ('UPLOADING','QUEUED','RUNNING','SUCCEEDED','FAILED','INTERRUPTED','TIMED_OUT')),
    space_id uuid NOT NULL,
    embedding_model_id uuid NOT NULL,
    split_chars integer NOT NULL CHECK (split_chars > 0),
    document_count integer NOT NULL DEFAULT 0 CHECK (document_count >= 0),
    chunk_count integer NOT NULL DEFAULT 0 CHECK (chunk_count >= 0),
    started_at timestamptz,
    finished_at timestamptz,
    duration_ms bigint CHECK (duration_ms >= 0),
    input_tokens bigint CHECK (input_tokens >= 0),
    error_code integer,
    remote_unknown boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((kind = 'IMPORT') = (document_id IS NOT NULL)),
    CHECK ((status IN ('UPLOADING','QUEUED','RUNNING')) = (finished_at IS NULL)),
    CHECK ((status IN ('FAILED','INTERRUPTED','TIMED_OUT')) = (error_code IS NOT NULL))
);
CREATE UNIQUE INDEX uk_knowledge_task_active ON knowledge_task (base_id)
    WHERE status IN ('UPLOADING','QUEUED','RUNNING');
CREATE INDEX idx_knowledge_task_owner ON knowledge_task (base_id, owner_id, created_at DESC, id DESC);

CREATE TABLE knowledge_chunk (
    id uuid PRIMARY KEY,
    base_id uuid NOT NULL REFERENCES knowledge_base(id),
    document_id uuid NOT NULL REFERENCES knowledge_document(id),
    task_id uuid NOT NULL REFERENCES knowledge_task(id),
    space_id uuid NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal > 0),
    content text NOT NULL CHECK (content <> ''),
    dimension integer NOT NULL CHECK (dimension BETWEEN 1 AND 16000),
    embedding vector NOT NULL CHECK (vector_dims(embedding) = dimension AND vector_norm(embedding) > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (document_id, task_id, ordinal)
);
CREATE INDEX idx_knowledge_chunk_space ON knowledge_chunk (base_id, space_id);

ALTER TABLE agent_config ADD COLUMN knowledge_base_id uuid, ADD COLUMN knowledge_space_id uuid,
    ADD CHECK ((knowledge_base_id IS NULL) = (knowledge_space_id IS NULL));
ALTER TABLE agent_run ADD COLUMN knowledge_base_id uuid, ADD COLUMN knowledge_space_id uuid,
    ADD CHECK ((knowledge_base_id IS NULL) = (knowledge_space_id IS NULL));
ALTER TABLE conversation_turn ADD COLUMN sources jsonb NOT NULL DEFAULT '[]',
    ADD CHECK (jsonb_typeof(sources) = 'array');

GRANT SELECT, INSERT (id, name, embedding_model_id, space_id),
    UPDATE (embedding_model_id, space_id, dimension, enabled, state, version) ON knowledge_base TO app_runtime;
GRANT SELECT, INSERT (id, base_id, file_id, file_name, byte_count, state, deleted_at, created_at),
    UPDATE (byte_count, state, deleted_at) ON knowledge_document TO app_runtime;
GRANT SELECT, INSERT, UPDATE (status, document_count, chunk_count, started_at, finished_at, duration_ms,
    input_tokens, error_code, remote_unknown) ON knowledge_task TO app_runtime;
GRANT SELECT, INSERT, DELETE ON knowledge_chunk TO app_runtime;
GRANT INSERT (knowledge_base_id, knowledge_space_id), UPDATE (knowledge_base_id, knowledge_space_id)
    ON agent_config TO app_runtime;
GRANT INSERT (knowledge_base_id, knowledge_space_id) ON agent_run TO app_runtime;
GRANT UPDATE (sources) ON conversation_turn TO app_runtime;
