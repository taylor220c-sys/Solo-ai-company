#!/usr/bin/env bash
# Exercise a disposable deployment, never the operator's normal volumes or .env.
set -euo pipefail
cd "$(dirname "$0")/.."

project="solo-check-$(openssl rand -hex 8)"
export APP_PORT=0 SESSION_COOKIE_SECURE=false
export MODEL_ALLOWED_URLS=
files=(-f compose.yml)
POSTGRES_PASSWORD=$(openssl rand -hex 24)
APP_DB_PASSWORD=$(openssl rand -hex 24)
export POSTGRES_PASSWORD APP_DB_PASSWORD

compose() {
    docker compose --env-file /dev/null -p "$project" "${files[@]}" "$@"
}

cleanup() {
    local status=$?
    if (( status != 0 )); then
        compose ps -a || true
        compose logs --tail 100 app migrate || true
    fi
    if [[ -n "${mock_pid:-}" ]]; then kill "$mock_pid" || true; fi
    compose down --volumes --timeout 15
    if [[ -n "${scratch:-}" ]]; then
        rm -f -- "$scratch/model_key" "$scratch/address" "$scratch/requests" "$scratch/guide.md"
        rmdir -- "$scratch"
    fi
    exit "$status"
}
trap cleanup EXIT

compose config --quiet
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    # Bind only the gateway of this disposable project's private Docker network.
    compose up -d --wait db
    gateway=$(docker network inspect "${project}_default" --format '{{(index .IPAM.Config 0).Gateway}}')
    scratch=$(mktemp -d)
    printf '%s' '服务窗口在一楼。<em>示例</em>' > "$scratch/guide.md"
    node deploy/check-model.mjs "$gateway" "$scratch" &
    mock_pid=$!
    for _ in {1..100}; do
        if [[ -s "$scratch/address" ]]; then break; fi
        sleep 0.1
    done
    [[ -s "$scratch/address" ]]
    MODEL_ALLOWED_URLS="$(cat "$scratch/address"),https://example.invalid/v1"
    export MODEL_KEY_FILE="$scratch/model_key"
    openssl rand -out "$MODEL_KEY_FILE" 32
    # Only the non-root application UID may read the bind-mounted test key.
    sudo chown 10001:10001 "$MODEL_KEY_FILE"
    sudo chmod 0400 "$MODEL_KEY_FILE"
    files+=(-f compose.models.yml)
    compose config --quiet
fi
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
[[ "$(sql "SELECT count(*) FROM flyway_schema_history WHERE version='3' AND success")" == 1 ]]
[[ "$(sql "SELECT count(*) FROM flyway_schema_history WHERE version='4' AND success")" == 1 ]]
[[ "$(sql "SELECT count(*) FROM flyway_schema_history WHERE version='5' AND success")" == 1 ]]
[[ "$(sql "SELECT count(*) FROM knowledge_base")" == 0 ]]
[[ "$(sql "SELECT count(*) FROM agent_config")" == 0 ]]
[[ "$(sql "SELECT count(*) FROM conversation_session")" == 0 ]]
[[ "$(sql "SELECT count(*) FROM model_provider")" == 0 ]]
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
    compose exec -T app test -r /run/secrets/model_key
    compose exec -T db test ! -e /run/secrets/model_key
    node deploy/check-ui.mjs "$base" "$project" "$scratch/guide.md"
    [[ "$(cat "$scratch/requests")" == $'test-chat\ntest-vector\nstream\nstream\ndocument\nquestion\ngrounded\nmiss\ndocument' ]]
    [[ "$(sql "SELECT count(*) FROM model_call WHERE NOT streaming AND status = 'SUCCEEDED' AND attempt = 1")" == 6 ]]
    [[ "$(sql "SELECT count(*) FROM model_call WHERE streaming AND status = 'SUCCEEDED' AND attempt = 1")" == 2 ]]
    [[ "$(sql "SELECT count(*) FROM model_call WHERE streaming AND status = 'CANCELLED' AND attempt = 1")" == 1 ]]
    [[ "$(sql "SELECT count(*) FROM conversation_turn WHERE status = 'CANCELLED' AND assistant_text LIKE '保留部分回复%'")" == 1 ]]
    [[ "$(sql "SELECT count(*) FROM model_provider WHERE auth_type='BEARER' AND version=1 AND ciphertext IS NOT NULL")" == 1 ]]
    [[ "$(sql "SELECT count(*) FROM knowledge_task WHERE status='SUCCEEDED' AND document_count=1 AND chunk_count=1")" == 2 ]]
    [[ "$(sql "SELECT count(*) FROM conversation_turn WHERE error_code=7008 AND status='FAILED' AND sources='[]'")" == 1 ]]
    [[ "$(sql "SELECT count(*) FROM conversation_turn WHERE status='SUCCEEDED' AND sources->0->>'documentName'='guide.md'")" == 1 ]]
fi
echo 'Compose OK: PostgreSQL, pgvector, Flyway, health, UI and non-root runtime.'
