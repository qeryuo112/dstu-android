import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { readDesignBuildInputs } from './design-inputs.mjs';

const root = resolve(import.meta.dirname, '../..');
const buildInputs = 'config/publication/build-inputs';
const contentManifestSha256 = 'adec831600ef0e5a0a130b2d7c2fd274f90d4e0172c62be101747540d696ee7d';
const syntheticPdf = Buffer.from('%PDF-1.4\n1 0 obj\n<< /Type /Catalog broken\n%%EOF\n', 'ascii');
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const readJson = (base, path) => JSON.parse(readFileSync(resolve(base, path), 'utf8'));

export function verifyContentManifest(base = root) {
  const manifestPath = resolve(base, buildInputs, 'content-packages.json');
  const bytes = readFileSync(manifestPath);
  if (sha256(bytes) !== contentManifestSha256) throw new Error('Public package manifest digest mismatch');
  const manifest = JSON.parse(bytes.toString('utf8'));
  const sourceLock = readJson(base, 'config/source-lock.json');
  const contentLock = readJson(base, 'config/stages/s1-content-sources.json');
  const desktop = sourceLock.repositories.find(item => item.id === 'desktop');
  const packageLock = desktop?.anchors.find(item => item.file === 'package-lock.json');
  if (manifest.format !== 'dstu-public-content-packages/v1' ||
      manifest.desktopCommit !== desktop?.commit || manifest.desktopCommit !== contentLock.desktopRevision ||
      manifest.packageLockSha256 !== packageLock?.sha256 ||
      manifest.sourceMap !== 'node_modules/mermaid/dist/mermaid.js.map') {
    throw new Error('Public package manifest does not match frozen package-lock provenance');
  }
  if (!Array.isArray(manifest.packages) || manifest.packages.length !== 55) {
    throw new Error(`Expected 55 public content packages, got ${manifest.packages?.length}`);
  }
  const names = manifest.packages.map(item => item.name);
  if (new Set(names).size !== names.length || JSON.stringify(names) !== JSON.stringify([...names].sort())) {
    throw new Error('Public package manifest names are not unique and sorted');
  }
  for (const item of manifest.packages) {
    if (Object.keys(item).sort().join(',') !== 'integrity,name,url,version' ||
        !item.name || !/^\d+\.\d+\.\d+(?:[-+][\w.-]+)?$/.test(item.version) ||
        !/^sha512-(?:[A-Za-z0-9+/]{86}==|[A-Za-z0-9+/]{87}=)$/.test(item.integrity)) {
      throw new Error(`Invalid public package metadata: ${item.name ?? 'unknown'}`);
    }
    const url = new URL(item.url);
    if (url.protocol !== 'https:' || url.hostname !== 'registry.npmjs.org' || !url.pathname.endsWith('.tgz')) {
      throw new Error(`Non-registry content package URL: ${item.name}`);
    }
    const locked = sourceLock.packages.find(entry => entry.id === item.name);
    if (locked && (locked.version !== item.version || locked.hash.value !== item.integrity || locked.acquisition.url !== item.url)) {
      throw new Error(`Source-lock package mismatch: ${item.name}`);
    }
  }
  for (const locked of contentLock.packages) {
    const item = manifest.packages.find(entry => entry.name === locked.name);
    if (!item || item.version !== locked.version || item.integrity !== locked.integrity) {
      throw new Error(`Content source lock mismatch: ${locked.name}`);
    }
  }
  if (contentLock.embeddedLicenseOverrides.length !== 6) throw new Error('Expected six locked embedded-license overrides');
  for (const override of contentLock.embeddedLicenseOverrides) {
    if (!override.name || !/^\d+\.\d+\.\d+(?:[-+][\w.-]+)?$/.test(override.version) ||
        !/^sha512-(?:[A-Za-z0-9+/]{86}==|[A-Za-z0-9+/]{87}=)$/.test(override.integrity) ||
        !/^[a-f0-9]{64}$/.test(override.licenseSha256)) {
      throw new Error(`Embedded license source lock mismatch: ${override.name}`);
    }
  }
  return manifest;
}

export function verifyPublicInputs(base = root) {
  const brand = readJson(base, 'config/design/brand.baseline.json');
  const designLock = readJson(base, 'config/stages/s1-design-source.json');
  const design = readDesignBuildInputs(base, brand, designLock);
  const content = verifyContentManifest(base);
  const pdfLock = readJson(base, 'config/stages/s1-pdf-source.json');
  const pdf = readFileSync(resolve(base, buildInputs, 'corrupt-body.pdf'));
  if (pdf.length !== 48 || pdf.some(byte => byte > 0x7f) || !pdf.equals(syntheticPdf) ||
      sha256(pdf) !== pdfLock.desktopFixture.sha256) {
    throw new Error('Synthetic PDF input does not match the locked ASCII fixture');
  }
  return { icons: design.icons.length, licenses: design.licenses.size, packages: content.packages.length, pdfBytes: pdf.length };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try {
    console.log(JSON.stringify({ event: 's1.public-inputs.verified', ...verifyPublicInputs(process.argv[2] ? resolve(process.argv[2]) : root) }));
  } catch (error) {
    console.error(error.stack);
    process.exitCode = 1;
  }
}
