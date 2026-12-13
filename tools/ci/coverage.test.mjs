import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { resolve } from 'node:path';
import { test } from 'node:test';
import { root, unitTestTasks } from './modules.mjs';
import { validateCoverageScope } from './coverage.mjs';

const baselineFloors = {
  ':features:chat:api': '198/808',
  ':features:editor:api': '13/63',
  ':features:environments:api': '54/163',
  ':features:notes:api': '9/44',
  ':features:notes:backend': '59/162',
  ':features:workspace:api': '65/133',
  ':services:engine:api': '45/111',
  ':services:execution:api': '53/106',
  ':services:providers:api': '213/655',
  ':services:resources:api': '137/320',
  ':services:runtime:api': '64/215',
};

function testModules() {
  return unitTestTasks('jvm', root).map(task => task.slice(0, -':test'.length));
}

function coverageProperties({ scope = testModules(), minimum = '0.60', baselines = baselineFloors } = {}) {
  return [
    `scope=${scope.join(',')}`,
    `minimum=${minimum}`,
    ...Object.entries(baselines).map(([module, value]) =>
      `baseline.${module.slice(1).replaceAll(':', '.')}=${value}`),
    '',
  ].join('\n');
}

function configFile(t, options) {
  const directory = mkdtempSync(resolve(tmpdir(), 'dstu-coverage-'));
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  const path = resolve(directory, 'coverage.properties');
  writeFileSync(path, coverageProperties(options));
  return path;
}

function rejected(t, options, pattern) {
  const path = configFile(t, options);
  assert.throws(() => validateCoverageScope(root, path), pattern);
}

test('coverage scope exactly matches every JVM unit-test task', () => {
  const summary = validateCoverageScope(root);
  assert.equal(summary.scopeCount, 40);
  assert.equal(summary.jvmTestCount, 40);
  assert.equal(summary.baselineCount, 11);
  assert.equal(summary.defaultThresholdCount, 29);
  for (const module of [':core:common', ':services:backup:backend', ':services:providers:backend']) {
    assert.equal(summary.minimums[module], 0.60);
  }
  assert.equal(summary.minimums[':features:chat:api'], 0.2450);
});

test('scope omitting a JVM module is rejected with location and counts', t => {
  const path = configFile(t, { scope: testModules().slice(1) });
  let error;
  try {
    validateCoverageScope(root, path);
  } catch (caught) {
    error = caught;
  }
  assert.ok(error instanceof Error);
  assert.match(error.message, /missing JVM module/u);
  assert.equal(error.coverageIssue.file, path);
  assert.equal(error.coverageIssue.line, 1);
  assert.equal(error.coverageIssue.scopeCount, 39);
  assert.equal(error.coverageIssue.jvmTestCount, 40);
});

test('scope including an Android or no-test module is rejected', t => {
  rejected(t, { scope: [...testModules(), ':app'] }, /not a JVM unit-test module/u);
  rejected(t, { scope: [...testModules(), ':features:browser:api'] }, /not a JVM unit-test module/u);
});

test('default and original coverage threshold cannot be lowered', t => {
  rejected(t, { minimum: '0.5999' }, /minimum.*0\.60/u);
});

test('a new low-threshold exception on a regular JVM module is rejected', t => {
  rejected(t, {
    baselines: { ...baselineFloors, ':core:common': '59/100' },
  }, /below default minimum/u);
});

test('lowering any locked measurement is rejected', t => {
  for (const [module, value] of Object.entries(baselineFloors)) {
    const [covered, total] = value.split('/').map(Number);
    rejected(t, {
      baselines: { ...baselineFloors, [module]: `${covered - 1}/${total}` },
    }, /below locked floor/u);
  }
});

test('an exception may be raised to the default or higher', t => {
  const baselines = { ...baselineFloors, ':features:chat:api': '60/100' };
  const path = configFile(t, { baselines });
  assert.doesNotThrow(() => validateCoverageScope(root, path));
});

test('missing, extra, duplicate, unknown and empty scope entries are rejected', t => {
  rejected(t, { scope: testModules().slice(0, -1) }, /missing JVM module/u);
  rejected(t, { scope: [...testModules(), ':features:missing:api'] }, /unknown or unregistered module/u);
  rejected(t, { scope: [...testModules(), testModules()[0]] }, /duplicate scope entry/u);
  rejected(t, { scope: ['', ...testModules()] }, /empty scope entry/u);
});

test('missing, extra and invalid baseline values are rejected', t => {
  const missing = Object.fromEntries(Object.entries(baselineFloors).filter(([module]) => module !== ':features:chat:api'));
  rejected(t, { baselines: missing }, /missing locked baseline/u);
  rejected(t, { baselines: { ...baselineFloors, ':features:missing:api': '0.20' } }, /unknown baseline/u);
  rejected(t, { baselines: { ...baselineFloors, ':features:chat:api': '' } }, /invalid numeric value/u);
  rejected(t, { baselines: { ...baselineFloors, ':features:chat:api': 'NaN' } }, /invalid numeric value/u);
  rejected(t, { baselines: { ...baselineFloors, ':features:chat:api': '0/10' } }, /ratio/u);
});

test('minimum must be a valid non-zero ratio', t => {
  rejected(t, { minimum: '' }, /invalid numeric value/u);
  rejected(t, { minimum: '0' }, /ratio/u);
  rejected(t, { minimum: '1.0001' }, /ratio/u);
});

test('duplicate properties and unknown keys are rejected with key location', t => {
  const path = configFile(t);
  writeFileSync(path, `${coverageProperties()}minimum=0.60\n`);
  assert.throws(() => validateCoverageScope(root, path), /coverage\.properties:\d+:minimum: duplicate property/u);
  writeFileSync(path, `${coverageProperties()}unexpected=true\n`);
  assert.throws(() => validateCoverageScope(root, path), /coverage\.properties:\d+:unexpected: unknown property/u);
});
