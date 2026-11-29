// Verify or generate S3.14 data from the locked desktop checkout and tiktoken.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const root = fileURLToPath(new URL('../../', import.meta.url));
const lock = JSON.parse(readFileSync(resolve(root, 'config/source-lock.json'), 'utf8'));
const source = lock.repositories.find(it => it.id === 'desktop');
const tiktoken = lock.packages.find(it => it.id === 'tiktoken');
const desktop = resolve(root, '..', source.path);
const packageDir = resolve(root, '..', tiktoken.path);
const git = (...args) => execFileSync('git', ['-C', desktop, ...args], { encoding: 'utf8' }).trim();
assert.deepEqual(git('rev-parse', 'HEAD', 'HEAD^{tree}').split('\n'), [source.commit, source.tree]);
git('diff', '--exit-code', 'HEAD', '--', 'host/platform/native/tokenizer', 'scripts/model-capability-registry.json', 'src/utils/apiCapabilityEngine.ts', 'package-lock.json');
assert.equal(JSON.parse(readFileSync(resolve(packageDir, 'package.json'), 'utf8')).version, tiktoken.version);
const sha = value => createHash('sha256').update(value).digest('hex');
const exactInput = (file, expected) => {
  const input = readFileSync(file);
  assert.equal(sha(input), expected);
  return input;
};
const resources = 'services/providers/backend/src/main/resources';
const testResources = 'services/providers/backend/src/test/resources';
const emit = (path, value) => {
  const target = resolve(root, path);
  if (process.argv.includes('--write')) writeFileSync(target, value, { flag: 'wx' });
  else assert.equal(readFileSync(target, 'utf8'), value, path);
};
const words = {
  cl100k_base: '49a4e05dea02c8fafbd50cc4725c4aab8f39386c0afedef118e0dfebc2fe523a',
  o200k_base: 'df53e1a5f146e33a1b144d12ad9d685ee1b54dbc8b0950791ed45c933b119dc1',
};
for (const [name, hash] of Object.entries(words)) {
  const records = JSON.parse(exactInput(resolve(packageDir, `encoders/${name}.json`), hash));
  const [header, zero, ...ranks] = records.bpe_ranks.trim().split(/\s+/u);
  assert.deepEqual([header, zero], ['!', '0']);
  const converted = ranks.join('\n') + '\n';
  const specials = Object.entries(records.special_tokens).map(([key, id]) => `${key}\t${id}`).join('\n') + '\n';
  for (const [extension, contents] of [['ranks', converted], ['specials', specials], ['pat', records.pat_str]]) {
    const path = `${resources}/tokenizer/${name}.${extension}.txt`;
    if (!process.argv.includes('--catalog-only')) emit(path, contents);
  }
}
const registrySha = 'c8642f1a7f145a81cbe2f08e2ed13b7b0571c8e81fbfaad5c5bd8a93ffe18ee7';
const registry = JSON.parse(exactInput(resolve(desktop, 'scripts/model-capability-registry.json'), registrySha));
const records = registry.records.flatMap(({ vendor, models }) => models.map(value => ({
  id: value.model_id, vendor, scope: value.provider_scope, providerId: value.provider_model_id,
  alias: value.alias_of, kind: value.model_kind ?? 'chat', status: value.status,
  source: value.source_url, verifiedAt: value.verified_at,
  flags: value.capabilities,
})));
const code = readFileSync(resolve(desktop, 'src/utils/apiCapabilityEngine.ts'), 'utf8');
const table = code.split('const CONTEXT_WINDOW_RULES:')[1].split('\n];')[0];
const rules = [...table.matchAll(/^\s*\{ pattern: \/(.+)\/i, window: ([\d_]+) \}/gmu)]
  .map(([, pattern, count]) => ({ pattern, window: Number(count.replaceAll('_', '')) }));
assert.equal(rules.length, [...table.matchAll(/^\s*\{ pattern: /gmu)].length);
assert.equal(records.length, 209);
const catalog = { desktop: source.commit, version: registry.updated_at, sourceSha256: registrySha, records, rules };
emit(`${resources}/tokenizer/model-capabilities.json`, JSON.stringify(catalog) + '\n');

if (!process.argv.includes('--catalog-only')) {
  // Fixture texts are synthetic checked-in inputs. Only IDs are compared against desktop output.
  const { tokenizer } = await import(pathToFileURL(resolve(desktop, 'host/platform/native/tokenizer/index.ts')).href);
  const fixture = JSON.parse(readFileSync(resolve(root, testResources, 's314-oracle-fixtures.json'), 'utf8'));
  for (const sample of Object.values(fixture.cases)) {
    assert.deepEqual(tokenizer.encode(sample.text), sample.cl100k);
    assert.deepEqual(tokenizer.encode(sample.text, 'gpt-4o'), sample.o200k);
  }
  assert.deepEqual(tokenizer.encode('1234567890'), [4513, 10961, 16474, 15]);
  console.log(JSON.stringify({ event: 's314.tokenizer.oracle.verified', version: tiktoken.version, pairs: Object.keys(fixture.cases).length * 2 + 1 }));
}
console.log(JSON.stringify({ event: 's314.catalog.oracle.verified', desktop: source.commit, records: records.length, rules: rules.length }));
