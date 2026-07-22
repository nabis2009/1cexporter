#!/usr/bin/env bash
set -euo pipefail

# ============================================
# Smoke-Test: verify all 7 storage backends
# ============================================

BASE_URL="${APP_URL:-http://localhost:8080}"
AUTH="admin:admin"
TIMEOUT_WAIT=180    # seconds to wait for app to be healthy
TIMEOUT_EXPORT=90   # seconds to wait for export to complete
MIN_EVENTS=1        # minimum events expected per backend

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
COMPOSE_FILE="${SCRIPT_DIR}/compose.smoke-test.yaml"

# Configurable host:port for each backend (default: docker compose service names)
CH_HOST="${CH_HOST:-clickhouse}"
CH_PORT="${CH_PORT:-8123}"
ES_HOST="${ES_HOST:-elasticsearch}"
ES_PORT="${ES_PORT:-9200}"
OS_HOST="${OS_HOST:-opensearch}"
OS_PORT="${OS_PORT:-9200}"
LOKI_HOST="${LOKI_HOST:-loki}"
LOKI_PORT="${LOKI_PORT:-3100}"
VL_HOST="${VL_HOST:-victorialogs}"
VL_PORT="${VL_PORT:-9428}"

# Colors (disabled in CI)
if [[ -t 1 ]]; then
  GREEN='\033[0;32m'; RED='\033[0;31m'; YELLOW='\033[1;33m'; NC='\033[0m'
else
  GREEN=''; RED=''; YELLOW=''; NC=''
fi

log()  { echo -e "${YELLOW}[smoke-test]${NC} $*"; }
pass() { echo -e "${GREEN}[PASS]${NC} $*"; }
fail() { echo -e "${RED}[FAIL]${NC} $*"; }

FAILURES=0

# ============================================
# 1. Wait for app to be healthy
# ============================================
log "Waiting for app at ${BASE_URL}/actuator/health (timeout: ${TIMEOUT_WAIT}s)..."

elapsed=0
status=""
while [[ $elapsed -lt $TIMEOUT_WAIT ]]; do
  status=$(curl -sf -u "${AUTH}" "${BASE_URL}/actuator/health" 2>/dev/null | grep -o '"status":"[A-Z]*"' | head -1 | cut -d'"' -f4 || true)
  if [[ "$status" == "UP" ]]; then
    log "App is healthy after ${elapsed}s"
    break
  fi
  sleep 5
  elapsed=$((elapsed + 5))
done

if [[ "$status" != "UP" ]]; then
  fail "App did not become healthy within ${TIMEOUT_WAIT}s"
  exit 1
fi

# ============================================
# Helper: create storage via REST API
# ============================================
create_storage() {
  local json="$1"
  local name
  name=$(echo "$json" | grep -o '"name":"[^"]*"' | cut -d'"' -f4)

  local response
  response=$(curl -sf -u "${AUTH}" \
    -H "Content-Type: application/json" \
    -X POST "${BASE_URL}/api/storages" \
    -d "$json" 2>&1) || {
    fail "Failed to create storage: ${name}" >&2
    FAILURES=$((FAILURES + 1))
    echo ""
    return 1
  }

  local id
  id=$(echo "$response" | grep -o '"id":"[^"]*"' | cut -d'"' -f4)
  log "Created storage: ${name} (id=${id})" >&2
  echo "$id"
}

# ============================================
# Helper: create direct exporter via REST API
# ============================================
create_exporter() {
  local storage_id="$1"
  local name="$2"
  local path="${3:-/logs/test-db}"

  if [[ -z "$storage_id" ]]; then
    fail "Skipping exporter ${name} — no storage ID"
    FAILURES=$((FAILURES + 1))
    return 1
  fi

  curl -sf -u "${AUTH}" \
    -H "Content-Type: application/json" \
    -X POST "${BASE_URL}/api/exporters/direct" \
    -d "{\"path\":\"${path}\",\"name\":\"${name}\",\"storageId\":\"${storage_id}\",\"enabled\":true}" \
    > /dev/null 2>&1 || {
    fail "Failed to create exporter: ${name}"
    FAILURES=$((FAILURES + 1))
    return 1
  }

  log "Created exporter: ${name}"
}

