import { createHash } from 'node:crypto';
import { cpSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, relative, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { test } from 'node:test';
import assert from 'node:assert/strict';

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

test('copies the exact locked assets from verified npm cache without a desktop checkout', async () => {
  const temp = mkdtempSync(join(tmpdir(), 's115-public-content-'));
  try {
    const android = join(temp, 'dstu-android');
    mkdirSync(join(android, 'tools/s1'), { recursive: true });
    mkdirSync(join(android, 'config/stages'), { recursive: true });
    mkdirSync(join(android, 'config/publication/build-inputs'), { recursive: true });
    for (const file of ['content-assets.mjs', 'content-archive.mjs', 'content-packages.mjs']) {
      cpSync(join(root, 'tools/s1', file), join(android, 'tools/s1', file));
    }
    cpSync(join(root, 'config/source-lock.json'), join(android, 'config/source-lock.json'));
    cpSync(join(root, 'config/stages/s1-content-sources.json'), join(android, 'config/stages/s1-content-sources.json'));
    cpSync(join(root, 'config/publication/build-inputs/content-packages.json'), join(android, 'config/publication/build-inputs/content-packages.json'));
    const { copyContentInputs, inspectContentInputs } = await import(pathToFileURL(join(android, 'tools/s1/content-assets.mjs')).href);
    const output = join(temp, 'generated');
    assert.equal(copyContentInputs(output), 124);
    assert.deepEqual(outputDigest(output), {
      count: 124,
      sha256: 'abd504e9b822a065ca37d7f968654176439c7d8629a948318acd365dd0a7b497',
    });
    assert.match(readFileSync(join(output, 'content/vendor/licenses/mermaid/LICENSE'), 'utf8'), /MIT License/);
    assert.match(readFileSync(join(output, 'content/vendor/licenses/embedded/d3-array@2.12.1/LICENSE'), 'utf8'), /Redistribution and use/);
    assert.equal(inspectContentInputs().fonts.count, 60);
  } finally {
    rmSync(temp, { recursive: true, force: true });
  }
});
