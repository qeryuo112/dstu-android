import { gunzipSync } from 'node:zlib';
import { readCachedTarball } from './content-packages.mjs';

const blockSize = 512;
const ustar = Buffer.from('ustar\x0000');

function tarText(header, start, length) {
  const field = header.subarray(start, start + length);
  const end = field.indexOf(0);
  return field.subarray(0, end < 0 ? field.length : end).toString('utf8');
}

function entryPath(header) {
  const prefix = tarText(header, 345, 155);
  const name = tarText(header, 0, 100);
  const path = prefix ? `${prefix}/${name}` : name;
  if (!path.startsWith('package/') || /[\\\x00-\x1f\x7f]/.test(path) ||
      path.split('/').some(segment => !segment || segment === '..' || segment === '.')) {
    throw new Error(`Unsafe package archive path: ${JSON.stringify(path)}`);
  }
  return path.slice('package/'.length);
}

export function readContentTarEntries(item, select) {
  const id = `${item.name}@${item.version}`;
  const compressed = readCachedTarball(item);
  if (!compressed) throw new Error(`Locked npm tarball missing: ${id}; run node tools/s1/content-fetch.mjs`);
  const bytes = gunzipSync(compressed, { maxOutputLength: 128 * 1024 * 1024 });
  const selected = new Map();
  for (let offset = 0; offset + blockSize <= bytes.length;) {
    const header = bytes.subarray(offset, offset + blockSize);
    if (header.every(byte => byte === 0) && bytes.length - offset >= 2 * blockSize &&
        bytes.subarray(offset + blockSize, offset + 2 * blockSize).every(byte => byte === 0)) return selected;
    if (!header.subarray(257, 265).equals(ustar) || (header[156] !== 0x30 && header[156] !== 0)) {
      throw new Error(`Expected USTAR regular files in ${id}`);
    }
    const octal = tarText(header, 124, 12).trim();
    if (!/^[0-7]+$/.test(octal)) throw new Error(`Invalid tar entry size in ${id}`);
    const size = Number.parseInt(octal, 8);
    const start = offset + blockSize;
    offset = start + Math.ceil(size / blockSize) * blockSize;
    if (offset > bytes.length) throw new Error(`Truncated tar entry in ${id}`);
    const path = entryPath(header);
    if (!select(path)) continue;
    if (selected.has(path)) throw new Error(`Duplicate tar entry: ${id}/${path}`);
    selected.set(path, Buffer.from(bytes.subarray(start, start + size)));
  }
  throw new Error(`Missing tar end marker: ${id}`);
}
