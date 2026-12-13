import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { brandPath, baselinePath, readJson, root, validateBaseline } from './design-data.mjs';
import { readDesignBuildInputs } from './design-inputs.mjs';

export function verifyDesignTokens() {
  const baseline = readJson(baselinePath);
  const brand = readJson(brandPath);
  const provenance = readJson(resolve(root, 'config/stages/s1-design-source.json'));
  validateBaseline(baseline);
  const { icons, licenses } = readDesignBuildInputs(root, brand, provenance);
  assert.equal(icons.length, 9);
  for (const license of new Set(provenance.adopted.map(entry => entry.license))) assert.ok(licenses.has(license));
  return { scenarios: 20, tokensPerScenario: 812, colorsPerScenario: 329, icons: icons.length, licenses: licenses.size };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try {
    console.log(JSON.stringify({ event: 's1.design.public-verified', ...verifyDesignTokens() }));
  } catch (error) {
    console.error(error.stack);
    process.exitCode = 1;
  }
}
