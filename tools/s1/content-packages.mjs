import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { join, resolve } from 'node:path';

const androidRoot = resolve(import.meta.dirname, '../..');
const manifestSha256 = 'adec831600ef0e5a0a130b2d7c2fd274f90d4e0172c62be101747540d696ee7d';
export const maxTarballBytes = 32 * 1024 * 1024;

const hash = (algorithm, data, encoding) => createHash(algorithm).update(data).digest(encoding);
const readJson = (root, path) => JSON.parse(readFileSync(join(root, path), 'utf8'));
const packageId = ({ name, version }) => `${name}@${version}`;

function registryTarball(item) {
  const { name, version, integrity } = item;
  if (!/^(?:@[a-z0-9][a-z0-9._-]*\/)?[a-z0-9][a-z0-9._-]*$/.test(name) ||
      !/^\d+\.\d+\.\d+(?:-[a-zA-Z0-9.-]+)?$/.test(version) ||
      !/^sha512-[A-Za-z0-9+/]{85}[AQgw]==$/.test(integrity)) {
    throw new Error(`Invalid locked npm tarball metadata: ${packageId(item)}`);
  }
  return `https://registry.npmjs.org/${name}/-/${name.split('/').at(-1)}-${version}.tgz`;
}

export function readContentPlan(root = androidRoot) {
  const bytes = readFileSync(join(root, 'config/publication/build-inputs/content-packages.json'));
  if (hash('sha256', bytes, 'hex') !== manifestSha256) throw new Error('Public package manifest digest mismatch');
  const manifest = JSON.parse(bytes);
  const lock = readJson(root, 'config/stages/s1-content-sources.json');
  const sourceLock = readJson(root, 'config/source-lock.json');
  const desktop = sourceLock.repositories.find(item => item.id === 'desktop');
  const anchor = desktop?.anchors.find(item => item.file === 'package-lock.json');
  if (manifest.desktopCommit !== desktop?.commit || manifest.desktopCommit !== lock.desktopRevision ||
      manifest.packageLockSha256 !== anchor?.sha256) {
    throw new Error('Public package manifest does not match frozen package-lock provenance');
  }
  const { packages } = manifest;
  for (const item of packages) {
    if (item.url !== registryTarball(item)) throw new Error(`Non-registry content package URL: ${packageId(item)}`);
  }
  for (const expected of lock.packages) {
    const item = packages.find(({ name }) => name === expected.name);
    const source = sourceLock.packages.find(({ id }) => id === expected.name);
    if (!item || !source || item.version !== expected.version || item.integrity !== expected.integrity ||
        source.version !== item.version || source.hash.value !== item.integrity || source.acquisition.url !== item.url) {
      throw new Error(`Content source lock mismatch: ${expected.name}`);
    }
  }
  const embeddedLicenses = lock.embeddedLicenseOverrides.map(item => ({ ...item, url: registryTarball(item) }));
  if (embeddedLicenses.length !== 6 || new Set(embeddedLicenses.map(packageId)).size !== 6 ||
      embeddedLicenses.some(item => !/^[a-f0-9]{64}$/.test(item.licenseSha256) || !packages.some(({ name }) => name === item.name))) {
    throw new Error('Invalid embedded license source lock');
  }
  return { packages, embeddedLicenses, lock };
}

export function contentCachePath(item) {
  const cache = resolve(process.env.npm_config_cache || process.env.NPM_CONFIG_CACHE || join(homedir(), '.npm'));
  const hex = Buffer.from(item.integrity.slice('sha512-'.length), 'base64').toString('hex');
  return join(cache, '_cacache/content-v2/sha512', hex.slice(0, 2), hex.slice(2, 4), hex.slice(4));
}

export function verifyTarballBytes(item, bytes) {
  if (bytes.length > maxTarballBytes || `sha512-${hash('sha512', bytes, 'base64')}` !== item.integrity) {
    throw new Error(`Tarball integrity mismatch: ${packageId(item)}`);
  }
}

export function readCachedTarball(item) {
  let bytes;
  try {
    bytes = readFileSync(contentCachePath(item));
  } catch (error) {
    if (error.code === 'ENOENT') return null;
    throw error;
  }
  verifyTarballBytes(item, bytes);
  return bytes;
}
