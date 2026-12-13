import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, symlinkSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { resolve } from 'node:path';
import { root, frozenInputScopes, verifyArchivedFrozenEvidence } from './frozen-inputs.mjs';

test('standalone frozen-input gate checks the public manifest without sibling repositories', t => {
  const temp = mkdtempSync(resolve(tmpdir(), 'dstu-standalone-'));
  t.after(() => rmSync(temp, { recursive: true, force: true }));
  const checkout = resolve(temp, 'android');
  mkdirSync(checkout);
  for (const dir of ['config', 'desktop-increment', 'docs', 'fixtures', 'tools']) {
    symlinkSync(resolve(root, dir), resolve(checkout, dir), 'dir');
  }
  symlinkSync(resolve(root, 'NOTICE'), resolve(checkout, 'NOTICE'), 'file');
  const output = execFileSync(process.execPath, [
    '--preserve-symlinks', '--preserve-symlinks-main', 'tools/s1/frozen-inputs.mjs',
  ], { cwd: checkout, encoding: 'utf8', env: { ...process.env, GIT_CEILING_DIRECTORIES: temp } });
  const result = JSON.parse(output);
  assert.equal(result.verificationSource, 'hash-pinned-public-manifest');
  assert.equal(result.files, 286);
  assert.equal(result.archivedEvidence, 249);
  assert.deepEqual(result.sourceCheckouts, []);
});

test('user-owned live rules are not pinned as S0 product input', () => {
  assert.ok(!frozenInputScopes.includes('docs/rules/rules.txt'));
  for (const scope of ['config', 'fixtures', 'desktop-increment', 'tools/baseline', 'NOTICE',
    'docs/plans/2026-11-15-mobile-full-feature-refactor.md']) assert.ok(frozenInputScopes.includes(scope));
  assert.equal(frozenInputScopes.length, 6);
});

test('archived evidence stays hash-bound to the historical S0 bytes', () => {
  const bytes = Buffer.from('frozen log');
  const entries = [{ path: 'logs/frozen.log', size: bytes.length,
    sha256: createHash('sha256').update(bytes).digest('hex') }];
  assert.equal(verifyArchivedFrozenEvidence(['logs/frozen.log'], entries, () => bytes, 1), 1);
  assert.throws(() => verifyArchivedFrozenEvidence(['logs/frozen.log'], [], () => bytes, 1), /missing archived/u);
  assert.throws(() => verifyArchivedFrozenEvidence(['logs/frozen.log'], entries, () => Buffer.from('tampered'), 1), /bytes changed/u);
  assert.ok(!frozenInputScopes.includes('logs'));
});
