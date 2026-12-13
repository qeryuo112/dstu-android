import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { startWebDavFixture } from '../s1/sync-webdav-fixture.mjs';
import { openS328DesktopFixture, readS328DesktopSeed, seedS328Desktop, withS328Desktop } from './s3-28-desktop.mjs';

async function withSeededDesktop(run) {
  const root = mkdtempSync(join(tmpdir(), 's328-desktop-regression-'));
  let webdav;
  let desktop;
  try {
    webdav = await startWebDavFixture();
    desktop = await openS328DesktopFixture(root, webdav);
    const seeded = await seedS328Desktop(desktop, root);
    return await run({ desktop, seeded });
  } finally {
    try { desktop?.close(); }
    finally {
      try { await webdav?.close(); }
      finally { rmSync(root, { recursive: true, force: true }); }
    }
  }
}

test('frozen desktop publishes a linked chat seed, transfers its attachment asset, and proves runtime state is local', async () => {
  await withSeededDesktop(async ({ desktop, seeded }) => {
    const facts = await readS328DesktopSeed(desktop, seeded);
    assert.equal(facts.messageCount, 2);
    assert.equal(facts.blockCount, 4);
    assert.equal(facts.attachmentCount, 1);
    assert.equal(facts.variantCount, 2);
    assert.ok(facts.activeVariantB, 'the second completed variant must be active');
    assert.ok(facts.blockOwnership, 'message and block ids must resolve to their owning rows');
    assert.ok(facts.citationAndUserRef, 'citation and user reference must preserve the VFS note source');
    assert.ok(facts.memoryBlock, 'shared memory block must resolve to the VFS note and hash');
    assert.ok(facts.localGoal, 'the active desktop goal marker must exist locally');
    assert.ok(facts.privateWireExcluded, 'local runtime rows and marker must be absent from decoded wire changes');
    assert.ok(facts.manifestLinkage, 'decoded chat rows and asset manifest must reference the seed');
    assert.ok(facts.freshAssetDownload, 'the production asset reader must download exact bytes to an empty directory');
    assert.ok(facts.corruptAssetRejected, 'the production asset reader must reject a corrupted remote copy');
  });
});

test('production session integrity reader rejects corrupted original desktop attachment bytes', async () => {
  await withSeededDesktop(async ({ desktop, seeded }) => {
    const path = join(seeded.api.activeDir, 'chat_attachments', seeded.attachmentId, seeded.attachmentHash);
    const original = readFileSync(path);
    const corrupted = Buffer.from(original);
    corrupted[corrupted.length - 1] ^= 1;
    writeFileSync(path, corrupted);
    try {
      await assert.rejects(readS328DesktopSeed(desktop, seeded), /attachment byte hash mismatch/u);
    } finally {
      writeFileSync(path, original);
    }
  });
});

test('production session integrity reader rejects replaced original variant content', async () => {
  await withSeededDesktop(async ({ desktop, seeded }) => {
    const api = seeded.api;
    const blockId = 'blk_s328_desktop_choice_b';
    const original = api.db.get('SELECT content FROM chat_v2_blocks WHERE id = ?1', [blockId]);
    api.db.run('UPDATE chat_v2_blocks SET content = ?1 WHERE id = ?2', ['s328-choice-replaced', blockId]);
    try {
      await assert.rejects(readS328DesktopSeed(desktop, seeded), /original variant content mismatch/u);
    } finally {
      api.db.run('UPDATE chat_v2_blocks SET content = ?1 WHERE id = ?2', [original.content, blockId]);
    }
  });
});

test('desktop final readback rejects a callback that does not publish the Android continuation', async () => {
  await assert.rejects(withS328Desktop(async () => {}), /Android continuation missing/u);
});
