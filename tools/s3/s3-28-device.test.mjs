import assert from 'node:assert/strict';
import test from 'node:test';
import {
  buildInstrumentationArgs,
  validateInstrumentationArgs,
  validateInstrumentationOutput,
} from './s3-28-device.mjs';

const expected = {
  className: 'com.deepstudent.app.workspace.S328ChatSyncDeviceTest',
  methodName: 'desktopSessionContinuesAndReturnsWithAttachments',
};
const PARAMETER_TRIPLETS = [
  '-e', 's328Port', '49152',
  '-e', 's328SessionId', 'sess_s328_desktop',
  '-e', 's328AttachmentId', 'att_s328_desktop',
  '-e', 's328AttachmentHash', 'a'.repeat(64),
  '-e', 's328MemoryNoteId', 'note_s328_memory',
  '-e', 's328MemoryResourceId', 'resource_s328_memory',
  '-e', 's328MemoryHash', 'b'.repeat(64),
];
const secret = 'private-fixture-secret';
const STAGES = [
  'pairing', 'initial-sync', 'history-readback', 'workspace-open', 'variant-selection',
  'branch-retry', 'original-send', 'local-runtime-sync', 'repeat-sync', 'cleanup',
];
const stageEvents = STAGES.flatMap((stage, index) => {
  const correlationId = `s328-${String(index + 1).padStart(8, '0')}-1234-1234-1234-123456789abc`;
  return [
    { owner: 's328-device', stage, status: 'started', correlationId, elapsedMs: 0 },
    { owner: 's328-device', stage, status: 'passed', correlationId, elapsedMs: index + 17 },
  ];
});
const stageEvent = stageEvents[3];

function output({
  className = expected.className,
  methodName = expected.methodName,
  statusCode = 0,
  terminal = true,
  summary = 'OK (1 test)',
  event,
  events = stageEvents,
  stack = '',
} = {}) {
  const selectedEvents = event === undefined ? events : event == null ? [] : [event];
  return [
    `INSTRUMENTATION_STATUS: class=${className}`,
    `INSTRUMENTATION_STATUS: test=${methodName}`,
    'INSTRUMENTATION_STATUS_CODE: 1',
    ...selectedEvents.flatMap(value => [
      `INSTRUMENTATION_STATUS: s328event=${JSON.stringify(value)}`,
      'INSTRUMENTATION_STATUS_CODE: 0',
    ]),
    `INSTRUMENTATION_STATUS: class=${className}`,
    `INSTRUMENTATION_STATUS: test=${methodName}`,
    ...(stack ? [`INSTRUMENTATION_STATUS: stack=${stack}`] : []),
    `INSTRUMENTATION_STATUS_CODE: ${statusCode}`,
    `INSTRUMENTATION_RESULT: stream=\n\n${summary}\n`,
    ...(terminal ? ['INSTRUMENTATION_CODE: -1'] : []),
  ].join('\n');
}

function assertRejected(value, code) {
  assert.throws(() => validateInstrumentationOutput(value, expected), error => {
    assert.equal(error.code, code);
    assert.equal(error.message.includes(secret), false);
    return true;
  });
}

test('accepts the real eight -e triplets and validates their corresponding values', () => {
  const args = buildInstrumentationArgs(PARAMETER_TRIPLETS);
  assert.equal(args.length, 30);
  assert.deepEqual(args.slice(0, 5), ['shell', 'am', 'instrument', '-w', '-r']);
  assert.equal(args.at(-1), 'com.deepstudent.app.s2device.test/androidx.test.runner.AndroidJUnitRunner');
  for (let index = 5; index < args.length - 1; index += 3) {
    assert.equal(args[index], '-e');
  }
  assert.equal(args[7], expected.className + '#' + expected.methodName);
  assert.equal(args[10], '49152');
  assert.equal(args[13], 'sess_s328_desktop');
  assert.equal(validateInstrumentationArgs(args), true);
});

