import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, relative, resolve } from 'node:path';
import test from 'node:test';
import { baselinePath, readJson, validateBaseline } from './design-data.mjs';

const root = resolve(import.meta.dirname, '../..');

function outputDigest(directory) {
  const paths = readdirSync(directory, { recursive: true, withFileTypes: true })
    .filter(entry => entry.isFile())
    .map(entry => join(entry.parentPath, entry.name))
    .sort((left, right) => relative(directory, left) < relative(directory, right) ? -1 : relative(directory, left) > relative(directory, right) ? 1 : 0);
  const summary = createHash('sha256');
  for (const path of paths) {
    summary.update(relative(directory, path));
    summary.update('\0');
    summary.update(createHash('sha256').update(readFileSync(path)).digest('hex'));
    summary.update('\n');
  }
  return { count: paths.length, sha256: summary.digest('hex') };
}

test('design baseline retains all frozen semantic tokens', () => {
  const baseline = readJson(baselinePath);
  validateBaseline(baseline);
  assert.equal(baseline.palettes.modes.length * baseline.palettes.all.length, 20);
  assert.equal(Object.keys(baseline.scenarios['light/default'].tokens).length, 812);
});

test('design generation is byte-identical with only committed public inputs available', () => {
  const temp = mkdtempSync(join(tmpdir(), 's1-public-design-'));
  try {
    const android = join(temp, 'dstu-android');
    mkdirSync(join(android, 'tools'), { recursive: true });
    cpSync(join(root, 'tools/s1'), join(android, 'tools/s1'), { recursive: true });
    cpSync(join(root, 'config/design'), join(android, 'config/design'), { recursive: true });
    cpSync(join(root, 'config/stages/s1-design-source.json'), join(android, 'config/stages/s1-design-source.json'));
    if (existsSync(join(root, 'config/publication/build-inputs'))) {
      cpSync(join(root, 'config/publication/build-inputs'), join(android, 'config/publication/build-inputs'), { recursive: true });
    }
    const output = join(temp, 'generated');
    const result = spawnSync(process.execPath, [join(android, 'tools/s1/design-generate.mjs'), output], {
      cwd: temp,
      encoding: 'utf8',
      env: { ...process.env, HOME: temp, npm_config_cache: join(temp, 'empty-npm-cache') },
    });
    assert.equal(result.status, 0, result.stderr || result.stdout);
    assert.deepEqual(outputDigest(output), {
      count: 57,
      sha256: '83ad6257e02e89d425b1738f6412c7e3e208957208a0e90096d60bd50eb912e2',
    });
    const verification = spawnSync(process.execPath, [join(android, 'tools/s1/design-public-verify.mjs')], {
      cwd: temp,
      encoding: 'utf8',
      env: { ...process.env, HOME: temp, npm_config_cache: join(temp, 'empty-npm-cache') },
    });
    assert.equal(verification.status, 0, verification.stderr || verification.stdout);
  } finally {
    rmSync(temp, { recursive: true, force: true });
  }
});
