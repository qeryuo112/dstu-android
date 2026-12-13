import { createHash } from 'node:crypto';
import { mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, resolve, sep } from 'node:path';
import { readContentTarEntries } from './content-archive.mjs';
import { readContentPlan } from './content-packages.mjs';

const scripts = ['katex/dist/katex.min.js', 'katex/dist/katex.min.css', 'mermaid/dist/mermaid.min.js'];
const mermaidMap = 'mermaid/dist/mermaid.js.map';
const licenseFile = /^(licen[sc]e|copying|notice)(\.|$)/i;
const katexFont = /^dist\/fonts\/[^/]+$/;
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const isLicense = path => !path.includes('/') && licenseFile.test(path);

function readPackageAssets(packages) {
  const files = new Map();
  const groups = { scripts, fonts: [], licenses: [], sourceMap: [mermaidMap] };
  for (const item of packages) {
    const prefix = `${item.name}/`;
    const required = [...scripts, mermaidMap].filter(path => path.startsWith(prefix)).map(path => path.slice(prefix.length));
    const entries = readContentTarEntries(item, path => isLicense(path) || required.includes(path) ||
      (item.name === 'katex' && katexFont.test(path)));
    const paths = [...entries.keys()].sort();
    if (!paths.some(isLicense)) throw new Error(`Missing license: ${item.name}`);
    for (const path of paths) {
      const source = `${prefix}${path}`;
      files.set(source, entries.get(path));
      if (isLicense(path)) groups.licenses.push(source);
      if (item.name === 'katex' && katexFont.test(path)) groups.fonts.push(source);
    }
  }
  return { files, groups };
}

function verifyGroups(files, groups, expectedGroups) {
  const summary = {};
  for (const [group, paths] of Object.entries(groups)) {
    const hash = createHash('sha256');
    for (const path of paths) {
      const bytes = files.get(path);
      if (!bytes) throw new Error(`Missing locked content source: ${path}`);
      hash.update(`${path}\0${sha256(bytes)}\n`);
    }
    const actual = { count: paths.length, sha256: hash.digest('hex') };
    const expected = expectedGroups[group];
    if (actual.count !== expected.count || actual.sha256 !== expected.sha256) {
      throw new Error(`Content source drift: ${group} expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`);
    }
    summary[group] = actual;
  }
  return summary;
}

function verifyMermaidInventory(bytes, packages, expected) {
  const names = new Set(['katex', 'mermaid']);
  const embedded = new Set();
  for (const source of JSON.parse(bytes).sources) {
    if (source.includes('node_modules/')) {
      const parts = source.split('node_modules/').at(-1).split('/');
      names.add(parts.slice(0, parts[0].startsWith('@') ? 2 : 1).join('/'));
    }
    const match = source.match(/node_modules\/\.pnpm\/([^/]+)\/node_modules\/((?:@[^/]+\/)?[^/]+)\//);
    if (match) {
      const pnpmName = match[1].replace(/_.*/, '');
      embedded.add(`${match[2]}|${pnpmName.slice(pnpmName.lastIndexOf('@') + 1)}`);
    }
  }
  if (JSON.stringify([...names].sort()) !== JSON.stringify(packages.map(item => item.name))) {
    throw new Error('Mermaid source-map package inventory differs from the public manifest');
  }
  if (embedded.size !== expected.count || sha256(`${[...embedded].sort().join('\n')}\n`) !== expected.sha256) {
    throw new Error('Embedded Mermaid component inventory drift');
  }
}

function readEmbeddedLicenses(embeddedLicenses) {
  return embeddedLicenses.map(item => {
    const id = `${item.name}@${item.version}`;
    const bytes = readContentTarEntries(item, path => path === 'LICENSE').get('LICENSE');
    if (!bytes || sha256(bytes) !== item.licenseSha256) throw new Error(`Embedded package license drift: ${id}`);
    return [`licenses/embedded/${id}/LICENSE`, bytes];
  });
}

function verifiedContent() {
  const { packages, embeddedLicenses, lock } = readContentPlan();
  const { files, groups } = readPackageAssets(packages);
  const summary = verifyGroups(files, groups, lock.groups);
  verifyMermaidInventory(files.get(mermaidMap), packages, lock.embeddedComponents);
  return { files, groups, summary, extraLicenses: readEmbeddedLicenses(embeddedLicenses) };
}

export function inspectContentInputs() {
  return verifiedContent().summary;
}

export function copyContentInputs(output) {
  const { files, groups, extraLicenses } = verifiedContent();
  const target = resolve(output, 'content/vendor');
  const copies = [
    ...[...groups.scripts, ...groups.fonts].map(path => [path.replace(/^(katex|mermaid)\/dist\//, ''), files.get(path)]),
    ...groups.licenses.map(path => [`licenses/${path}`, files.get(path)]),
    ...extraLicenses,
  ];
  rmSync(target, { recursive: true, force: true });
  for (const [destination, bytes] of copies) {
    const path = resolve(target, destination);
    if (!path.startsWith(`${target}${sep}`)) throw new Error(`Invalid generated content path: ${destination}`);
    mkdirSync(dirname(path), { recursive: true });
    writeFileSync(path, bytes);
  }
  return copies.length;
}

if (import.meta.main) {
  if (process.argv[2] === '--inspect') console.log(JSON.stringify(inspectContentInputs(), null, 2));
  else if (process.argv[2]) console.log(`Copied ${copyContentInputs(process.argv[2])} verified content assets`);
  else throw Error('Expected output directory');
}
