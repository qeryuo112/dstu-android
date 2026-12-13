import { execFileSync } from 'node:child_process';
import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, resolve } from 'node:path';
import { FROZEN_PLAN, FROZEN_REF, readFrozenPlanningFile } from '../publication/frozen-inputs.mjs';
import { pathToFileURL } from 'node:url';
import { baselinePath, desktop, frozenCommit, readJson, scenarioTokens, validateBaseline } from './design-data.mjs';
import { sourceDifferences, sourceHashDifferences } from './design-source.mjs';

function comparable(token) {
  return {
    computed: token?.computed, kind: token?.kind, resolution: token?.res,
    color: token?.color, kotlin: token?.kotlin,
  };
}

export function resolvedDifferences(expected, actual) {
  const differences = [];
  for (const mode of expected.palettes.modes) for (const palette of expected.palettes.all) {
    const before = scenarioTokens(expected, mode, palette);
    const after = scenarioTokens(actual, mode, palette);
    for (const name of new Set([...Object.keys(before), ...Object.keys(after)])) {
      if (JSON.stringify(comparable(before[name])) === JSON.stringify(comparable(after[name]))) continue;
      const src = after[name]?.src ?? before[name]?.src;
      differences.push({ scenario: `${mode}/${palette}`, token: name,
        source: src?.file ? `${src.file}:${src.line ?? '?'}` : null,
        expected: comparable(before[name]), actual: comparable(after[name]) });
    }
  }
  return differences;
}

export function semanticSnapshot(snapshot) {
  const { engine, ...semantic } = snapshot;
  return semantic;
}

async function collectWithFrozenSource(desktopRoot) {
  const temp = mkdtempSync(resolve(tmpdir(), 'dstu-design-snapshot-'));
  try {
    const root = resolve(temp, 'dstu-android');
    const plan = resolve(root, FROZEN_PLAN);
    mkdirSync(dirname(plan), { recursive: true });
    writeFileSync(plan, readFrozenPlanningFile(FROZEN_REF, FROZEN_PLAN));
    const tools = resolve(root, 'tools/baseline');
    mkdirSync(tools, { recursive: true });
    copyFileSync(resolve(import.meta.dirname, '../baseline/design.mjs'), resolve(tools, 'design.mjs'));
    const library = readFileSync(resolve(import.meta.dirname, '../baseline/lib.mjs'), 'utf8')
      .replace('export const workspace = dirname(root);', `export const workspace = ${JSON.stringify(dirname(desktopRoot))};`)
      .replace("export const desktop = resolve(workspace, 'dstu-node');", `export const desktop = ${JSON.stringify(desktopRoot)};`);
    writeFileSync(resolve(tools, 'lib.mjs'), library);
    const collector = await import(pathToFileURL(resolve(tools, 'design.mjs')).href);
    return await collector.collect();
  } finally {
    rmSync(temp, { recursive: true, force: true });
  }
}

export async function verify(desktopPath = desktop) {
  const desktopRoot = realpathSync(desktopPath);
  const baseline = readJson(baselinePath);
  validateBaseline(baseline);
  const head = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: desktopRoot, encoding: 'utf8' }).trim();
  if (head !== frozenCommit) throw new Error(`desktop HEAD is ${head}, expected ${frozenCommit}`);
  const source = sourceDifferences(baseline, desktopRoot);
  const hashes = sourceHashDifferences(baseline, desktopRoot);
  let actual;
  try {
    actual = await collectWithFrozenSource(desktopRoot);
  } catch (error) {
    for (const entry of source) console.error(JSON.stringify({ event: 's1.design.source-drift', ...entry }));
    for (const entry of hashes) console.error(JSON.stringify({ event: 's1.design.source-hash-drift', ...entry }));
    throw new Error(`frozen browser collector failed: ${error.message}`, { cause: error });
  }
  const differences = resolvedDifferences(baseline, actual);
  for (const entry of differences) console.error(JSON.stringify({ event: 's1.design.resolved-drift', ...entry }));
  for (const entry of source) console.error(JSON.stringify({ event: 's1.design.source-drift', ...entry }));
  for (const entry of hashes) console.error(JSON.stringify({ event: 's1.design.source-hash-drift', ...entry }));
  const { difference } = await import('../baseline/lib.mjs');
  const snapshotDrift = difference(semanticSnapshot(baseline), semanticSnapshot(actual));
  if (snapshotDrift) console.error(JSON.stringify({ event: 's1.design.snapshot-drift', ...snapshotDrift }));
  if (differences.length || source.length || hashes.length || snapshotDrift) {
    throw new Error(`design drift: ${differences.length} resolved, ${source.length} declarations, ${hashes.length} files`);
  }
  console.log(JSON.stringify({ event: 's1.design.verified', unit: 'S1.11', scenarios: 20,
    tokensPerScenario: 812, colorsPerScenario: 329, engine: `${actual.engine.name} ${actual.engine.version}` }));
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  verify(process.argv[2] ? resolve(process.argv[2]) : desktop)
    .catch(error => { console.error(error.stack); process.exitCode = 1; });
}
