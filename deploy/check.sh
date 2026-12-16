#!/usr/bin/env bash
# Exercise a disposable deployment, never the operator's normal volumes or .env.
set -euo pipefail
cd "$(dirname "$0")/.."

project="solo-check-$(openssl rand -hex 8)"
export APP_PORT=0 SESSION_COOKIE_SECURE=false
POSTGRES_PASSWORD=$(openssl rand -hex 24)
APP_DB_PASSWORD=$(openssl rand -hex 24)
export POSTGRES_PASSWORD APP_DB_PASSWORD

compose() {
    docker compose --env-file /dev/null -p "$project" -f compose.yml "$@"
}

cleanup() {
    local status=$?
    if (( status != 0 )); then
        compose ps -a || true
        compose logs --tail 100 app migrate || true
    fi
    compose down --volumes --timeout 15
    exit "$status"
}
trap cleanup EXIT

compose config --quiet
compose up -d --build --wait --wait-timeout 180
compose ps -a
[[ "$(compose ps --status running --services | sort)" == $'app\ndb' ]]
[[ "$(compose exec -T app id -u)" == 10001 ]]
compose exec -T app test -w /app/files

sql() {
    compose exec -T db psql -X -v ON_ERROR_STOP=1 -U db_owner -d app -Atc "$1"
}
[[ "$(sql "SELECT count(*) FROM flyway_schema_history WHERE version='1' AND success")" == 1 ]]
[[ "$(sql "SELECT count(*) FROM flyway_schema_history WHERE version='2' AND success")" == 1 ]]
[[ "$(sql "SELECT count(*) FROM platform_user")" == 0 ]]
[[ "$(sql "SELECT extversion FROM pg_extension WHERE extname='vector'")" == 1.0.0 ]]
[[ "$(sql "SELECT '[0,0]'::vector <-> '[3,4]'::vector")" == 5 ]]

base="http://$(compose port app 8080)"
health=$(curl -fsS --max-time 10 "$base/actuator/health")
[[ "$health" == '{"groups":["liveness","readiness"],"status":"UP"}' ]]
html=$(curl -fsS --max-time 10 "$base/")
[[ "$html" == *'<div id="root">'* ]]
[[ "$html" =~ src=\"(/assets/index-[a-zA-Z0-9_-]+\.js)\" ]]
curl -fsS --max-time 10 "$base${BASH_REMATCH[1]}" -o /dev/null
[[ "$html" =~ href=\"(/assets/index-[a-zA-Z0-9_-]+\.css)\" ]]
curl -fsS --max-time 10 "$base${BASH_REMATCH[1]}" -o /dev/null
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    node deploy/check-ui.mjs "$base" "$project"
fi
echo 'Compose OK: PostgreSQL, pgvector, Flyway, health, UI and non-root runtime.'
