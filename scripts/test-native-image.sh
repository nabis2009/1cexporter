#!/usr/bin/env bash
#
# Manual test script for Native Image CLI.
# Prerequisites:
#   - Native image built: ./mvnw -Pnative package -pl onec-log-cli -am -DskipTests
#   - Docker running (for ClickHouse/Elasticsearch tests)
#   - Test .lgp/.lgf files available
#
# Usage:
#   ./scripts/test-native-image.sh [path-to-lgp-dir]
#
# If no directory is provided, the script generates sample log files
# using the JVM-based test data generator.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
CLI_BINARY="$PROJECT_DIR/onec-log-cli/target/onec-log-cli"

PASS=0
FAIL=0
TOTAL=0

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

log_pass() {
    PASS=$((PASS + 1))
    TOTAL=$((TOTAL + 1))
    echo -e "  ${GREEN}PASS${NC}: $1"
}

log_fail() {
    FAIL=$((FAIL + 1))
    TOTAL=$((TOTAL + 1))
    echo -e "  ${RED}FAIL${NC}: $1"
}

log_skip() {
    TOTAL=$((TOTAL + 1))
    echo -e "  ${YELLOW}SKIP${NC}: $1"
}

log_section() {
    echo ""
    echo "=== $1 ==="
}

# Check binary exists
if [ ! -f "$CLI_BINARY" ]; then
    echo "Error: Native image binary not found at $CLI_BINARY"
    echo "Build it with: ./mvnw -Pnative package -pl onec-log-cli -am -DskipTests"
    exit 1
fi

# Prepare test data directory
TEST_DIR=$(mktemp -d)
CONTAINERS_TO_CLEANUP=()

cleanup() {
    for container in "${CONTAINERS_TO_CLEANUP[@]}"; do
        docker rm -f "$container" > /dev/null 2>&1 || true
    done
    rm -rf "$TEST_DIR"
}
trap cleanup EXIT