# ============================================
# 1.5 Verify UI pages render without errors
# ============================================
log "Verifying UI pages render correctly..."

verify_page() {
  local path="$1"
  local label="$2"
  local code
  code=$(curl -sf -o /dev/null -w "%{http_code}" -u "${AUTH}" "${BASE_URL}${path}" 2>/dev/null || echo "000")
  if [[ "$code" == "200" ]]; then
    pass "UI page ${label} (${path}): HTTP ${code}"
  else
    fail "UI page ${label} (${path}): HTTP ${code} (expected 200)"
    FAILURES=$((FAILURES + 1))
  fi
}

verify_page "/" "Dashboard"
verify_page "/exporters" "Exporters"
verify_page "/storages" "Storages"
verify_page "/settings" "Settings"
verify_page "/health" "Health"
verify_page "/users" "Users"
verify_page "/user" "User Profile"
verify_page "/login" "Login"

# ============================================
# 2. Create 7 storages
# ============================================
log "Creating storages..."

CH_ID=$(create_storage '{"type":"clickhouse","name":"smoke-ch","url":"jdbc:clickhouse://clickhouse:8123","username":"default","password":"smoketest"}')
ES_ID=$(create_storage '{"type":"elasticsearch","name":"smoke-es","url":"http://elasticsearch:9200","separation":"D"}')
OS_ID=$(create_storage '{"type":"opensearch","name":"smoke-os","url":"http://opensearch:9200","separation":"D"}')
LS_ID=$(create_storage '{"type":"logstash","name":"smoke-ls","url":"logstash-backend:5045","separation":"D"}')
LOKI_ID=$(create_storage '{"type":"loki","name":"smoke-loki","url":"http://loki:3100","gzipEnabled":true}')
ALLOY_ID=$(create_storage '{"type":"alloy","name":"smoke-alloy","url":"http://alloy:4318","gzipEnabled":true}')
VL_ID=$(create_storage '{"type":"victorialogs","name":"smoke-vl","url":"http://victorialogs:9428","gzipEnabled":true}')

# ============================================
# 3. Create 7 exporters
# ============================================
log "Creating exporters..."

create_exporter "$CH_ID" "smoke_ch" "/logs/db-ch"
create_exporter "$ES_ID" "smoke-es" "/logs/db-es"
create_exporter "$OS_ID" "smoke-os" "/logs/db-os"
create_exporter "$LS_ID" "smoke-ls" "/logs/db-ls"
create_exporter "$LOKI_ID" "smoke-loki" "/logs/db-loki"
create_exporter "$ALLOY_ID" "smoke-alloy" "/logs/db-alloy"
create_exporter "$VL_ID" "smoke-vl" "/logs/db-vl"

# ============================================
# 4. Wait for export to complete
# ============================================
log "Waiting ${TIMEOUT_EXPORT}s for export to complete..."
sleep "$TIMEOUT_EXPORT"

# ============================================
# 5. Verify data in each backend
# ============================================
log "Verifying data in backends..."

# --- ClickHouse ---
verify_clickhouse() {
  local count
  count=$(curl -sf "http://${CH_HOST}:${CH_PORT}/?user=default&password=smoketest&query=SELECT+count()+FROM+%22smoke_ch%22.%22EventLogItems%22" 2>/dev/null | tr -d '[:space:]' || echo "0")
  if [[ "$count" -ge "$MIN_EVENTS" ]]; then
    pass "ClickHouse: ${count} events"
  else
    fail "ClickHouse: ${count} events (expected >= ${MIN_EVENTS})"
    FAILURES=$((FAILURES + 1))
  fi
}

