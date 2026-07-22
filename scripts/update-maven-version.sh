#!/bin/bash
set -euo pipefail

NEW_VERSION="${1:-}"

if [[ -z "$NEW_VERSION" ]]; then
    echo "Error: Version argument is required"
    exit 1
fi

echo "=== Updating Maven version to: $NEW_VERSION ==="

if ! command -v mvn &> /dev/null; then
    echo "Error: Maven is not installed"
    exit 1
fi

mvn versions:set \
    -DnewVersion="$NEW_VERSION" \
    -DgenerateBackupPoms=false \
    -DprocessAllModules=true \
    --batch-mode \
    --quiet

if [[ $? -eq 0 ]]; then
    echo "✅ Version updated successfully to $NEW_VERSION"
else
    echo "❌ Failed to update version"
    exit 1
fi
