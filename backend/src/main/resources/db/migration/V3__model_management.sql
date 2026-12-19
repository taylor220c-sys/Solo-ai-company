CREATE TABLE model_provider (
    id uuid PRIMARY KEY,
    name varchar(64) NOT NULL UNIQUE CHECK (name <> ''),
    base_url text NOT NULL CHECK (base_url <> ''),
    auth_type text NOT NULL CHECK (auth_type IN ('BEARER', 'NONE')),
    key_format smallint,
    nonce bytea,
    ciphertext bytea,
    enabled boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK (
        (auth_type = 'NONE' AND key_format IS NULL AND nonce IS NULL AND ciphertext IS NULL)
        OR
        (auth_type = 'BEARER' AND key_format IS NOT NULL AND key_format = 1
            AND nonce IS NOT NULL AND octet_length(nonce) = 12
            AND ciphertext IS NOT NULL AND octet_length(ciphertext) > 16)
    )
);

CREATE TABLE model_config (
    id uuid PRIMARY KEY,
    provider_id uuid NOT NULL REFERENCES model_provider(id),
    remote_model varchar(256) NOT NULL CHECK (remote_model <> ''),
    kind text NOT NULL CHECK (kind IN ('CHAT', 'EMBEDDING')),
    enabled boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (provider_id, kind, remote_model)
);

CREATE TABLE model_call (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL,
    attempt smallint NOT NULL CHECK (attempt >= 1),
    owner_id uuid NOT NULL,
    model_id uuid NOT NULL REFERENCES model_config(id),
    provider_version bigint NOT NULL CHECK (provider_version >= 0),
    model_version bigint NOT NULL CHECK (model_version >= 0),
    streaming boolean NOT NULL,
    status text NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'INTERRUPTED')),
    remote_unknown boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    first_response_ms bigint CHECK (first_response_ms >= 0),
    duration_ms bigint CHECK (duration_ms >= 0),
    input_tokens bigint CHECK (input_tokens >= 0),
    output_tokens bigint CHECK (output_tokens >= 0),
    error_code integer,
    UNIQUE (request_id, attempt)
);

-- On restart only unfinished attempts need to be marked interrupted.
CREATE INDEX idx_model_call_running ON model_call (id) WHERE status = 'RUNNING';

GRANT SELECT, INSERT (id, name, base_url, auth_type, key_format, nonce, ciphertext),
    UPDATE (key_format, nonce, ciphertext, enabled, version)
    ON model_provider TO app_runtime;
GRANT SELECT, INSERT (id, provider_id, remote_model, kind),
    UPDATE (enabled, version)
    ON model_config TO app_runtime;
GRANT SELECT, INSERT,
    UPDATE (status, remote_unknown, finished_at, first_response_ms, duration_ms, input_tokens, output_tokens, error_code)
    ON model_call TO app_runtime;
