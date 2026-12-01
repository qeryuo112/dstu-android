import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { test } from 'node:test';
import { verifyToolCoverage } from './s3-tool-coverage.mjs';

const root = resolve(import.meta.dirname, '../..');
const load = name => JSON.parse(readFileSync(resolve(root, name), 'utf8'));
const frozen = () => ({
  domains: load('config/baseline/domains.json'),
  executionPlan: load('config/execution-plan.json'),
  activePlan: load('config/planning/active-plan.json'),
});
const withMutation = mutate => {
  const { domains, executionPlan, activePlan } = structuredClone(frozen());
  mutate({ domains, executionPlan, activePlan });
  return [domains, executionPlan, activePlan];
};
const report = () => {
  const { domains, executionPlan, activePlan } = frozen();
  return verifyToolCoverage(domains, executionPlan, activePlan);
};
const toolScenario = (executionPlan, itemId) => executionPlan.scenarios.find(
  scenario => scenario.category === 'domains.toolsUnique' && scenario.itemId === itemId,
);

test('frozen tool rows project to 129 rows, 127 ids and 17 delivery units', () => {
  const projection = report();
  assert.equal(projection.counts.rows, 129);
  assert.equal(projection.counts.uniqueIds, 127);
  assert.equal(projection.counts.deliveryUnits, 17);
  assert.equal(projection.counts.scenarios, 127);
  assert.deepEqual(projection.rows.map(row => row.id), [...projection.rows.map(row => row.id)].sort());
  assert.equal(new Set(projection.rows.map(row => row.id)).size, 127);
  assert.deepEqual(
    projection.units.map(unit => unit.unit),
    [...projection.units.map(unit => unit.unit)].sort(),
  );
});

test('duplicate source rows stay visible with their own evidence', () => {
  const projection = report();
  const read = projection.rows.find(row => row.id === 'agent-skills/SkillMarketReadToolExecutor');
  assert.equal(read.entries.length, 2);
  assert.deepEqual(read.entries.map(entry => entry.file).sort(), [
    'host/plugins/agent-skills/src/skill-market.ts',
    'host/plugins/agent-skills/src/tools/skill-market-tool-executors.ts',
  ]);
  assert.equal(read.owner, 'agent-skills');
  assert.equal(read.deliveryUnit, 'S3.20');
  assert.equal(read.cardRef, 'S3.20/implementation');
});

test('every reported row is tied to a real card of its own unit', () => {
  const projection = report();
  for (const row of projection.rows) {
    assert.match(row.id, /^[a-z][a-z0-9-]*(?:\/[A-Za-z0-9]+|:tool-registration:\S+:\d+)$/u, row.id);
    assert.match(row.deliveryUnit, /^S\d+\.\d+$/u, row.id);
    assert.ok(row.cardRef.startsWith(`${row.deliveryUnit}/`), row.id);
    assert.ok(row.entries.length > 0, row.id);
  }
});

test('the CLI writes the same projection to stdout', () => {
  const result = spawnSync(process.execPath, [resolve(root, 'tools/ci/s3-tool-coverage.mjs')], {
    cwd: root,
    encoding: 'utf8',
  });
  assert.equal(result.status, 0, result.stderr);
  const output = JSON.parse(result.stdout);
  assert.equal(output.event, 'ci.tool-coverage.verified');
  assert.equal(output.counts.rows, 129);
  assert.equal(output.counts.uniqueIds, 127);
  assert.equal(output.counts.deliveryUnits, 17);
  assert.equal(output.rows.length, 127);
});

test('a dropped scenario is rejected', () => {
  const copy = withMutation(({ executionPlan }) => {
    const index = executionPlan.scenarios.findIndex(scenario =>
      scenario.category === 'domains.toolsUnique' && scenario.itemId === 'agent-skills/SkillMarketReadToolExecutor');
    executionPlan.scenarios.splice(index, 1);
  });
  assert.throws(() => verifyToolCoverage(...copy), /without a unique-id scenario/u);
});

test('a renamed scenario becomes an orphan and is rejected', () => {
  const copy = withMutation(({ executionPlan }) => {
    toolScenario(executionPlan, 'agent-skills/SkillMarketReadToolExecutor').itemId = 'agent-skills/RenamedExecutor';
  });
  assert.throws(() => verifyToolCoverage(...copy), /orphan scenario|renamed/u);
});

test('a duplicated scenario is rejected', () => {
  const copy = withMutation(({ executionPlan }) => {
    const scenario = toolScenario(executionPlan, 'agent-skills/SkillMarketReadToolExecutor');
    executionPlan.scenarios.push(structuredClone(scenario));
  });
  assert.throws(() => verifyToolCoverage(...copy), /more than one unique-id scenario/u);
});

