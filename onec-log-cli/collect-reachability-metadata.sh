#!/usr/bin/env bash
#
# Collects GraalVM reachability metadata using the native-image tracing agent.
#
# Prerequisites:
#   - GraalVM JDK 25+ installed and active (JAVA_HOME pointing to GraalVM)
#   - Project built: ./mvnw clean package -DskipTests -pl onec-log-cli -am
#   - Test log files available (uses onec-log-testkit sample logs by default)
#
# Usage:
#   ./onec-log-cli/collect-reachability-metadata.sh [--log-dir /path/to/logs] [--merge]
#
# Options:
#   --log-dir DIR   Directory containing .lgp and 1Cv8.lgf files (default: auto-detect from testkit)
#   --merge         Merge with existing config instead of overwriting
#   --ch-url URL    Also run ClickHouse export scenario (requires running ClickHouse)
#   --es-hosts URL  Also run Elasticsearch export scenario (requires running Elasticsearch)
#   --es-index NAME Elasticsearch index name (default: test-metadata)
#   --help          Show this help message

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CLI_MODULE="${PROJECT_ROOT}/onec-log-cli"
NATIVE_CONFIG_DIR="${CLI_MODULE}/src/main/resources/META-INF/native-image/com.onec.log/onec-log-cli"
AGENT_OUTPUT_DIR="${CLI_MODULE}/target/native-agent-output"
FILTER_FILE="${NATIVE_CONFIG_DIR}/agent-filter.json"

LOG_DIR=""
MERGE_MODE=false
CH_URL=""
ES_HOSTS=""
ES_INDEX="test-metadata"

usage() {
    head -n 18 "${BASH_SOURCE[0]}" | tail -n +2 | sed 's/^# \?//'
    exit 0
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --log-dir)   LOG_DIR="$2"; shift 2 ;;
        --merge)     MERGE_MODE=true; shift ;;
        --ch-url)    CH_URL="$2"; shift 2 ;;
        --es-hosts)  ES_HOSTS="$2"; shift 2 ;;
        --es-index)  ES_INDEX="$2"; shift 2 ;;
        --help|-h)   usage ;;
        *)           echo "Unknown option: $1"; usage ;;
    esac
done

# Validate Java is GraalVM
if ! java -version 2>&1 | grep -qi "graalvm\|native-image"; then
    echo "WARNING: Current JDK may not be GraalVM. The tracing agent requires GraalVM JDK."
    echo "Install with: sdk install java 25.ea-graalce"
    echo "Current: $(java -version 2>&1 | head -1)"
    echo ""
    read -rp "Continue anyway? [y/N] " answer
    if [[ "${answer}" != "y" && "${answer}" != "Y" ]]; then
        exit 1
    fi
fi

# Find CLI jar
CLI_JAR=$(find "${CLI_MODULE}/target" -maxdepth 1 -name "onec-log-cli-*-exec.jar" 2>/dev/null | head -1)
if [[ -z "${CLI_JAR}" ]]; then
    echo "ERROR: CLI jar not found. Build first:"
    echo "  ./mvnw clean package -DskipTests -pl onec-log-cli -am"
    exit 1
fi
echo "Using CLI jar: ${CLI_JAR}"

# Find test log files
if [[ -z "${LOG_DIR}" ]]; then
    TESTKIT_LOGS="${PROJECT_ROOT}/onec-log-testkit/src/test/resources/sample-logs"
    E2E_DIRS=$(find "${PROJECT_ROOT}" -path "*/target/e2e-temp-*/*/1Cv8Log" -type d 2>/dev/null | head -1)

    if [[ -n "${E2E_DIRS}" ]]; then
        LOG_DIR="${E2E_DIRS}"
        echo "Using e2e test logs: ${LOG_DIR}"
    elif [[ -d "${TESTKIT_LOGS}" ]]; then
        LOG_DIR="${TESTKIT_LOGS}"
        echo "Using testkit sample logs: ${LOG_DIR}"
    else
        echo "ERROR: No test log directory found."
        echo "Provide --log-dir with a directory containing .lgp and 1Cv8.lgf files."
        exit 1
    fi
fi

# Find .lgp files
LGP_FILES=$(find "${LOG_DIR}" -name "*.lgp" -not -name "corrupted*" 2>/dev/null)
if [[ -z "${LGP_FILES}" ]]; then
    echo "ERROR: No .lgp files found in ${LOG_DIR}"
    exit 1
fi

# Prepare output directory
rm -rf "${AGENT_OUTPUT_DIR}"
mkdir -p "${AGENT_OUTPUT_DIR}"

