import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { test } from 'node:test';
import { root } from './modules.mjs';
const read = path => readFileSync(resolve(root, path), 'utf8');

const requiredJobs = ['contracts', 'static', 'unit', 'device'];

function runRequired(results) {
  const ci = read('.github/workflows/android.yml');
  const match = ci.match(/^[ \t]*node <<'NODE'\r?\n([\s\S]*?)\r?\n[ \t]*NODE[ \t]*$/mu);
  assert.ok(match, 'required job must execute its aggregation script');
  return spawnSync(process.execPath, ['-e', match[1]], {
    encoding: 'utf8',
    env: { ...process.env, RESULTS: JSON.stringify(results) },
  });
}

test('normal CI requires contracts, static, unit and device jobs on protected branch workflows', () => {
  const ci = read('.github/workflows/android.yml');
  assert.match(ci, /push:[\s\S]*?branches: \[main, 'release\/\*\*'\]/u);
  assert.match(ci, /pull_request:[\s\S]*?branches: \[main, 'release\/\*\*'\]/u);
  assert.match(ci, /workflow_call:/u);
  assert.doesNotMatch(ci, /pull_request_target|continue-on-error: true/u);
  for (const job of [...requiredJobs, 'required']) assert.match(ci, new RegExp(`^  ${job}:`, 'mu'));
  assert.match(ci, /api: \[26, 36\]/u);
  assert.match(ci, /needs: \[contracts, static, unit, device\]/u);
  assert.match(ci, /if: always\(\)/u);
  const device = read('tools/ci/device-tests.sh');
  for (const module of ['storage', 'network', 'security']) assert.ok(device.includes(`:platform:${module}:connectedDebugAndroidTest`));
  assert.match(device, /check-device-results.mjs/u);
});

test('required aggregation accepts only all four successful results', () => {
  const success = Object.fromEntries(requiredJobs.map(job => [job, { result: 'success' }]));
  assert.equal(runRequired(success).status, 0);

  for (const job of requiredJobs) {
    for (const result of ['skipped', 'cancelled', 'failure']) {
      const results = { ...success, [job]: { result } };
      assert.notEqual(runRequired(results).status, 0, `${job}=${result} must fail required checks`);
    }
    const results = { ...success };
    delete results[job];
    assert.notEqual(runRequired(results).status, 0, `${job} missing must fail required checks`);
  }
});

test('Android setup overrides the obsolete tools package default', () => {
  const environment = read('.github/actions/android-environment/action.yml');
  const setup = environment.split(/^    - /mu).find(step => step.startsWith('uses: android-actions/setup-android@'));
  assert.ok(setup, 'expected the shared Android SDK setup step');
  assert.match(setup, /^        packages: platform-tools$/mu);
});

test('CI uses public build inputs and never checks out private desktop repositories', () => {
  const ci = read('.github/workflows/android.yml');
  const environment = read('.github/actions/android-environment/action.yml');
  const release = read('.github/workflows/android-release.yml');
  for (const source of [ci, environment, release]) {
    assert.doesNotMatch(source, /FROZEN_DESKTOP_TOKEN|helixnow\/dstu-node|frozen-desktop-token/u);
    assert.doesNotMatch(source, /pull_request_target/u);
  }
  assert.doesNotMatch(environment, /actions\/checkout|repository: AAswordman\/Operit|playwright|chromium|npm ci/u);
  assert.match(environment, /node-version: ['"]?24/u);
  assert.match(environment, /cache-read-only: \$\{\{ github\.event_name == 'pull_request' \}\}/u);
  assert.match(environment, /node tools\/s1\/content-fetch\.mjs/u);
  assert.match(ci, /persist-credentials: false/u);
  assert.match(ci, /permissions:\n  contents: read/u);
  assert.match(ci, /node --test tools\/s1\/design\.test\.mjs tools\/s1\/content-assets\.test\.mjs/u);
  assert.doesNotMatch(ci, /node --test[^\n]*progress\.test\.mjs/u);
  assert.match(ci, /\.\/gradlew -p build-logic check/u);
  assert.match(ci, /\.\/gradlew coverageReport verifyCoverage/u);
  assert.match(ci, /:app:assembleDebug :app:assembleDebugAndroidTest/u);
  assert.match(ci, /node tools\/s1\/verify-apk\.mjs app\/build\/outputs\/apk\/debug\/app-debug\.apk/u);
  assert.match(ci, /native: \$\{\{ matrix\.group == 'android' && 'true' \|\| 'false' \}\}/u);
  assert.match(ci, /upload-artifact@v4/u);
  assert.match(ci, /timeout-minutes:/u);

  const pkg = JSON.parse(read('package.json'));
  assert.match(pkg.scripts['verify:repository'], /node tools\/s1\/public-inputs\.mjs/u);
  assert.match(pkg.scripts['verify:repository'], /node tools\/s1\/frozen-inputs\.mjs/u);
  assert.match(pkg.scripts['test:repository'], /tools\/s1\/public-inputs\.test\.mjs/u);
  assert.match(pkg.scripts['test:repository'], /tools\/s1\/progress\.test\.mjs/u);
  assert.doesNotMatch(pkg.scripts['test:repository'], /tools\/s3\/\*\.test\.mjs/u);
  assert.equal(
    pkg.scripts['verify:desktop-inputs'],
    'node tools/s1/desktop-inputs.mjs && node tools/s1/design-verify.mjs && node --test tools/s1/design-desktop.test.mjs && node --test tools/s3/s3-28-desktop.test.mjs tools/s3/s3-28-device.test.mjs',
  );
});

test('release depends on CI, requires protected signing and keeps publication as a draft', () => {
  const release = read('.github/workflows/android-release.yml');
  assert.match(release, /needs: \[validate, checks\]/u);
  assert.match(release, /environment: android-release/u);
  assert.match(release, /assembleRelease :app:bundleRelease/u);
  assert.match(release, /apksigner.*verify/u);
  assert.match(release, /--verify-tag --draft/u);
  assert.match(release, /trap 'rm -f "\$DSTU_RELEASE_KEYSTORE"' EXIT/u);
  assert.match(release, /if-no-files-found: error/u);
  assert.match(release, /ANDROID_KEYSTORE_BASE64/u);
});

test('format ratchet is an immutable pre-change commit, not the branch currently being tested', () => {
  assert.match(read('config/quality/format-baseline.txt').trim(), /^[0-9a-f]{40}$/u);
  assert.match(read('build.gradle.kts'), /config\/quality\/format-baseline.txt/u);
  assert.doesNotMatch(read('build.gradle.kts'), /ratchetFrom\("(?:HEAD|origin\/main)"\)/u);
});
