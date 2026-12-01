import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

/**
 * Read-only projection of the frozen S0.05 tool inventory onto the frozen
 * 302-unit historical queue. Nothing here is a runtime catalog: the frozen rows
 * carry ownership and source evidence only, never a handler or a grant.
 */
const root = resolve(import.meta.dirname, '../..');
const CATEGORY = 'domains.toolsUnique';
const UNIT = /^S\d+\.\d+$/u;
const CLASS_ID = /^([a-z][a-z0-9-]*)\/([A-Za-z0-9]+)$/u;
const REGISTRATION_ID = /^([a-z][a-z0-9-]*):tool-registration:(\S+):(\d+)$/u;

/** The frozen inventory has two row shapes: an executor class and a registration call site. */
function rowOwner(id) {
  const match = CLASS_ID.exec(id) ?? REGISTRATION_ID.exec(id);
  return match ? match[1] : null;
}

function fail(message) {
  assert.fail(message);
}

function readJson(name) {
  return JSON.parse(readFileSync(resolve(root, name), 'utf8'));
}

/**
 * Units S2.16–S2.31 are ambiguous in the frozen queue: the revision inserted
 * new S2.16–S2.18 and shifted old S2.16–S2.28 to S2.19–S2.31, so a frozen tool
 * owner inside that window cannot be read as one numbered unit. Frozen tool
 * ownership is expected to stay outside it (only historical S2.06 occurs).
 */
function renumberingWindow(activePlan) {
  const revision = activePlan?.revision;
  if (!revision) return null;
  const shift = revision.shift;
  if (!shift) return null;
  const number = id => {
    const match = UNIT.exec(id ?? '');
    return match && match[0].startsWith('S2.') ? Number(match[0].slice(3)) : null;
  };
  const first = Math.min(...revision.inserted.map(entry => number(entry.id)), number(shift.from));
  const last = number(shift.to) + shift.delta;
  return Number.isInteger(first) && Number.isInteger(last) ? { first, last } : null;
}

function groupRows(rows) {
  const grouped = new Map();
  for (const row of rows) {
    const owner = rowOwner(row?.id);
    if (owner === null) fail(`invalid frozen tool row id ${row?.id}`);
    if (row.owner !== owner) fail(`tool ${row.id} owner ${row.owner} disagrees with its id`);
    if (!UNIT.test(row.deliveryUnit ?? '')) fail(`tool ${row.id} has invalid delivery unit ${row.deliveryUnit}`);
    if (!grouped.has(row.id)) grouped.set(row.id, []);
    grouped.get(row.id).push(row);
  }
  return grouped;
}

function scenarioIndex(scenarios) {
  const index = new Map();
  for (const scenario of scenarios) {
    if (scenario?.itemId === undefined) continue;
    if (index.has(scenario.itemId)) fail(`tool ${scenario.itemId} has more than one unique-id scenario`);
    index.set(scenario.itemId, scenario);
  }
  return index;
}

function verifyScenario(scenario, { units, cards, window }, row) {
  const itemId = scenario.itemId;
  if (scenario.id !== `domains.tools:${itemId}`) fail(`scenario ${scenario.id} does not name its frozen tool ${itemId}`);
  if (scenario.testType !== 'tool-contract') fail(`scenario ${itemId} test type ${scenario.testType}`);
  if (!units.has(scenario.unit)) fail(`scenario ${itemId} references unknown delivery unit ${scenario.unit}`);
  if (window && scenario.unit.startsWith('S2.')) {
    const number = Number(scenario.unit.slice(3));
    if (number >= window.first && number <= window.last) {
      fail(`tool ${itemId} claims historical unit ${scenario.unit} inside the S2 renumbering window`);
    }
  }
  if (!Array.isArray(scenario.cardRefs) || scenario.cardRefs.length !== 1) {
    fail(`scenario ${itemId} must name exactly one card`);
  }
  const [cardRef] = scenario.cardRefs;
  const card = cards.get(cardRef);
  if (!card) fail(`scenario ${itemId} references unknown card ${cardRef}`);
  if (card.unit !== scenario.unit) fail(`card ${cardRef} belongs to ${card.unit}`);
  if (!Array.isArray(scenario.evidence) || scenario.evidence.length !== row.entries.length) {
    fail(`scenario ${itemId} evidence count disagrees with its frozen rows`);
  }
  if (scenario.metadata?.sourceCount !== row.entries.length) {
    fail(`scenario ${itemId} sourceCount ${scenario.metadata?.sourceCount} disagrees with ${row.entries.length} rows`);
  }
  return cardRef;
}

export function verifyToolCoverage(domains, executionPlan, activePlan = null) {
  assert.ok(Array.isArray(domains?.tools), 'domains.json has no tool rows');
  assert.ok(Array.isArray(executionPlan?.scenarios), 'execution-plan.json has no scenarios');
  assert.ok(Array.isArray(executionPlan?.cards), 'execution-plan.json has no cards');
  assert.ok(Array.isArray(executionPlan?.units), 'execution-plan.json has no units');
  const scenarios = executionPlan.scenarios.filter(scenario => scenario?.category === CATEGORY);
  const grouped = groupRows(domains.tools);
  const byItem = scenarioIndex(scenarios);
  const units = new Set(executionPlan.units.map(unit => unit.id));
  const cards = new Map(executionPlan.cards.map(card => [card.id, card]));
  const window = renumberingWindow(activePlan);

  for (const itemId of byItem.keys()) {
    if (!grouped.has(itemId)) fail(`orphan scenario ${itemId}: no frozen tool row`);
  }

  const rows = [];
  for (const id of [...grouped.keys()].sort()) {
    const entries = grouped.get(id);
    const first = entries[0];
    for (const entry of entries) {
      if (entry.deliveryUnit !== first.deliveryUnit) {
        fail(`tool ${id} has conflicting delivery unit ${entry.deliveryUnit}`);
      }
    }
    const scenario = byItem.get(id);
    if (!scenario) fail(`tool ${id} without a unique-id scenario`);
    const cardRef = verifyScenario(scenario, { units, cards, window }, { entries });
    if (scenario.unit !== first.deliveryUnit) {
      fail(`tool ${id} delivery unit ${first.deliveryUnit} disagrees with scenario ${scenario.unit}`);
    }
    rows.push({
      id,
      owner: first.owner,
      deliveryUnit: first.deliveryUnit,
      module: first.module,
      cardRef,
      entries: entries.map(entry => ({
        file: entry.evidence?.file ?? null,
        line: entry.evidence?.line ?? null,
        symbol: entry.evidence?.symbol ?? null,
        source: entry.evidence?.source ?? null,
      })),
    });
  }

  const unitRows = new Map();
  for (const row of rows) {
    if (!unitRows.has(row.deliveryUnit)) unitRows.set(row.deliveryUnit, []);
    unitRows.get(row.deliveryUnit).push(row.id);
  }
  return {
    counts: {
      rows: domains.tools.length,
      uniqueIds: rows.length,
      deliveryUnits: unitRows.size,
      scenarios: scenarios.length,
    },
    rows,
    units: [...unitRows.keys()].sort().map(unit => ({
      unit,
      cardRef: rows.find(row => row.deliveryUnit === unit).cardRef,
      tools: unitRows.get(unit),
    })),
  };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const report = verifyToolCoverage(
    readJson('config/baseline/domains.json'),
    readJson('config/execution-plan.json'),
    readJson('config/planning/active-plan.json'),
  );
  console.log(JSON.stringify({ event: 'ci.tool-coverage.verified', ...report }));
}
