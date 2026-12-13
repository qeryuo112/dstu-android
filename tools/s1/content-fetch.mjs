import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { contentCachePath, readCachedTarball, readContentPlan, verifyTarballBytes } from './content-packages.mjs';

async function fetchLockedTarballs() {
  const { packages, embeddedLicenses } = readContentPlan();
  const locked = [...packages, ...embeddedLicenses];
  let cached = 0;
  let fetched = 0;
  for (const item of locked) {
    if (readCachedTarball(item)) {
      cached++;
      continue;
    }
    const response = await fetch(item.url, { redirect: 'error' });
    if (!response.ok) throw new Error(`Locked tarball request failed (${response.status}): ${item.name}@${item.version}`);
    const bytes = Buffer.from(await response.arrayBuffer());
    verifyTarballBytes(item, bytes);
    const target = contentCachePath(item);
    mkdirSync(dirname(target), { recursive: true });
    try {
      writeFileSync(target, bytes, { flag: 'wx' });
      fetched++;
    } catch (error) {
      if (error.code !== 'EEXIST') throw error;
      readCachedTarball(item);
      cached++;
    }
  }
  return { packages: locked.length, cached, fetched };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  fetchLockedTarballs().then(summary => console.log(JSON.stringify({ event: 's1.content.tarballs-ready', ...summary })))
    .catch(error => { console.error(error.stack); process.exitCode = 1; });
}