test('rejects malformed -e triplets, duplicate or unknown keys, wrong method, and invalid values', () => {
  const malformed = buildInstrumentationArgs(PARAMETER_TRIPLETS);
  malformed[11] = 's328SessionId';
  assert.throws(() => validateInstrumentationArgs(malformed), /DEVICE_REJECTED/u);

  const duplicate = buildInstrumentationArgs(PARAMETER_TRIPLETS);
  duplicate[12] = 's328Port';
  assert.throws(() => validateInstrumentationArgs(duplicate), /DEVICE_REJECTED/u);

  const unknown = buildInstrumentationArgs(PARAMETER_TRIPLETS);
  unknown[12] = 'unexpected';
  assert.throws(() => validateInstrumentationArgs(unknown), /DEVICE_REJECTED/u);

  const wrongMethod = buildInstrumentationArgs(PARAMETER_TRIPLETS);
  wrongMethod[7] = 'com.deepstudent.app.workspace.OtherTest#other';
  assert.throws(() => validateInstrumentationArgs(wrongMethod), /DEVICE_REJECTED/u);

  const invalidValue = buildInstrumentationArgs(PARAMETER_TRIPLETS);
  invalidValue[10] = '0';
  assert.throws(() => validateInstrumentationArgs(invalidValue), /DEVICE_REJECTED/u);
});

test('accepts exactly the requested completed method and emits only stage fields', () => {
  const report = validateInstrumentationOutput(output(), expected);
  assert.deepEqual(report.test, expected);
  assert.equal(report.status, 'passed');
  assert.equal(report.skipped, 0);
  assert.deepEqual(report.stages, stageEvents);
  assert.equal(JSON.stringify(report).includes(secret), false);
});

test('rejects empty output and a runner without a terminal result', () => {
  assertRejected('', 'EMPTY_OUTPUT');
  assertRejected(output({ terminal: false }), 'MISSING_TERMINAL_RESULT');
});

test('rejects an unexpected JUnit method even when the runner reports success', () => {
  assertRejected(output({ methodName: 'someOtherMethod' }), 'METHOD_MISMATCH');
});

test('rejects missing, duplicate, or failed stages even when JUnit reports success', () => {
  assertRejected(output({ events: stageEvents.slice(0, -1) }), 'STAGE_SEQUENCE_MISMATCH');
  assertRejected(output({ events: [...stageEvents.slice(0, 4), stageEvents[0], ...stageEvents.slice(4)] }), 'STAGE_SEQUENCE_MISMATCH');
  const repeatedCorrelation = stageEvents.map((event, index) => index === 2 ? { ...event, correlationId: stageEvents[0].correlationId } : event);
  assertRejected(output({ events: repeatedCorrelation }), 'STAGE_SEQUENCE_MISMATCH');
  const failed = stageEvents.map((event, index) => index === 3 ? { ...event, status: 'failed', errorCode: 'SYNC_FAILED' } : event);
  assert.throws(() => validateInstrumentationOutput(output({ events: failed }), expected), error => {
    assert.equal(error.code, 'STAGE_FAILED');
    assert.equal(error.report.stages[3].stage, 'initial-sync');
    assert.equal(error.report.stages[3].errorCode, 'SYNC_FAILED');
    return true;
  });
});

test('rejects a skipped JUnit method', () => {
  assertRejected(output({ statusCode: -3, summary: 'OK (0 tests)' }), 'SKIPPED_TEST');
});

test('rejects a failed method and keeps only the source location from its stack', () => {
  assert.throws(() => validateInstrumentationOutput(
    output({ statusCode: -2, summary: 'FAILURES!!!', stack: `java.lang.AssertionError: ${secret}\n at com.deepstudent.app.workspace.S328ChatSyncDeviceTest.test(S328ChatSyncDeviceTest.kt:287)` }),
    expected,
  ), error => {
    assert.equal(error.code, 'TEST_FAILED');
    assert.deepEqual(error.report.failureLocation, { file: 'S328ChatSyncDeviceTest.kt', line: 287 });
    assert.equal(JSON.stringify(error.report).includes(secret), false);
    assert.equal(error.message.includes(secret), false);
    return true;
  });
});

test('rejects unexpected stage-event fields that could disclose credentials or request data', () => {
  assertRejected(output({ event: { ...stageEvent, password: secret } }), 'SENSITIVE_STAGE_FIELD');
});

test('redacts raw exception text from instrumentation output diagnostics', () => {
  assert.throws(() => validateInstrumentationOutput(
    output({ statusCode: -2, summary: 'FAILURES!!!', stack: `failure=${secret}` }),
    expected,
  ), error => {
    assert.equal(error.code, 'TEST_FAILED');
    assert.equal(JSON.stringify(error.report).includes(secret), false);
    return true;
  });
});
