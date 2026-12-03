#!/usr/bin/env node
import { execFileSync, spawnSync } from 'node:child_process';

const targetRef = process.env.COMMITLINT_BASE_REF || 'origin/develop';
const base = execFileSync('git', ['merge-base', targetRef, 'HEAD'], { encoding: 'utf8' }).trim();
const head = execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim();

if (base === head) {
  console.log(`No commits ahead of ${targetRef} to lint.`);
  process.exit(0);
}

const result = spawnSync('npx', ['--no', '--', 'commitlint', '--from', base, '--to', 'HEAD'], {
  stdio: 'inherit',
});
process.exit(result.status ?? 1);
