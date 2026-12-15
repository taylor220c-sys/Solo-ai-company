#!/bin/sh
set -eu

# Called by the PostgreSQL image only when the data volume is new.
: "${APP_DB_PASSWORD:?APP_DB_PASSWORD is required}"
psql -X -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
\getenv runtime_password APP_DB_PASSWORD
CREATE ROLE app_runtime LOGIN PASSWORD :'runtime_password';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO app_runtime;
SQL
