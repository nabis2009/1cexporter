#!/usr/bin/env node
import { execFileSync } from 'node:child_process';
import { chmodSync, mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const commonDir = execFileSync(
  'git',
  ['rev-parse', '--path-format=absolute', '--git-common-dir'],
  { encoding: 'utf8' }
).trim();

const hooksDir = join(commonDir, 'hooks');
mkdirSync(hooksDir, { recursive: true });

const hookPath = join(hooksDir, 'commit-msg');
const hookScript = `#!/bin/sh
set -e
if [ -x "./node_modules/.bin/commitlint" ]; then
  exec npx --no -- commitlint --edit "$1"
fi
COMMON_DIR="$(git rev-parse --path-format=absolute --git-common-dir 2>/dev/null || true)"
MAIN_ROOT="$(dirname "$COMMON_DIR")"
if [ -n "$COMMON_DIR" ] && [ -x "$MAIN_ROOT/node_modules/.bin/commitlint" ]; then
  NODE_PATH="$MAIN_ROOT/node_modules" exec "$MAIN_ROOT/node_modules/.bin/commitlint" --edit "$1"
fi
exec npx --no -- commitlint --edit "$1"
`;

writeFileSync(hookPath, hookScript, 'utf8');
chmodSync(hookPath, 0o755);
console.log(`Installed commit-msg hook at ${hookPath}`);
