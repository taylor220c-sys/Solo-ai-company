CREATE TABLE platform_user (
    id uuid PRIMARY KEY,
    username varchar(32) NOT NULL UNIQUE CHECK (username COLLATE "C" ~ '^[a-z0-9_-]{3,32}$'),
    role text NOT NULL DEFAULT 'USER' CHECK (role IN ('ADMIN', 'USER')),
    enabled boolean NOT NULL DEFAULT true,
    password_hash text NOT NULL,
    temporary_until timestamptz,
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK (role <> 'ADMIN' OR enabled)
);

CREATE UNIQUE INDEX platform_single_admin ON platform_user (role) WHERE role = 'ADMIN';

GRANT SELECT, INSERT (id, username, password_hash, temporary_until),
    UPDATE (password_hash, temporary_until, enabled, version)
    ON platform_user TO app_runtime;