test('a scenario without a registered unit is rejected', () => {
  const copy = withMutation(({ executionPlan }) => {
    toolScenario(executionPlan, 'agent-skills/SkillMarketReadToolExecutor').unit = 'S9.99';
  });
  assert.throws(() => verifyToolCoverage(...copy), /unknown delivery unit S9\.99/u);
});

test('a scenario card owned by another unit is rejected', () => {
  const copy = withMutation(({ executionPlan }) => {
    toolScenario(executionPlan, 'agent-skills/SkillMarketReadToolExecutor').cardRefs = ['S3.22/implementation'];
  });
  assert.throws(() => verifyToolCoverage(...copy), /card S3\.22\/implementation belongs to S3\.22/u);
});

test('a scenario card that does not exist is rejected', () => {
  const copy = withMutation(({ executionPlan }) => {
    toolScenario(executionPlan, 'agent-skills/SkillMarketReadToolExecutor').cardRefs = ['S3.20/missing'];
  });
  assert.throws(() => verifyToolCoverage(...copy), /unknown card S3\.20\/missing/u);
});

test('rows disagreeing with the frozen scenario unit are rejected', () => {
  const copy = withMutation(({ domains }) => {
    domains.tools
      .filter(row => row.id === 'agent-skills/SkillMarketReadToolExecutor')
      .forEach(row => { row.deliveryUnit = 'S3.22'; });
  });
  assert.throws(() => verifyToolCoverage(...copy), /delivery unit S3\.22 disagrees with scenario S3\.20/u);
});

test('a row whose owner disagrees with its id is rejected', () => {
  const copy = withMutation(({ domains }) => {
    const row = domains.tools.find(entry => entry.id === 'agent-skills/SkillMarketReadToolExecutor');
    row.owner = 'chat';
  });
  assert.throws(() => verifyToolCoverage(...copy), /owner chat disagrees with its id/u);
});

test('duplicate rows with conflicting delivery units are rejected', () => {
  const copy = withMutation(({ domains }) => {
    const row = domains.tools.find(entry => entry.id === 'agent-skills/SkillMarketReadToolExecutor');
    domains.tools.push({ ...structuredClone(row), deliveryUnit: 'S3.22' });
  });
  assert.throws(() => verifyToolCoverage(...copy), /conflicting delivery unit S3\.22|duplicate|more than one/u);
});

test('tool ownership inside the known S2 renumbering range is rejected', () => {
  const copy = withMutation(({ domains, executionPlan }) => {
    const itemId = domains.tools.find(row => row.deliveryUnit === 'S2.06').id;
    const scenario = toolScenario(executionPlan, itemId);
    scenario.unit = 'S2.20';
    scenario.cardRefs = ['S2.20/implementation'];
    domains.tools.filter(row => row.id === itemId).forEach(row => { row.deliveryUnit = 'S2.20'; });
  });
  assert.throws(() => verifyToolCoverage(...copy), /historical unit S2\.20/u);
});

test('the CLI passes the plan object, so an S2-window tool claim fails the CLI', () => {
  const dir = mkdtempSync(join(tmpdir(), 's3-tool-coverage-'));
  try {
    mkdirSync(join(dir, 'tools/ci'), { recursive: true });
    copyFileSync(resolve(root, 'tools/ci/s3-tool-coverage.mjs'), join(dir, 'tools/ci/s3-tool-coverage.mjs'));
    for (const name of ['config/baseline/domains.json', 'config/execution-plan.json', 'config/planning/active-plan.json']) {
      mkdirSync(dirname(join(dir, name)), { recursive: true });
      copyFileSync(resolve(root, name), join(dir, name));
    }
    const itemId = load('config/baseline/domains.json').tools.find(row => row.deliveryUnit === 'S2.06').id;
    const plan = JSON.parse(readFileSync(join(dir, 'config/execution-plan.json'), 'utf8'));
    const scenario = toolScenario(plan, itemId);
    scenario.unit = 'S2.20';
    scenario.cardRefs = ['S2.20/implementation'];
    const domains = JSON.parse(readFileSync(join(dir, 'config/baseline/domains.json'), 'utf8'));
    domains.tools.filter(row => row.id === itemId).forEach(row => { row.deliveryUnit = 'S2.20'; });
    writeFileSync(join(dir, 'config/execution-plan.json'), `${JSON.stringify(plan, null, 2)}\n`);
    writeFileSync(join(dir, 'config/baseline/domains.json'), `${JSON.stringify(domains, null, 2)}\n`);
    const result = spawnSync(process.execPath, [join(dir, 'tools/ci/s3-tool-coverage.mjs')], { cwd: dir, encoding: 'utf8' });
    assert.notEqual(result.status, 0, 'unfixed CLI accepted a renumbering-window tool claim');
    assert.match(result.stderr, /renumbering window|historical unit S2\.20/u, result.stderr);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