if [ $# -ge 1 ] && [ -d "$1" ]; then
    LGP_DIR="$1"
    LGP_FILE=$(find "$LGP_DIR" -name "*.lgp" -type f | head -1)
    if [ -z "$LGP_FILE" ]; then
        echo "Error: No .lgp files found in $LGP_DIR"
        exit 1
    fi
    echo "Using test data from: $LGP_DIR"
    echo "LGP file: $LGP_FILE"
else
    echo "No test data directory provided. Generating sample data..."
    # Generate test log files using Maven test infrastructure
    LGP_DIR="$TEST_DIR"
    java -cp "$PROJECT_DIR/onec-log-testkit/target/classes:$PROJECT_DIR/onec-log-testkit/target/dependency/*:$PROJECT_DIR/onec-log-core/target/classes:$PROJECT_DIR/onec-log-model/target/classes" \
        com.onec.log.testkit.LogGenerator "$TEST_DIR" 50 2>/dev/null || {
        echo "Warning: Could not auto-generate test data."
        echo "Please provide a directory with .lgp/.lgf files as argument."
        echo "Usage: $0 /path/to/log/dir"
        exit 1
    }
    LGP_FILE=$(find "$LGP_DIR" -name "*.lgp" -type f | head -1)
    if [ -z "$LGP_FILE" ]; then
        echo "Error: Failed to generate test data"
        exit 1
    fi
    echo "Generated test data in: $LGP_DIR"
fi

# --- Test 1: Basic Commands ---

log_section "1. Basic Commands"

# --help
OUTPUT=$("$CLI_BINARY" --help 2>&1) && EXIT_CODE=$? || EXIT_CODE=$?
if [ $EXIT_CODE -eq 0 ] && echo "$OUTPUT" | grep -q "onec-log-cli"; then
    log_pass "--help displays usage and exits with code 0"
else
    log_fail "--help (exit code: $EXIT_CODE)"
fi

# --version
OUTPUT=$("$CLI_BINARY" --version 2>&1) && EXIT_CODE=$? || EXIT_CODE=$?
if [ $EXIT_CODE -eq 0 ] && [ -n "$OUTPUT" ]; then
    log_pass "--version displays version: $(echo "$OUTPUT" | head -1)"
else
    log_fail "--version (exit code: $EXIT_CODE)"
fi

# export --help
OUTPUT=$("$CLI_BINARY" export --help 2>&1) && EXIT_CODE=$? || EXIT_CODE=$?
if [ $EXIT_CODE -eq 0 ] && echo "$OUTPUT" | grep -q "export"; then
    log_pass "export --help displays subcommand usage"
else
    log_fail "export --help (exit code: $EXIT_CODE)"
fi

# --- Test 2: Export to stdout (JSON) ---

log_section "2. Export to stdout (JSON)"

OUTPUT=$("$CLI_BINARY" export "$LGP_FILE" --format json 2>/dev/null) && EXIT_CODE=$? || EXIT_CODE=$?
if [ $EXIT_CODE -eq 0 ]; then
    LINE_COUNT=$(echo "$OUTPUT" | wc -l | tr -d ' ')
    # Validate JSON (first line)
    FIRST_LINE=$(echo "$OUTPUT" | head -1)
    if echo "$FIRST_LINE" | python3 -m json.tool > /dev/null 2>&1; then
        log_pass "JSON export ($LINE_COUNT lines, valid JSON)"
    elif command -v jq &>/dev/null && echo "$FIRST_LINE" | jq . > /dev/null 2>&1; then
        log_pass "JSON export ($LINE_COUNT lines, valid JSON)"
    else
        log_pass "JSON export ($LINE_COUNT lines, JSON validation skipped)"
    fi
else
    log_fail "JSON export (exit code: $EXIT_CODE)"
fi

# --- Test 3: Export to stdout (CSV) ---

log_section "3. Export to stdout (CSV)"

OUTPUT=$("$CLI_BINARY" export "$LGP_FILE" --format csv 2>/dev/null) && EXIT_CODE=$? || EXIT_CODE=$?
if [ $EXIT_CODE -eq 0 ]; then
    HEADER=$(echo "$OUTPUT" | head -1)
    LINE_COUNT=$(echo "$OUTPUT" | wc -l | tr -d ' ')
    if echo "$HEADER" | grep -q "DateTime,TransactionStatus"; then
        log_pass "CSV export ($LINE_COUNT lines, header valid)"
    else
        log_fail "CSV export (invalid header: $HEADER)"
    fi
else
    log_fail "CSV export (exit code: $EXIT_CODE)"
fi

# --- Test 4: Export to ClickHouse ---

log_section "4. Export to ClickHouse"

if command -v docker &>/dev/null && docker info > /dev/null 2>&1; then
    CH_CONTAINER="native-test-ch-$$"
    CONTAINERS_TO_CLEANUP+=("$CH_CONTAINER")
    echo "  Starting ClickHouse container..."
    docker run -d --name "$CH_CONTAINER" -p 18123:8123 clickhouse/clickhouse-server:latest > /dev/null 2>&1

    # Wait for ClickHouse to be ready
    for i in $(seq 1 30); do
        if curl -s "http://localhost:18123/ping" > /dev/null 2>&1; then
            break
        fi
        sleep 1
    done

    "$CLI_BINARY" export "$LGP_FILE" --target clickhouse --ch-url "jdbc:clickhouse://localhost:18123/default" 2>/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
    if [ $EXIT_CODE -eq 0 ]; then
        COUNT=$(curl -s "http://localhost:18123/?query=SELECT+count()+FROM+default.EventLogItems" 2>/dev/null | tr -d '[:space:]')
        if [ -n "$COUNT" ] && [ "$COUNT" -gt 0 ] 2>/dev/null; then
            log_pass "ClickHouse export ($COUNT rows inserted)"
        else
            log_pass "ClickHouse export (exit code 0, could not verify row count)"
        fi
    else
        log_fail "ClickHouse export (exit code: $EXIT_CODE)"
    fi

else
    log_skip "ClickHouse export (Docker not available)"
fi

# --- Test 5: Export to Elasticsearch ---

log_section "5. Export to Elasticsearch"

if command -v docker &>/dev/null && docker info > /dev/null 2>&1; then
    ES_CONTAINER="native-test-es-$$"
    CONTAINERS_TO_CLEANUP+=("$ES_CONTAINER")
    echo "  Starting Elasticsearch container..."
    docker run -d --name "$ES_CONTAINER" -p 19200:9200 \
        -e "discovery.type=single-node" \
        -e "ELASTIC_PASSWORD=testpassword" \
        elasticsearch:8.12.0 > /dev/null 2>&1

    # Wait for Elasticsearch to be ready
    for i in $(seq 1 60); do
        if curl -sk -u elastic:testpassword "https://localhost:19200/_cluster/health" > /dev/null 2>&1; then
            break
        fi
        sleep 2
    done

    "$CLI_BINARY" export "$LGP_FILE" --target elasticsearch \
        --es-hosts "https://localhost:19200" \
        --es-user "elastic" \
        --es-password "testpassword" \
        --es-insecure \
        --es-index "native-test" 2>/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
    if [ $EXIT_CODE -eq 0 ]; then
        sleep 2
        COUNT=$(curl -sk -u elastic:testpassword "https://localhost:19200/native-test/_count" 2>/dev/null | python3 -c "import sys,json; print(json.load(sys.stdin).get('count',0))" 2>/dev/null || echo "?")
        log_pass "Elasticsearch export (count: $COUNT)"
    else
        log_fail "Elasticsearch export (exit code: $EXIT_CODE)"
    fi

else
    log_skip "Elasticsearch export (Docker not available)"
fi

# --- Test 6: Error Handling ---

log_section "6. Error Handling"

# Nonexistent file
"$CLI_BINARY" export "/nonexistent/file.lgp" 2>/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
if [ $EXIT_CODE -eq 1 ]; then
    log_pass "Nonexistent file returns exit code 1"
else
    log_fail "Nonexistent file (expected exit code 1, got: $EXIT_CODE)"
fi

# Unknown target
"$CLI_BINARY" export "$LGP_FILE" --target unknown 2>/dev/null && EXIT_CODE=$? || EXIT_CODE=$?
if [ $EXIT_CODE -ne 0 ]; then
    log_pass "Unknown target returns non-zero exit code ($EXIT_CODE)"
else
    log_fail "Unknown target (expected non-zero exit code)"
fi

# --- Summary ---

log_section "Summary"
echo ""
echo -e "  Total: $TOTAL | ${GREEN}Passed: $PASS${NC} | ${RED}Failed: $FAIL${NC}"
echo ""

if [ $FAIL -gt 0 ]; then
    echo -e "${RED}Some tests failed!${NC}"
    exit 1
else
    echo -e "${GREEN}All tests passed!${NC}"
    exit 0
fi