# --- Elasticsearch ---
verify_elasticsearch() {
  local count
  count=$(curl -sf "http://${ES_HOST}:${ES_PORT}/smoke-es-*/_count" 2>/dev/null | grep -o '"count":[0-9]*' | cut -d: -f2 || echo "0")
  if [[ "$count" -ge "$MIN_EVENTS" ]]; then
    pass "Elasticsearch: ${count} events"
  else
    fail "Elasticsearch: ${count} events (expected >= ${MIN_EVENTS})"
    FAILURES=$((FAILURES + 1))
  fi
}

# --- OpenSearch ---
verify_opensearch() {
  local count
  count=$(curl -sf "http://${OS_HOST}:${OS_PORT}/smoke-os-*/_count" 2>/dev/null | grep -o '"count":[0-9]*' | cut -d: -f2 || echo "0")
  if [[ "$count" -ge "$MIN_EVENTS" ]]; then
    pass "OpenSearch: ${count} events"
  else
    fail "OpenSearch: ${count} events (expected >= ${MIN_EVENTS})"
    FAILURES=$((FAILURES + 1))
  fi
}

# --- Logstash (check via docker compose logs) ---
verify_logstash() {
  local count
  count=$(docker compose -f "${COMPOSE_FILE}" logs logstash-backend 2>/dev/null | grep -c "dateTime" || true)
  count=${count:-0}
  if [[ "$count" -ge "$MIN_EVENTS" ]]; then
    pass "Logstash: ${count} events in logs"
  else
    fail "Logstash: ${count} events in logs (expected >= ${MIN_EVENTS})"
    FAILURES=$((FAILURES + 1))
  fi
}

# --- Loki ---
verify_loki() {
  local response
  # Query for any streams
  response=$(curl -sf "http://${LOKI_HOST}:${LOKI_PORT}/loki/api/v1/query?query=%7Bjob%3D%221c-eventlog%22%7D&limit=1" 2>/dev/null || echo "")
  if echo "$response" | grep -q '"values"'; then
    pass "Loki: data found"
    return
  fi

  # Fallback: check label values
  local labels
  labels=$(curl -sf "http://${LOKI_HOST}:${LOKI_PORT}/loki/api/v1/labels" 2>/dev/null || echo "")
  if echo "$labels" | grep -q "job"; then
    pass "Loki: labels found (data ingested)"
  else
    fail "Loki: no data found"
    FAILURES=$((FAILURES + 1))
  fi
}

# --- Alloy (check via docker compose logs) ---
verify_alloy() {
  local count
  count=$(docker compose -f "${COMPOSE_FILE}" logs alloy-backend 2>/dev/null | grep -c "LogRecord" || true)
  count=${count:-0}
  if [[ "$count" -ge "$MIN_EVENTS" ]]; then
    pass "Alloy: ${count} LogRecords in logs"
  else
    fail "Alloy: ${count} LogRecords in logs (expected >= ${MIN_EVENTS})"
    FAILURES=$((FAILURES + 1))
  fi
}

# --- VictoriaLogs ---
verify_victorialogs() {
  local count
  count=$(curl -sf "http://${VL_HOST}:${VL_PORT}/select/logsql/hits?query=*&start=2020-01-01&step=1y" 2>/dev/null | grep -o '"total":[0-9]*' | head -1 | cut -d: -f2 || echo "0")
  if [[ "$count" -ge "$MIN_EVENTS" ]]; then
    pass "VictoriaLogs: ${count} events"
  else
    fail "VictoriaLogs: no data found"
    FAILURES=$((FAILURES + 1))
  fi
}

verify_clickhouse
verify_elasticsearch
verify_opensearch
verify_logstash
verify_loki
verify_alloy
verify_victorialogs

# ============================================
# 6. Report
# ============================================
echo ""
if [[ "$FAILURES" -eq 0 ]]; then
  log "All 7 backends verified successfully!"
  exit 0
else
  log "${FAILURES} backend(s) failed verification"
  exit 1
fi