# Determine agent mode
if ${MERGE_MODE}; then
    AGENT_MODE="config-merge-dir"
    # Copy existing config as base for merging
    if [[ -f "${NATIVE_CONFIG_DIR}/reflect-config.json" ]]; then
        cp "${NATIVE_CONFIG_DIR}/reflect-config.json" "${AGENT_OUTPUT_DIR}/" 2>/dev/null || true
        cp "${NATIVE_CONFIG_DIR}/resource-config.json" "${AGENT_OUTPUT_DIR}/" 2>/dev/null || true
        cp "${NATIVE_CONFIG_DIR}/serialization-config.json" "${AGENT_OUTPUT_DIR}/" 2>/dev/null || true
    fi
else
    AGENT_MODE="config-output-dir"
fi

AGENT_OPTS=(-agentlib:native-image-agent=${AGENT_MODE}=${AGENT_OUTPUT_DIR})
if [[ -f "${FILTER_FILE}" ]]; then
    AGENT_OPTS[0]="${AGENT_OPTS[0]},caller-filter-file=${FILTER_FILE}"
fi

SCENARIO_COUNT=0
run_scenario() {
    local description="$1"
    shift
    SCENARIO_COUNT=$((SCENARIO_COUNT + 1))
    echo ""
    echo "=== Scenario ${SCENARIO_COUNT}: ${description} ==="
    # After first run, always merge
    if [[ ${SCENARIO_COUNT} -gt 1 ]]; then
        AGENT_OPTS=(-agentlib:native-image-agent=config-merge-dir=${AGENT_OUTPUT_DIR})
        if [[ -f "${FILTER_FILE}" ]]; then
            AGENT_OPTS[0]="${AGENT_OPTS[0]},caller-filter-file=${FILTER_FILE}"
        fi
    fi

    echo "Running: java ${AGENT_OPTS[*]} -jar ${CLI_JAR} $*"

    # Run and capture exit code (some scenarios may fail if no DB is available)
    java "${AGENT_OPTS[@]}" -jar "${CLI_JAR}" "$@" || {
        echo "Scenario exited with code $? (may be expected if target is unavailable)"
    }
}

# Scenario 1: Help output (exercises picocli reflection)
run_scenario "Help output" --help

# Scenario 2: Status command
run_scenario "Status command" status

# Scenario 3: Export to stdout (JSON) for each .lgp file
while IFS= read -r lgp_file; do
    run_scenario "JSON export: $(basename "${lgp_file}")" \
        export "${lgp_file}" --format json --target stdout
done <<< "${LGP_FILES}"

# Scenario 4: Export to stdout (CSV) for first .lgp file
FIRST_LGP=$(echo "${LGP_FILES}" | head -1)
run_scenario "CSV export: $(basename "${FIRST_LGP}")" \
    export "${FIRST_LGP}" --format csv --target stdout

# Scenario 5: ClickHouse export (if URL provided)
if [[ -n "${CH_URL}" ]]; then
    run_scenario "ClickHouse export" \
        export "${FIRST_LGP}" --target clickhouse --ch-url "${CH_URL}"
fi

# Scenario 6: Elasticsearch export (if hosts provided)
if [[ -n "${ES_HOSTS}" ]]; then
    run_scenario "Elasticsearch export" \
        export "${FIRST_LGP}" --target elasticsearch \
        --es-hosts "${ES_HOSTS}" --es-index "${ES_INDEX}"
fi

echo ""
echo "=== Collection complete: ${SCENARIO_COUNT} scenarios ==="
echo ""

# Show generated files
echo "Generated metadata files in ${AGENT_OUTPUT_DIR}:"
ls -la "${AGENT_OUTPUT_DIR}/"*.json 2>/dev/null || echo "  (no files generated)"

# Offer to copy to source
echo ""
echo "To apply the collected metadata, review and copy files:"
echo "  cp ${AGENT_OUTPUT_DIR}/reflect-config.json ${NATIVE_CONFIG_DIR}/"
echo "  cp ${AGENT_OUTPUT_DIR}/resource-config.json ${NATIVE_CONFIG_DIR}/"
echo "  cp ${AGENT_OUTPUT_DIR}/serialization-config.json ${NATIVE_CONFIG_DIR}/"
echo ""
echo "Or use --merge mode to merge with existing configuration on next run."
echo ""
echo "After updating, verify with native build:"
echo "  ./mvnw clean package -pl onec-log-cli -am -Pnative -DskipTests"
