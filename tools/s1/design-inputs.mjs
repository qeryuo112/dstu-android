import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

const inputDirectory = 'config/publication/build-inputs';
const licenseFiles = new Map([
  ['AGPL-3.0-or-later', 'AGPL-3.0-or-later.txt'],
  ['MIT', 'MIT.txt'],
]);
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');

export function readDesignBuildInputs(root, brand, provenance) {
  const icons = JSON.parse(readFileSync(resolve(root, inputDirectory, 'design-icons.json'), 'utf8'));
  const expectedIcons = brand.icons.navigationIcons;
  if (!Array.isArray(icons) || icons.length !== expectedIcons.length || icons.length !== 9) {
    throw new Error(`Expected 9 locked design icons, got ${icons.length}`);
  }
  const paths = icons.map((icon, index) => {
    const expected = expectedIcons[index];
    if (Object.keys(icon).sort().join(',') !== 'bold,id,regular' || icon.id !== expected.navigationId) {
      throw new Error(`Design icon manifest mismatch at ${expected.navigationId}`);
    }
    for (const weight of ['regular', 'bold']) {
      const actual = sha256(icon[weight]);
      if (actual !== expected[weight].pathSha256[0]) {
        throw new Error(`Design icon path drift: ${icon.id}/${weight}`);
      }
    }
    return icon;
  });
  const licenses = new Map();
  for (const entry of provenance.adopted) {
    const file = licenseFiles.get(entry.license);
    if (!file) throw new Error(`Unsupported design license: ${entry.license}`);
    const key = entry.license;
    const bytes = licenses.get(key) ?? readFileSync(resolve(root, inputDirectory, file));
    if (sha256(bytes) !== entry.licenseSha256) throw new Error(`Design license hash mismatch: ${entry.license}`);
    licenses.set(key, bytes);
  }
  return { icons: paths, licenses };
}
