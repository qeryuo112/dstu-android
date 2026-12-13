import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { verifyModules, unitTestTasks } from './modules.mjs';

const defaultMinimum = { numerator: 60n, denominator: 100n };
const lockedBaselines = new Map([
  [':features:chat:api', 2450n],
  [':features:editor:api', 2063n],
  [':features:environments:api', 3312n],
  [':features:notes:api', 2045n],
  [':features:notes:backend', 3641n],
  [':features:workspace:api', 4887n],
  [':services:engine:api', 4054n],
  [':services:execution:api', 5000n],
  [':services:providers:api', 3251n],
  [':services:resources:api', 4281n],
  [':services:runtime:api', 2976n],
]);

function fail(file, line, key, reason, counts = {}) {
  const error = new Error(`${file}:${line}:${key}: ${reason}`);
  error.coverageIssue = { file, line, key, reason, ...counts };
  throw error;
}

function readProperties(file) {
  const properties = new Map();
  const lines = readFileSync(file, 'utf8').split(/\r?\n/u);
  lines.forEach((source, index) => {
    const line = index + 1;
    const text = source.trim();
    if (!text || text.startsWith('#') || text.startsWith('!')) return;
    const separator = text.indexOf('=');
    if (separator < 1) fail(file, line, text || '<empty>', 'expected key=value');
    const key = text.slice(0, separator).trim();
    const value = text.slice(separator + 1).trim();
    if (!key) fail(file, line, '<empty>', 'property key is empty');
    if (properties.has(key)) fail(file, line, key, 'duplicate property');
    properties.set(key, { value, line });
  });
  return properties;
}

function required(properties, file, key) {
  const entry = properties.get(key);
  if (!entry) fail(file, 0, key, 'required property is missing');
  return entry;
}

function decimalRatio(properties, file, key) {
  const entry = required(properties, file, key);
  const match = /^(\d+)(?:\.(\d+))?$/u.exec(entry.value);
  if (!match) fail(file, entry.line, key, 'invalid numeric value');
  const decimals = match[2] ?? '';
  const ratio = {
    numerator: BigInt(`${match[1]}${decimals}`),
    denominator: 10n ** BigInt(decimals.length),
  };
  if (ratio.numerator <= 0n || ratio.numerator > ratio.denominator) {
    fail(file, entry.line, key, 'expected a ratio in (0,1]');
  }
  return ratio;
}

function compareRatios(left, right) {
  const difference = left.numerator * right.denominator - right.numerator * left.denominator;
  return difference === 0n ? 0 : difference < 0n ? -1 : 1;
}

function baselineRatio(file, entry) {
  const match = /^(\d+)\/(\d+)$/u.exec(entry.value);
  if (!match) fail(file, entry.line, entry.key, 'invalid numeric value; expected covered/total');
  const numerator = BigInt(match[1]);
  const denominator = BigInt(match[2]);
  if (numerator <= 0n || denominator <= 0n || numerator > denominator) {
    fail(file, entry.line, entry.key, 'expected a coverage ratio in (0,1]');
  }
  return { numerator, denominator };
}

function propertyModule(key) {
  const match = /^baseline\.([a-zA-Z0-9_-]+(?:\.[a-zA-Z0-9_-]+)*)$/u.exec(key);
  return match ? `:${match[1].replaceAll('.', ':')}` : null;
}

function ratioFloor(ratio) {
  return ratio.numerator * 10000n / ratio.denominator;
}

export function validateCoverageScope(base, configFile = resolve(base, 'config/quality/coverage.properties')) {
  const properties = readProperties(configFile);
  const file = configFile;
  const baselineEntries = new Map();
  for (const [key, entry] of properties) {
    if (key === 'scope' || key === 'minimum') continue;
    const module = propertyModule(key);
    if (!module) fail(file, entry.line, key, 'unknown property');
    if (baselineEntries.has(module)) fail(file, entry.line, key, `duplicate baseline for ${module}`);
    baselineEntries.set(module, { ...entry, key });
  }

  const minimum = decimalRatio(properties, file, 'minimum');
  if (compareRatios(minimum, defaultMinimum) < 0) {
    const entry = required(properties, file, 'minimum');
    fail(file, entry.line, 'minimum', 'must be at least 0.60');
  }

  const scopeEntry = required(properties, file, 'scope');
  const scope = scopeEntry.value.split(',').map(module => module.trim());
  if (scope.some(module => module === '')) fail(file, scopeEntry.line, 'scope', 'empty scope entry');
  const seen = new Set();
  for (const module of scope) {
    if (seen.has(module)) fail(file, scopeEntry.line, 'scope', `duplicate scope entry ${module}`);
    seen.add(module);
  }

  const registered = new Set(verifyModules(base));
  const jvmModules = unitTestTasks('jvm', base).map(task => task.slice(0, -':test'.length));
  const jvmSet = new Set(jvmModules);
  const scopeCounts = { scopeCount: scope.length, jvmTestCount: jvmModules.length };
  const androidModules = new Set(unitTestTasks('android', base).map(task => task.slice(0, -':testDebugUnitTest'.length)));
  for (const module of scope) {
    if (!registered.has(module)) fail(file, scopeEntry.line, 'scope', `unknown or unregistered module ${module}`, scopeCounts);
    if (!jvmSet.has(module)) {
      const reason = androidModules.has(module) ? 'Android module' : 'module has no JVM unit tests';
      fail(file, scopeEntry.line, 'scope', `${module} is not a JVM unit-test module (${reason})`, scopeCounts);
    }
  }
  const missing = jvmModules.filter(module => !seen.has(module));
  if (missing.length) fail(file, scopeEntry.line, 'scope', `missing JVM module ${missing[0]} (${missing.length} missing)`, scopeCounts);
  if (scope.length !== jvmModules.length) {
    fail(file, scopeEntry.line, 'scope', `expected ${jvmModules.length} JVM modules, got ${scope.length}`, scopeCounts);
  }

  for (const [module, lockedFloor] of lockedBaselines) {
    if (jvmSet.has(module) && !baselineEntries.has(module)) {
      fail(file, 0, `baseline.${module.slice(1).replaceAll(':', '.')}`, `missing locked baseline for ${module}`);
    }
  }

  const minimums = Object.fromEntries(jvmModules.map(module => [module, Number(minimum.numerator) / Number(minimum.denominator)]));
  for (const [module, entry] of baselineEntries) {
    if (!jvmSet.has(module)) fail(file, entry.line, entry.key, `unknown baseline for ${module}`);
    const ratio = baselineRatio(file, entry);
    const scaledFloor = ratioFloor(ratio);
    const lockedFloor = lockedBaselines.get(module);
    if (lockedFloor !== undefined && scaledFloor < lockedFloor) {
      fail(file, entry.line, entry.key, `below locked floor ${Number(lockedFloor) / 10000} for ${module}`);
    }
    if (lockedFloor === undefined && compareRatios(ratio, minimum) < 0) {
      fail(file, entry.line, entry.key, `below default minimum ${Number(minimum.numerator) / Number(minimum.denominator)}`);
    }
    minimums[module] = Number(scaledFloor) / 10000;
  }

  return {
    scopeCount: scope.length,
    jvmTestCount: jvmModules.length,
    baselineCount: baselineEntries.size,
    defaultThresholdCount: jvmModules.length - baselineEntries.size,
    minimum: Number(minimum.numerator) / Number(minimum.denominator),
    minimums,
    modules: [...scope].sort(),
  };
}
