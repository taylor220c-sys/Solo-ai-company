CREATE TABLE agent_config (
    id uuid PRIMARY KEY,
    name varchar(64) NOT NULL UNIQUE CHECK (btrim(name) <> ''),
    model_id uuid NOT NULL,
    system_prompt text NOT NULL CHECK (btrim(system_prompt) <> ''),
    enabled boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision BETWEEN 0 AND version),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE agent_run (
    id uuid PRIMARY KEY,
    agent_id uuid NOT NULL REFERENCES agent_config(id),
    owner_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision >= 0),
    model_id uuid NOT NULL,
    system_prompt text NOT NULL,
    status text NOT NULL DEFAULT 'RUNNING'
        CHECK (status IN ('RUNNING','SUCCEEDED','FAILED','CANCELLED','TIMED_OUT','INTERRUPTED')),
    remote_unknown boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    duration_ms bigint CHECK (duration_ms >= 0),
    input_tokens bigint CHECK (input_tokens >= 0),
    output_tokens bigint CHECK (output_tokens >= 0),
    error_code integer,
    CHECK ((status = 'RUNNING') = (finished_at IS NULL)),
    CHECK ((status IN ('RUNNING','SUCCEEDED')) = (error_code IS NULL))
);
CREATE INDEX idx_agent_run_running ON agent_run (id) WHERE status = 'RUNNING';

CREATE TABLE conversation_session (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL,
    agent_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision >= 0),
    agent_name varchar(64) NOT NULL,
    last_turn_no bigint NOT NULL DEFAULT 0 CHECK (last_turn_no >= 0),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_conversation_session_owner ON conversation_session (owner_id, created_at DESC, id DESC);

CREATE TABLE conversation_turn (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL REFERENCES conversation_session(id),
    turn_no bigint NOT NULL CHECK (turn_no > 0),
    client_request_id uuid NOT NULL,
    user_text text NOT NULL CHECK (btrim(user_text) <> ''),
    assistant_text text,
    status text NOT NULL DEFAULT 'RUNNING'
        CHECK (status IN ('RUNNING','SUCCEEDED','FAILED','CANCELLED','TIMED_OUT','INTERRUPTED')),
    remote_unknown boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    duration_ms bigint CHECK (duration_ms >= 0),
    error_code integer,
    UNIQUE (conversation_id, turn_no),
    UNIQUE (conversation_id, client_request_id),
    CHECK ((status = 'RUNNING') = (finished_at IS NULL)),
    CHECK ((status IN ('RUNNING','SUCCEEDED')) = (error_code IS NULL)),
    CHECK (status <> 'SUCCEEDED' OR (assistant_text IS NOT NULL AND btrim(assistant_text) <> ''))
);
CREATE UNIQUE INDEX uk_conversation_turn_running ON conversation_turn (conversation_id) WHERE status = 'RUNNING';

GRANT SELECT, INSERT (id, name, model_id, system_prompt),
    UPDATE (name, model_id, system_prompt, enabled, version, revision)
    ON agent_config TO app_runtime;
GRANT SELECT, INSERT (id, agent_id, owner_id, revision, model_id, system_prompt, status, remote_unknown, created_at),
    UPDATE (status, remote_unknown, finished_at, duration_ms, input_tokens, output_tokens, error_code)
    ON agent_run TO app_runtime;
GRANT SELECT, INSERT (id, owner_id, agent_id, revision, agent_name),
    UPDATE (last_turn_no) ON conversation_session TO app_runtime;
GRANT SELECT, INSERT (id, conversation_id, turn_no, client_request_id, user_text),
    UPDATE (assistant_text, status, remote_unknown, finished_at, duration_ms, error_code)
    ON conversation_turn TO app_runtime;
