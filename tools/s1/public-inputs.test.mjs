import assert from 'node:assert/strict';
import { cpSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { spawnSync } from 'node:child_process';
import test from 'node:test';
import { verifyPublicInputs } from './public-inputs.mjs';

const root = resolve(import.meta.dirname, '../..');
const buildInputs = 'config/publication/build-inputs';
const files = [
  'config/design/brand.baseline.json',
  'config/source-lock.json',
  'config/stages/s1-design-source.json',
  'config/stages/s1-content-sources.json',
  'config/stages/s1-pdf-source.json',
  `${buildInputs}/design-icons.json`,
  `${buildInputs}/AGPL-3.0-or-later.txt`,
  `${buildInputs}/MIT.txt`,
  `${buildInputs}/content-packages.json`,
  `${buildInputs}/corrupt-body.pdf`,
];

function copyInputs(destination) {
  for (const path of files) {
    const target = join(destination, path);
    mkdirSync(resolve(target, '..'), { recursive: true });
    cpSync(join(root, path), target);
  }
}

function withInputs(action) {
  const temp = mkdtempSync(join(tmpdir(), 's1-public-inputs-'));
  try {
    copyInputs(temp);
    action(temp);
  } finally {
    rmSync(temp, { recursive: true, force: true });
  }
}

test('committed inputs validate offline without desktop or npm cache', () => withInputs(temp => {
  const result = spawnSync(process.execPath, [join(root, 'tools/s1/public-inputs.mjs'), temp], {
    encoding: 'utf8',
    env: { ...process.env, HOME: temp, npm_config_cache: join(temp, 'empty-cache') },
  });
  assert.equal(result.status, 0, result.stderr || result.stdout);
}));

test('rejects changed navigation icon geometry', () => withInputs(temp => {
  const path = join(temp, `${buildInputs}/design-icons.json`);
  const input = JSON.parse(readFileSync(path, 'utf8'));
  input[0].regular += ' ';
  writeFileSync(path, `${JSON.stringify(input, null, 2)}\n`);
  assert.throws(() => verifyPublicInputs(temp), /icon.*(drift|hash|path)/i);
}));

test('rejects changed bundled license text', () => withInputs(temp => {
  const path = join(temp, `${buildInputs}/AGPL-3.0-or-later.txt`);
  writeFileSync(path, `${readFileSync(path, 'utf8')}changed`);
  assert.throws(() => verifyPublicInputs(temp), /license.*(drift|hash)/i);
}));

test('rejects a tampered public package manifest', () => withInputs(temp => {
  const path = join(temp, `${buildInputs}/content-packages.json`);
  const input = JSON.parse(readFileSync(path, 'utf8'));
  input.packages[0].version = '0.0.0';
  writeFileSync(path, `${JSON.stringify(input, null, 2)}\n`);
  assert.throws(() => verifyPublicInputs(temp), /package.*(manifest|lock|pin|hash)/i);
}));

test('rejects an altered synthetic PDF input', () => withInputs(temp => {
  const path = join(temp, `${buildInputs}/corrupt-body.pdf`);
  const input = readFileSync(path);
  input[0] ^= 1;
  writeFileSync(path, input);
  assert.throws(() => verifyPublicInputs(temp), /pdf.*(drift|hash|ascii)/i);
}));

test('desktop-only verification refuses to run without its frozen checkout', () => {
  const temp = mkdtempSync(join(tmpdir(), 's1-desktop-inputs-missing-'));
  try {
    const missing = join(temp, 'dstu-node');
    const result = spawnSync(process.execPath, [join(root, 'tools/s1/desktop-inputs.mjs'), missing], { encoding: 'utf8' });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /desktop.*(missing|checkout|source)/i);
  } finally {
    rmSync(temp, { recursive: true, force: true });
  }
});
