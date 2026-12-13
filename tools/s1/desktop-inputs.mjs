import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { existsSync, readFileSync, realpathSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { readContentPlan } from './content-packages.mjs';

const root = resolve(import.meta.dirname, '../..');
const readJson = (base, path) => JSON.parse(readFileSync(resolve(base, path), 'utf8'));
const sourceLock = readJson(root, 'config/source-lock.json');
const desktopLock = sourceLock.repositories.find(item => item.id === 'desktop');
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');

function output(command, args, cwd = root) {
  const result = spawnSync(command, args, { cwd, encoding: 'utf8', maxBuffer: 32 * 1024 * 1024 });
  if (result.status !== 0) throw new Error(`${command} ${args.join(' ')} failed: ${result.stderr || result.error}`);
  return result.stdout.trim();
}

function assertRepository(desktop) {
  if (!existsSync(join(desktop, 'package.json'))) throw new Error(`Desktop source checkout missing: ${desktop}`);
  const top = realpathSync(output('git', ['-C', desktop, 'rev-parse', '--show-toplevel']));
  if (top !== realpathSync(desktop)) throw new Error(`Desktop checkout path aliases ${top}`);
  const head = output('git', ['-C', desktop, 'rev-parse', 'HEAD']);
  const tree = output('git', ['-C', desktop, 'rev-parse', 'HEAD^{tree}']);
  const dirty = output('git', ['-C', desktop, 'status', '--porcelain', '--untracked-files=no']);
  if (head !== desktopLock.commit || tree !== desktopLock.tree || dirty) {
    throw new Error(`Frozen desktop checkout drift: ${head} ${tree} trackedChanges=${dirty.length > 0}`);
  }
  return head;
}

function verifyPackageLock(desktop) {
  const lockfile = readFileSync(join(desktop, 'package-lock.json'));
  const frozenHash = desktopLock.anchors.find(item => item.file === 'package-lock.json').sha256;
  if (sha256(lockfile) !== frozenHash) throw new Error('Frozen desktop package-lock.json hash mismatch');
  const packageLock = JSON.parse(lockfile);
  const { packages, embeddedLicenses } = readContentPlan(root);
  for (const item of packages) {
    const locked = packageLock.packages[`node_modules/${item.name}`];
    if (!locked || locked.version !== item.version || locked.resolved !== item.url || locked.integrity !== item.integrity) {
      throw new Error(`Frozen package-lock mismatch: ${item.name}@${item.version}`);
    }
  }
  return { packages: packages.length, embeddedLicenses: embeddedLicenses.length };
}

async function verifyPrivateInputs(desktop) {
  const commit = assertRepository(desktop);
  const brand = readJson(root, 'config/design/brand.baseline.json');
  const provenance = readJson(root, 'config/stages/s1-design-source.json');
  const { iconPaths } = await import('./design-icons.mjs');
  const { verify: verifyDesignDesktop } = await import('./design-verify.mjs');
  const icons = await iconPaths(brand, desktop);
  const publicIcons = readJson(root, 'config/publication/build-inputs/design-icons.json');
  assert.deepEqual(icons, publicIcons, 'Frozen desktop icon paths differ from the public build input');
  for (const item of provenance.adopted) {
    const bytes = readFileSync(join(desktop, item.licenseFile));
    assert.equal(sha256(bytes), item.licenseSha256, `Frozen desktop license changed: ${item.licenseFile}`);
  }
  const pdfLock = readJson(root, 'config/stages/s1-pdf-source.json');
  if (pdfLock.desktopFixture.desktopCommit !== commit) throw new Error('Private PDF fixture commit differs from the frozen desktop version');
  assert.equal(sha256(readFileSync(join(desktop, pdfLock.desktopFixture.path))), pdfLock.desktopFixture.sha256, 'Private PDF fixture changed');
  const fsrsLock = readJson(root, 'config/stages/s1-fsrs-source.json').desktopOracle;
  if (fsrsLock.commit !== commit || fsrsLock.tree !== desktopLock.tree) throw new Error('FSRS oracle version differs from the frozen desktop version');
  for (const item of fsrsLock.files) {
    assert.equal(sha256(readFileSync(join(desktop, item.path))), item.sha256, `Frozen FSRS oracle changed: ${item.path}`);
  }
  const packages = verifyPackageLock(desktop);
  process.env.DSTU_DESKTOP_ROOT = desktop;
  await verifyDesignDesktop(desktop);
  return { commit, icons: icons.length, licenses: provenance.adopted.length, ...packages,
    fsrsOracleFiles: fsrsLock.files.length, pdfFixture: pdfLock.desktopFixture.sha256, designCss: 'verified' };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const desktop = resolve(process.argv[2] || process.env.DSTU_DESKTOP_ROOT || join(root, '../dstu-node'));
  verifyPrivateInputs(desktop).then(summary => console.log(JSON.stringify({ event: 's1.desktop-inputs.verified', ...summary })))
    .catch(error => { console.error(error.stack); process.exitCode = 1; });
}
