import { randomUUID } from 'node:crypto';
import { appendFileSync, existsSync, mkdirSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { isAbsolute, join, resolve } from 'node:path';
import { spawn } from 'node:child_process';
import { pathToFileURL } from 'node:url';
import { bindDisposableReverse, classifyAdbFailure } from '../s1/benchmark-device-lib.mjs';
import { withS328Desktop } from './s3-28-desktop.mjs';

export const S328_TEST = Object.freeze({
  className: 'com.deepstudent.app.workspace.S328ChatSyncDeviceTest',
  methodName: 'desktopSessionContinuesAndReturnsWithAttachments',
});

const OWNER = 's328-device-runner';
const TEST_OWNER = 's328-device';
const APP_ID = 'com.deepstudent.app.s2device';
const TEST_ID = 'com.deepstudent.app.s2device.test';
const TEST_RUNNER = `${TEST_ID}/androidx.test.runner.AndroidJUnitRunner`;
const RESULT_KEYS = new Set(['owner', 'stage', 'status', 'correlationId', 'elapsedMs', 'errorCode']);
const TEST_STAGES = [
  'pairing', 'initial-sync', 'history-readback', 'workspace-open', 'variant-selection',
  'branch-retry', 'original-send', 'local-runtime-sync', 'repeat-sync', 'cleanup',
];
const TEST_PARAMETER_KEYS = [
  'class', 's328Port', 's328SessionId', 's328AttachmentId', 's328AttachmentHash',
  's328MemoryNoteId', 's328MemoryResourceId', 's328MemoryHash',
];
const FAILURE_SOURCE = /\b(S328ChatSyncDeviceTest\.kt):(\d+)\b/u;
const EXIT_CODES = new Set([
  'EMPTY_OUTPUT', 'INVALID_EXPECTED_TEST', 'MALFORMED_STAGE_EVENT', 'SENSITIVE_STAGE_FIELD',
  'INVALID_STAGE_EVENT', 'MISSING_TERMINAL_RESULT', 'TEST_FAILED', 'SKIPPED_TEST',
  'TEST_COUNT_MISMATCH', 'METHOD_MISMATCH', 'STAGE_SEQUENCE_MISMATCH', 'STAGE_FAILED',
  'NONZERO_PROCESS_EXIT', 'DEVICE_REJECTED',
]);
export class S328RunnerError extends Error {
  constructor(code, report = {}) {
    super(`S3.28 device runner rejected result: ${code}`);
    this.name = 'S328RunnerError';
    this.code = EXIT_CODES.has(code) ? code : 'DEVICE_REJECTED';
    this.report = report;
  }
}

function failureLocation(output) {
  const match = output.match(FAILURE_SOURCE);
  return match ? { file: match[1], line: Number(match[2]) } : null;
}

function parseStatusBlocks(output) {
  const blocks = [];
  let current = {};
  for (const line of output.split(/\r?\n/u)) {
    const entry = line.match(/^INSTRUMENTATION_STATUS: ([A-Za-z0-9_]+)=(.*)$/u);
    if (entry) {
      current[entry[1]] = entry[2];
      continue;
    }
    const end = line.match(/^INSTRUMENTATION_STATUS_CODE: (-?\d+)$/u);
    if (end) {
      current.code = Number(end[1]);
      blocks.push(current);
      current = {};
    }
  }
  if (Object.keys(current).length > 0) blocks.push(current);
  return blocks;
}

function parseStageEvents(blocks) {
  const stages = [];
  for (const block of blocks) {
    if (block.s328event === undefined) continue;
    let event;
    try {
      event = JSON.parse(block.s328event);
    } catch {
      throw new S328RunnerError('MALFORMED_STAGE_EVENT');
    }
    if (event == null || typeof event !== 'object' || Array.isArray(event)) {
      throw new S328RunnerError('MALFORMED_STAGE_EVENT');
    }
    if (Object.keys(event).some(key => !RESULT_KEYS.has(key))) {
      throw new S328RunnerError('SENSITIVE_STAGE_FIELD');
    }
    if (event.owner !== TEST_OWNER || !TEST_STAGES.includes(event.stage) ||
        !['started', 'passed', 'failed'].includes(event.status) ||
        !/^s328-[0-9a-f-]{36}$/u.test(event.correlationId ?? '') ||
        !Number.isSafeInteger(event.elapsedMs) || event.elapsedMs < 0 ||
        (event.errorCode !== undefined && !/^[A-Z][A-Z0-9_]{0,63}$/u.test(event.errorCode))) {
      throw new S328RunnerError('INVALID_STAGE_EVENT');
    }
    stages.push({
      owner: event.owner,
      stage: event.stage,
      status: event.status,
      correlationId: event.correlationId,
      elapsedMs: event.elapsedMs,
      ...(event.errorCode === undefined ? {} : { errorCode: event.errorCode }),
    });
  }
  return stages;
}

function validateStageSequence(stages, report) {
  if (stages.some(event => event.status === 'failed')) throw new S328RunnerError('STAGE_FAILED', report);
  if (stages.length !== TEST_STAGES.length * 2) {
    throw new S328RunnerError('STAGE_SEQUENCE_MISMATCH', report);
  }
  const correlations = [];
  for (let index = 0; index < TEST_STAGES.length; index++) {
    const started = stages[index * 2];
    const passed = stages[index * 2 + 1];
    if (started.stage !== TEST_STAGES[index] || passed.stage !== TEST_STAGES[index] ||
        started.status !== 'started' || passed.status !== 'passed' ||
        started.correlationId !== passed.correlationId) {
      throw new S328RunnerError('STAGE_SEQUENCE_MISMATCH', report);
    }
    correlations.push(started.correlationId);
  }
  if (new Set(correlations).size !== correlations.length) {
    throw new S328RunnerError('STAGE_SEQUENCE_MISMATCH', report);
  }
}

function observedTests(blocks) {
  return blocks.filter(block => block.class !== undefined && block.test !== undefined && block.code !== 1)
    .map(block => ({
      className: /^[A-Za-z_$][A-Za-z0-9_$.]*$/u.test(block.class) ? block.class : null,
      methodName: /^[A-Za-z_$][A-Za-z0-9_$]*$/u.test(block.test) ? block.test : null,
      code: block.code,
    }));
}

export function validateInstrumentationOutput(output, expected = S328_TEST) {
  if (typeof output !== 'string' || output.trim().length === 0) throw new S328RunnerError('EMPTY_OUTPUT');
  if (expected?.className !== S328_TEST.className || expected?.methodName !== S328_TEST.methodName) {
    throw new S328RunnerError('INVALID_EXPECTED_TEST');
  }
  const blocks = parseStatusBlocks(output);
  const stages = parseStageEvents(blocks);
  const tests = observedTests(blocks);
  const terminalCode = output.match(/^INSTRUMENTATION_CODE: (-?\d+)\s*$/mu)?.[1];
  const summary = output.match(/(?:^|\n)(OK \(\d+ tests?\)|FAILURES!!!)[ \t]*(?:\n|$)/u)?.[1] ?? null;
  const report = {
    status: 'failed',
    test: { ...S328_TEST },
    observedTest: tests.length === 1 ? tests[0] : null,
    testCount: tests.length,
    skipped: tests.filter(test => test.code === -3 || test.code === -4).length,
    failureLocation: failureLocation(output),
    stages,
  };
  const reject = code => { throw new S328RunnerError(code, report); };
  validateStageSequence(stages, report);

  if (terminalCode !== '-1' || summary == null) reject('MISSING_TERMINAL_RESULT');
  if (/INSTRUMENTATION_FAILED|Process crashed|shortMsg=/u.test(output) ||
      tests.some(test => test.code === -2) || summary === 'FAILURES!!!') reject('TEST_FAILED');
  if (report.skipped > 0 || /(?:^|\n)OK \(0 tests?\)(?:\n|$)/u.test(output)) reject('SKIPPED_TEST');
  if (tests.length !== 1) reject('TEST_COUNT_MISMATCH');
  if (tests[0].className !== S328_TEST.className || tests[0].methodName !== S328_TEST.methodName) reject('METHOD_MISMATCH');
  if (tests[0].code !== 0 || summary !== 'OK (1 test)') reject('TEST_FAILED');
  report.status = 'passed';
  return report;
}

function parseArguments(argv) {
  const options = { physical: false };
  for (let index = 0; index < argv.length; index++) {
    const argument = argv[index];
    if (argument === '--physical') {
      if (options.physical) throw new S328RunnerError('DEVICE_REJECTED');
      options.physical = true;
      continue;
    }
    if (argument !== '--serial' && argument !== '--out') throw new S328RunnerError('DEVICE_REJECTED');
    if (options[argument.slice(2)] !== undefined || argv[index + 1] === undefined) {
      throw new S328RunnerError('DEVICE_REJECTED');
    }
    options[argument.slice(2)] = argv[++index];
  }
  if (!/^[A-Za-z0-9._:-]{1,128}$/u.test(options.serial ?? '') ||
      !isAbsolute(options.out ?? '') || resolve(options.out) !== options.out) {
    throw new S328RunnerError('DEVICE_REJECTED');
  }
  if (!options.physical && !options.serial.startsWith('emulator-')) throw new S328RunnerError('DEVICE_REJECTED');
  if (options.physical && options.serial.startsWith('emulator-')) throw new S328RunnerError('DEVICE_REJECTED');
  return options;
}

function shellText(value) {
  return value.trim();
}

function rejectInstrumentationArgs() {
  throw new S328RunnerError('DEVICE_REJECTED');
}

export function validateInstrumentationArgs(args) {
  if (!Array.isArray(args) || args.length !== 30 ||
      args.slice(0, 5).join('\u0000') !== ['shell', 'am', 'instrument', '-w', '-r'].join('\u0000') ||
      args.at(-1) !== TEST_RUNNER) rejectInstrumentationArgs();
  const entries = [];
  for (let index = 5; index < args.length - 1; index += 3) {
    if (args[index] !== '-e' || typeof args[index + 1] !== 'string' || typeof args[index + 2] !== 'string') {
      rejectInstrumentationArgs();
    }
    entries.push([args[index + 1], args[index + 2]]);
  }
  if (entries.length !== TEST_PARAMETER_KEYS.length ||
      entries.some(([key], index) => key !== TEST_PARAMETER_KEYS[index])) rejectInstrumentationArgs();
  const values = Object.fromEntries(entries);
  if (values.class !== `${S328_TEST.className}#${S328_TEST.methodName}` ||
      !/^[1-9][0-9]{0,4}$/u.test(values.s328Port) || Number(values.s328Port) > 65535 ||
      !/^sess_[A-Za-z0-9_-]{1,120}$/u.test(values.s328SessionId) ||
      !/^[A-Za-z0-9_-]{1,128}$/u.test(values.s328AttachmentId) ||
      !/^[a-f0-9]{64}$/u.test(values.s328AttachmentHash) ||
      !/^[A-Za-z0-9_-]{1,128}$/u.test(values.s328MemoryNoteId) ||
      !/^[A-Za-z0-9_-]{1,128}$/u.test(values.s328MemoryResourceId) ||
      !/^[a-f0-9]{64}$/u.test(values.s328MemoryHash)) rejectInstrumentationArgs();
  return true;
}

function allowlisted(args) {
  if (args.length === 1 && args[0] === 'get-state') return true;
  if (args.length === 2 && args[0] === 'reverse' && args[1] === '--list') return true;
  if (args.length === 4 && args[0] === 'reverse' && args[1] === '--no-rebind' &&
      /^tcp:\d+$/u.test(args[2]) && /^tcp:\d+$/u.test(args[3])) return true;
  if (args.length === 3 && args[0] === 'reverse' && args[1] === '--remove' && /^tcp:\d+$/u.test(args[2])) return true;
  if (args[0] === 'shell' && args[1] === 'getprop' && args.length === 3 && /^ro\./u.test(args[2])) return true;
  if (args.length === 3 && args[0] === 'shell' && args[1] === 'am' && args[2] === 'get-current-user') return true;
  if (args.length === 4 && args[0] === 'shell' && args[1] === 'pm' && args[2] === 'list' && args[3] === 'instrumentation') return true;
  if (args.length === 7 && args[0] === 'shell' && args[1] === 'pm' && args[2] === 'list' &&
      args[3] === 'packages' && args[4] === '--user' && args[5] === '0') {
    return args[6] === APP_ID || args[6] === TEST_ID;
  }
  if (args.length === 4 && args[0] === 'shell' && args[1] === 'pm' && args[2] === 'path') {
    return args[3] === APP_ID || args[3] === TEST_ID;
  }
  if (args[0] === 'shell' && args[1] === 'am' && args[2] === 'instrument') {
    validateInstrumentationArgs(args);
    return true;
  }
  return false;
}

async function spawnCommand(command, args, timeoutMs = 30_000) {
  return await new Promise((resolveResult, reject) => {
    const child = spawn(command, args, { stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true });
    const stdout = [];
    const stderr = [];
    let bytes = 0;
    let timedOut = false;
    const timer = setTimeout(() => {
      timedOut = true;
      child.kill('SIGTERM');
    }, timeoutMs);
    const collect = destination => chunk => {
      bytes += chunk.length;
      if (bytes > 4 * 1024 * 1024) {
        child.kill('SIGTERM');
        reject(Object.assign(new Error('output limit'), { code: 'OUTPUT_LIMIT' }));
        return;
      }
      destination.push(chunk);
    };
    child.stdout.on('data', collect(stdout));
    child.stderr.on('data', collect(stderr));
    child.once('error', error => {
      clearTimeout(timer);
      reject(Object.assign(new Error('spawn failed'), { code: error.code ?? 'SPAWN_FAILED' }));
    });
    child.once('close', (status, signal) => {
      clearTimeout(timer);
      if (timedOut) {
        reject(Object.assign(new Error('command timed out'), { code: 'TIMEOUT' }));
        return;
      }
      resolveResult({
        status,
        signal,
        stdout: Buffer.concat(stdout).toString('utf8'),
        stderr: Buffer.concat(stderr).toString('utf8'),
      });
    });
  });
}

async function adbCall(adbPath, serial, args, { timeoutMs } = {}) {
  if (!allowlisted(args)) throw new S328RunnerError('DEVICE_REJECTED');
  let result;
  try {
    result = await spawnCommand(adbPath, ['-s', serial, ...args], timeoutMs);
  } catch (error) {
    error.status = error.status ?? null;
    error.s127ChildFailure = classifyAdbFailure(error);
    throw error;
  }
  if (result.status !== 0) {
    const failure = Object.assign(new Error('adb command failed'), {
      status: result.status,
      signal: result.signal,
      stderr: result.stderr,
    });
    failure.s127ChildFailure = classifyAdbFailure(failure, { reverse: args[0] === 'reverse' });
    throw failure;
  }
  return result;
}

function requireIdentity(condition) {
  if (!condition) throw new S328RunnerError('DEVICE_REJECTED');
}

async function verifyDevice(adbPath, serial, physical) {
  const state = await adbCall(adbPath, serial, ['get-state']);
  requireIdentity(shellText(state.stdout) === 'device');
  const [qemu, sdk, abi, currentUser, appPath, testPath, appUser, testUser, instrumentations] = await Promise.all([
    adbCall(adbPath, serial, ['shell', 'getprop', 'ro.kernel.qemu']),
    adbCall(adbPath, serial, ['shell', 'getprop', 'ro.build.version.sdk']),
    adbCall(adbPath, serial, ['shell', 'getprop', 'ro.product.cpu.abi']),
    adbCall(adbPath, serial, ['shell', 'am', 'get-current-user']),
    adbCall(adbPath, serial, ['shell', 'pm', 'path', APP_ID]),
    adbCall(adbPath, serial, ['shell', 'pm', 'path', TEST_ID]),
    adbCall(adbPath, serial, ['shell', 'pm', 'list', 'packages', '--user', '0', APP_ID]),
    adbCall(adbPath, serial, ['shell', 'pm', 'list', 'packages', '--user', '0', TEST_ID]),
    adbCall(adbPath, serial, ['shell', 'pm', 'list', 'instrumentation']),
  ]);
  const qemuValue = shellText(qemu.stdout);
  const qemuValid = physical ? qemuValue === '' || qemuValue === '0' : qemuValue === '1';
  const expectedAbi = physical ? 'arm64-v8a' : 'x86_64';
  requireIdentity(qemuValid && shellText(sdk.stdout) === '36' &&
    shellText(abi.stdout) === expectedAbi && shellText(currentUser.stdout) === '0');
  requireIdentity(/^package:\S+/mu.test(appPath.stdout) && /^package:\S+/mu.test(testPath.stdout));
  requireIdentity(shellText(appUser.stdout).split(/\s+/u).includes(`package:${APP_ID}`));
  requireIdentity(shellText(testUser.stdout).split(/\s+/u).includes(`package:${TEST_ID}`));
  const instrumentation = shellText(instrumentations.stdout).split(/\r?\n/u).map(line => line.trim());
  requireIdentity(instrumentation.includes(`instrumentation:${TEST_RUNNER} (target=${APP_ID})`));
  return { mode: physical ? 'physical-arm64' : 'emulator-x86_64', sdk: 36, user: 0, appId: APP_ID, testId: TEST_ID };
}

function safeEventFile(out) {
  return join(out, 'stages.ndjson');
}

function createRecorder(out, startedAt) {
  const write = event => appendFileSync(safeEventFile(out), `${JSON.stringify(event)}\n`, 'utf8');
  return {
    write,
    async stage(stage, action) {
      const correlationId = `s328-${cryptoRandomId()}`;
      const start = performance.now();
      write({ owner: OWNER, stage, status: 'started', correlationId, elapsedMs: 0 });
      try {
        const value = await action();
        write({ owner: OWNER, stage, status: 'passed', correlationId, elapsedMs: Math.round(performance.now() - start) });
        return value;
      } catch (failure) {
        const errorCode = /^[A-Z][A-Z0-9_]{0,63}$/u.test(failure?.code ?? '') ? failure.code : 'RUNNER_FAILED';
        write({ owner: OWNER, stage, status: 'failed', correlationId,
          elapsedMs: Math.round(performance.now() - start), errorCode });
        throw failure;
      }
    },
    elapsedMs: () => Math.round(performance.now() - startedAt),
  };
}

function cryptoRandomId() {
  return randomUUID();
}

function reverseEntries(output) {
  return output.split(/\r?\n/u).map(line => line.trim()).filter(Boolean)
    .map(line => line.split(/\s+/u).slice(-2).join(' ')).sort();
}

function safeParameter(value, expression) {
  return typeof value === 'string' && expression.test(value);
}

function requiredDesktopParameters(value, devicePort) {
  if (!Number.isInteger(devicePort) || devicePort < 1 || devicePort > 65535 ||
      !safeParameter(value.sessionId, /^sess_[A-Za-z0-9_-]{1,120}$/u) ||
      !safeParameter(value.attachmentId, /^[A-Za-z0-9_-]{1,128}$/u) ||
      !safeParameter(value.memoryNoteId, /^[A-Za-z0-9_-]{1,128}$/u) ||
      !safeParameter(value.memoryResourceId, /^[A-Za-z0-9_-]{1,128}$/u) ||
      !safeParameter(value.attachmentHash, /^[a-f0-9]{64}$/u) ||
      !safeParameter(value.memoryHash, /^[a-f0-9]{64}$/u)) {
    throw new S328RunnerError('DEVICE_REJECTED');
  }
  return [
    '-e', 's328Port', String(devicePort),
    '-e', 's328SessionId', value.sessionId,
    '-e', 's328AttachmentId', value.attachmentId,
    '-e', 's328AttachmentHash', value.attachmentHash,
    '-e', 's328MemoryNoteId', value.memoryNoteId,
    '-e', 's328MemoryResourceId', value.memoryResourceId,
    '-e', 's328MemoryHash', value.memoryHash,
  ];
}

export function buildInstrumentationArgs(parameters) {
  const args = [
    'shell', 'am', 'instrument', '-w', '-r', '-e', 'class', `${S328_TEST.className}#${S328_TEST.methodName}`,
    ...parameters, TEST_RUNNER,
  ];
  validateInstrumentationArgs(args);
  return args;
}

function diagnostic(report, errorCode, stage) {
  const failedStage = report?.stages?.findLast(event => event.status === 'failed')?.stage ?? stage ?? 'instrumentation';
  return {
    className: S328_TEST.className,
    methodName: S328_TEST.methodName,
    file: report?.failureLocation?.file ?? null,
    line: report?.failureLocation?.line ?? null,
    stage: failedStage,
    errorCode,
  };
}

function d28FailureStage(error) {
  const candidate = error?.message?.match(/^S3\.28 ([a-z-]+) failed/u)?.[1];
  return ['temporary-root', 'webdav-start', 'open-desktop', 'seed-desktop', 'android-continuation',
    'desktop-readback', 'cleanup'].includes(candidate) ? candidate : null;
}

async function runS328Device(argv = process.argv.slice(2)) {
  const options = parseArguments(argv);
  const out = options.out;
  if (existsSync(out)) throw new S328RunnerError('DEVICE_REJECTED');
  mkdirSync(out);
  const start = performance.now();
  const recorder = createRecorder(out, start);
  const adbHome = process.env.ANDROID_HOME ?? join(homedir(), 'Android', 'Sdk');
  const adbPath = resolve(adbHome, 'platform-tools', 'adb');
  let device;
  let desktopResult;
  let instrumentationReport;
  let instrumentationError;
  let reverseBinding;
  let reverseBefore = [];
  let reverseRestored = false;
  let finalResult;
  let failureCode = null;
  let failureStage = 'host-validation';

  try {
    await recorder.stage('host-validation', async () => {
      requireIdentity(process.versions.node.split('.')[0] === '24' && existsSync(adbPath));
      device = await verifyDevice(adbPath, options.serial, options.physical);
    });
    failureStage = 'desktop-fixture';
    desktopResult = await recorder.stage('desktop-fixture', () => withS328Desktop(async input => {
      failureStage = 'adb-reverse';
      await recorder.stage('reverse-snapshot', async () => {
        const listed = await adbCall(adbPath, options.serial, ['reverse', '--list']);
        reverseBefore = reverseEntries(listed.stdout);
      });
      try {
        reverseBinding = await recorder.stage('adb-reverse', () => bindDisposableReverse(
          args => adbCall(adbPath, options.serial, args).then(result => result.stdout), input.port,
        ));
        const parameters = requiredDesktopParameters(input, reverseBinding.devicePort);
        failureStage = 'instrumentation';
        const instrumentationArgs = buildInstrumentationArgs(parameters);
        if (!allowlisted(instrumentationArgs)) throw new S328RunnerError('DEVICE_REJECTED');
        let run;
        try {
          run = await spawnCommand(adbPath, ['-s', options.serial, ...instrumentationArgs], 360_000);
        } catch {
          throw new S328RunnerError('NONZERO_PROCESS_EXIT');
        }
        try {
          instrumentationReport = validateInstrumentationOutput(run.stdout + run.stderr, S328_TEST);
          if (run.status !== 0) throw new S328RunnerError('NONZERO_PROCESS_EXIT', instrumentationReport);
        } catch (failure) {
          instrumentationError = failure;
          for (const event of failure.report?.stages ?? []) recorder.write(event);
          throw failure;
        }
        for (const event of instrumentationReport.stages) recorder.write(event);
        if (instrumentationReport.testCount !== 1 || instrumentationReport.skipped !== 0) {
          throw new S328RunnerError('TEST_COUNT_MISMATCH', instrumentationReport);
        }
      } finally {
        if (reverseBinding != null) {
          failureStage = 'reverse-cleanup';
          await recorder.stage('reverse-cleanup', async () => {
            await adbCall(adbPath, options.serial, ['reverse', '--remove', reverseBinding.tunnel]);
            const listed = await adbCall(adbPath, options.serial, ['reverse', '--list']);
            const after = reverseEntries(listed.stdout);
            reverseRestored = JSON.stringify(after) === JSON.stringify(reverseBefore);
            requireIdentity(reverseRestored);
          });
          reverseBinding = undefined;
        }
      }
    }));
    failureStage = 'desktop-readback';
    await recorder.stage('desktop-readback', async () => {
      requireIdentity(desktopResult?.stage === 'desktop-readback-verified' && instrumentationReport?.status === 'passed');
    });
    failureStage = 'result-write';
    finalResult = {
      unit: 'S3.28',
      status: 'passed',
      target: device,
      test: { ...S328_TEST },
      instrumentation: instrumentationReport,
      desktopReadback: desktopResult,
      adbReverseRestored: reverseRestored,
      elapsedMs: recorder.elapsedMs(),
    };
  } catch (failure) {
    failureStage = d28FailureStage(failure) ?? failureStage;
    const errorCode = failure instanceof S328RunnerError ? failure.code : instrumentationError?.code ??
      (failure?.s127ChildFailure === 'address-in-use' ? 'ADB_REVERSE_ADDRESS_IN_USE' :
        failure?.s127ChildFailure === 'device-unavailable' ? 'DEVICE_UNAVAILABLE' : 'RUNNER_FAILED');
    failureCode = /^[A-Z][A-Z0-9_]{0,63}$/u.test(errorCode) ? errorCode : 'RUNNER_FAILED';
    const report = failure instanceof S328RunnerError ? failure.report : instrumentationError?.report;
    finalResult = {
      unit: 'S3.28',
      status: 'failed',
      target: device ?? { mode: options.physical ? 'physical-arm64' : 'emulator-x86_64', user: 0 },
      test: { ...S328_TEST },
      instrumentation: report ?? instrumentationReport ?? null,
      desktopReadback: desktopResult ?? null,
      adbReverseRestored: reverseRestored,
      diagnostic: diagnostic(report, failureCode, failureStage),
      elapsedMs: recorder.elapsedMs(),
    };
  } finally {
    if (reverseBinding != null) {
      const correlationId = `s328-${cryptoRandomId()}`;
      try {
        await adbCall(adbPath, options.serial, ['reverse', '--remove', reverseBinding.tunnel]);
        const listed = await adbCall(adbPath, options.serial, ['reverse', '--list']);
        reverseRestored = JSON.stringify(reverseEntries(listed.stdout)) === JSON.stringify(reverseBefore);
        recorder.write({ owner: OWNER, stage: 'reverse-cleanup', status: reverseRestored ? 'passed' : 'failed',
          correlationId, elapsedMs: 0, ...(reverseRestored ? {} : { errorCode: 'REVERSE_NOT_RESTORED' }) });
      } catch {
        reverseRestored = false;
        recorder.write({ owner: OWNER, stage: 'reverse-cleanup', status: 'failed', correlationId,
          elapsedMs: 0, errorCode: 'REVERSE_NOT_RESTORED' });
      }
    }
    if (finalResult != null) {
      finalResult.adbReverseRestored = reverseRestored;
      finalResult.elapsedMs = recorder.elapsedMs();
      if (!reverseRestored && finalResult.status === 'passed') {
        finalResult.status = 'failed';
        finalResult.diagnostic = diagnostic(instrumentationReport, 'REVERSE_NOT_RESTORED', 'reverse-cleanup');
        failureCode = 'REVERSE_NOT_RESTORED';
      }
      writeFileSync(join(out, 'result.json'), `${JSON.stringify(finalResult, null, 2)}\n`, 'utf8');
    }
  }

  process.stdout.write(`${JSON.stringify({ status: finalResult?.status, errorCode: failureCode, result: join(out, 'result.json') })}\n`);
  if (finalResult?.status !== 'passed') process.exitCode = 1;
}

const invokedPath = process.argv[1] ? pathToFileURL(resolve(process.argv[1])).href : null;
if (invokedPath === import.meta.url) {
  runS328Device().catch(() => {
    process.stderr.write('S3.28 device runner failed before result creation\n');
    process.exitCode = 1;
  });
}
