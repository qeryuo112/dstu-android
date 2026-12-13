import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { registerHooks } from 'node:module';
import { isDeepStrictEqual } from 'node:util';
import { existsSync, mkdtempSync, readFileSync, realpathSync, rmSync } from 'node:fs';
import { lstat, readdir, rm, stat } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, relative, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { resolveChatAttachment, promoteChatAttachment } from '../../desktop-increment/chat-attachment.mjs';
import { openDesktopFixture } from '../s1/sync-notes-desktop.mjs';
import { desktopRoot } from '../../desktop-increment/loader.mjs';
import { startWebDavFixture } from '../s1/sync-webdav-fixture.mjs';

const REPOSITORY = 's1-25';
const SESSION_ID = 'sess_s328_desktop';
const SESSION_TITLE = 'S328 Desktop';
const PRIVATE_MARKER = 's328-desktop-local-only';
const QUESTION = 's328-desktop-question';
const VARIANT_A = 's328-choice-a';
const VARIANT_B = 's328-choice-b';
const MEMORY_TITLE = 'S328 Memory';
const MEMORY_CONTENT = 's328-shared-memory';
const DESKTOP_ATTACHMENT_NAME = 'desktop.txt';
const DESKTOP_ATTACHMENT_BYTES = Buffer.from('s328-desktop-file!', 'utf8');
const ANDROID_QUESTION = 's328-android-question';
const ANDROID_ANSWER = 's328-android-answer';
const ANDROID_ATTACHMENT_BYTES = Buffer.from('s328-android-file!', 'utf8');
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const loadDesktop = path => import(pathToFileURL(join(desktopRoot, path)).href);
let desktopPathResolver;
function preserveDesktopIncrementUrl() {
  if (desktopPathResolver !== undefined) return;
  const realRoot = realpathSync(desktopRoot);
  const prefix = `${realRoot}${sep}`;
  desktopPathResolver = registerHooks({
    resolve(specifier, context, nextResolve) {
      const resolved = nextResolve(specifier, context);
      if (!resolved.url.startsWith('file:')) return resolved;
      const realPath = fileURLToPath(resolved.url);
      if (!realPath.startsWith(prefix)) return resolved;
      const aliasPath = join(desktopRoot, relative(realRoot, realPath));
      return { ...resolved, url: pathToFileURL(aliasPath).href, shortCircuit: true };
    },
  });
}
const localFiles = {
  async mtimeMs(path) { try { return (await stat(path)).mtimeMs; } catch { return null; } },
  async lstat(path) { try { const value = await lstat(path); return { symlink: value.isSymbolicLink(), directory: value.isDirectory() }; } catch { return null; } },
  readDir: async path => readdir(path),
  async exists(path) { try { await stat(path); return true; } catch { return false; } },
  remove: path => rm(path),
};
const forbiddenTables = new Set(['chat_v2_goals', 'chat_v2_session_state', 'completion_outbox', 'connector_operations']);
const attachmentKey = (id, hash) => `active/chat_attachments/${id}/${hash}`;
const safeStageError = stage => new Error(`S3.28 ${stage} failed`);
function assertSafeEqual(actual, expected, message) {
  assert.ok(isDeepStrictEqual(actual, expected), message);
}

async function fixtureApi(desktop) {
  const modules = await Promise.all([
    loadDesktop('host/plugins/chat/src/types.ts'),
    loadDesktop('host/plugins/chat/src/user-message-builder.ts'),
    loadDesktop('host/plugins/chat/src/variant-values.ts'),
    loadDesktop('host/plugins/chat/repository/sessions.ts'),
    loadDesktop('host/plugins/chat/repository/messages.ts'),
    loadDesktop('host/plugins/chat/repository/blocks.ts'),
    loadDesktop('host/plugins/sync/src/transfer-commands.ts'),
    loadDesktop('host/plugins/sync/src/upload-changes.ts'),
    loadDesktop('host/plugins/sync/src/manifest-upload.ts'),
    loadDesktop('host/plugins/sync/src/file-tombstone-sync.ts'),
    loadDesktop('host/plugins/sync/src/asset-manifest.ts'),
    loadDesktop('host/plugins/sync/src/asset-paths.ts'),
    loadDesktop('host/plugins/sync/src/asset-filenames.ts'),
    loadDesktop('host/plugins/sync-support/src/tombstones.ts'),
    loadDesktop('host/platform/native/compression/index.ts'),
  ]);
  const [chatTypes, messageBuilder, variants, sessions, messages, blocks,
    transfer, upload, manifest, assetSync, assetManifest, assetPaths, assetFilenames, tombstones, compression] = modules;
  const db = desktop.storage.database('chat_v2');
  const vfsDb = desktop.storage.database('vfs');
  const activeDir = desktop.storage.locations.activeDir;
  const options = {
    ...desktop.options,
    isCancelled: () => false,
    tombstones: tombstones.createTombstoneSupport(desktop.openState(), desktop.options.logger, localFiles),
    openState: desktop.openState,
  };
  return { chatTypes, messageBuilder, variants, sessions, messages, blocks,
    transfer, upload, manifest, assetSync, assetManifest, assetPaths, assetFilenames, compression, db, vfsDb, activeDir, options };
}

function seedRows(api) {
  const now = Date.now();
  const created = new Date(now).toISOString();
  const session = api.chatTypes.newSession(SESSION_ID, 'chat');
  session.title = SESSION_TITLE;
  api.sessions.createSession(api.db, session);

  const memoryNote = api.desktop.notes.createNoteInFolder({ title: MEMORY_TITLE, content: MEMORY_CONTENT, tags: [] }, null, api.vfsDb);
  const memoryResource = api.vfsDb.get('SELECT id, hash, data, source_id, source_table FROM resources WHERE id = ?1', [memoryNote.resourceId]);
  assert.ok(memoryResource && memoryResource.data === MEMORY_CONTENT && memoryResource.hash, 'memory note must have a persisted VFS resource and hash');
  const memorySource = { title: MEMORY_TITLE, snippet: MEMORY_CONTENT, score: 1,
    metadata: { sourceType: 'memory', noteId: memoryNote.id, folderPath: '', sourceNoteIds: [memoryNote.id],
      resourceId: memoryResource.id, hash: memoryResource.hash } };
  const memoryRef = { resourceId: memoryResource.id, hash: memoryResource.hash, typeId: 'note', displayName: MEMORY_TITLE };
  const snapshot = api.messageBuilder.createUserRefsSnapshot([memoryRef]);
  const userMessageId = 'msg_s328_desktop_user';
  const params = api.messageBuilder.newUserMessageParams(SESSION_ID, QUESTION);
  params.id = userMessageId;
  params.timestamp = now;
  params.attachments = [{ name: DESKTOP_ATTACHMENT_NAME, mimeType: 'text/plain', base64Content: DESKTOP_ATTACHMENT_BYTES.toString('base64') }];
  params.contextSnapshot = snapshot;
  const builtUser = api.messageBuilder.buildUserMessage(params, { warn() {} });
  const attachmentMeta = builtUser.message.attachments?.[0];
  assert.ok(attachmentMeta, 'production user-message builder must create the attachment metadata');
  assert.equal(attachmentMeta.size, DESKTOP_ATTACHMENT_BYTES.byteLength, 'attachment metadata size must match exact bytes');
  assert.ok(!Object.hasOwn(attachmentMeta, 'resourceId'), 'desktop attachment metadata must not invent an Android resource id');
  api.messages.createMessage(api.db, builtUser.message);
  api.blocks.createBlock(api.db, builtUser.block);
  api.db.run(`INSERT INTO chat_v2_attachments (id, message_id, name, type, mime_type, size, status, created_at)
    VALUES (?1, ?2, ?3, 'document', 'text/plain', ?4, 'pending', ?5)`,
  [attachmentMeta.id, userMessageId, DESKTOP_ATTACHMENT_NAME, DESKTOP_ATTACHMENT_BYTES.byteLength, created]);
  const promoted = promoteChatAttachment({ db: api.db, activeDir: api.activeDir, attachmentId: attachmentMeta.id,
    data: DESKTOP_ATTACHMENT_BYTES, expectedSha256: digest(DESKTOP_ATTACHMENT_BYTES), updatedAt: created });
  assert.ok(promoted.storagePath.startsWith(`active/chat_attachments/${attachmentMeta.id}/`));

  const assistantMessageId = 'msg_s328_desktop_assistant';
  const memoryBlockId = 'blk_s328_desktop_memory';
  const blockA = { id: 'blk_s328_desktop_choice_a', messageId: assistantMessageId, type: 'content', status: 'success',
    content: VARIANT_A, startedAt: now, endedAt: now, firstChunkAt: now,
    citations: [{ type: 'memory', title: MEMORY_TITLE, snippet: MEMORY_CONTENT, score: 1 }] };
  const blockB = { id: 'blk_s328_desktop_choice_b', messageId: assistantMessageId, type: 'content', status: 'success',
    content: VARIANT_B, startedAt: now, endedAt: now, firstChunkAt: now };
  const memoryBlock = { id: memoryBlockId, messageId: assistantMessageId, type: 'memory', status: 'success',
    toolOutput: { sources: [memorySource] }, startedAt: now, endedAt: now, firstChunkAt: now };
  const variantA = api.variants.newVariant('s328-model-a', null, 'var_s328_desktop_a');
  api.variants.setVariantSuccess(variantA);
  api.variants.addVariantBlock(variantA, blockA.id);
  const variantB = api.variants.newVariant('s328-model-b', null, 'var_s328_desktop_b');
  api.variants.setVariantSuccess(variantB);
  api.variants.addVariantBlock(variantB, blockB.id);
  const assistant = { id: assistantMessageId, sessionId: SESSION_ID, role: 'assistant',
    blockIds: [memoryBlockId, blockA.id, blockB.id], timestamp: now + 1,
    activeVariantId: variantB.id, variants: [variantA, variantB],
    sharedContext: { ...api.variants.newSharedContext(), memoryBlockId, memorySources: [memorySource] } };
  api.messages.createMessage(api.db, assistant);
  for (const block of [memoryBlock, blockA, blockB]) api.blocks.createBlock(api.db, block);

  api.db.run(`INSERT INTO chat_v2_goals (session_id, goal_id, objective, status, token_budget, tokens_used,
    time_used_seconds, continuation_count, created_at_ms, updated_at_ms)
    VALUES (?1, ?2, ?3, 'active', NULL, 0, 0, 0, ?4, ?4)`,
  [SESSION_ID, 'goal_s328_desktop_local', PRIVATE_MARKER, now]);
  api.db.run(`INSERT INTO chat_v2_session_state (session_id, input_value, updated_at) VALUES (?1, ?2, ?3)`,
  [SESSION_ID, PRIVATE_MARKER, created]);
  api.db.run(`INSERT INTO completion_outbox (delivery_id, task_id, run_id, workspace_id, agent_session_id,
    target_session_id, target_generation, payload_json, state, claim_owner, claim_expiry, attempt_count, created_at)
    VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 'claimed', ?9, ?10, 1, ?11)`,
  ['delivery_s328_local', 'task_s328_local', 'run_s328_local', 'workspace_s328_local', SESSION_ID, SESSION_ID,
    userMessageId, JSON.stringify({ marker: PRIVATE_MARKER }), PRIVATE_MARKER, new Date(now + 60_000).toISOString(), created]);

  const localRuntimeRows = {
    goal: api.db.get('SELECT * FROM chat_v2_goals WHERE session_id = ?1', [SESSION_ID]),
    sessionState: api.db.get('SELECT * FROM chat_v2_session_state WHERE session_id = ?1', [SESSION_ID]),
    outbox: api.db.get('SELECT * FROM completion_outbox WHERE delivery_id = ?1', ['delivery_s328_local']),
  };
  assert.ok(localRuntimeRows.goal && localRuntimeRows.sessionState && localRuntimeRows.outbox,
    'all seeded local runtime rows must exist before publishing');
  return { sessionId: SESSION_ID, userMessageId, assistantMessageId, memoryBlockId, attachmentId: attachmentMeta.id,
    attachmentHash: promoted.sha256, memoryNoteId: memoryNote.id, memoryResourceId: memoryResource.id,
    memoryHash: memoryResource.hash, userBlockId: builtUser.block.id, variantAId: variantA.id, variantBId: variantB.id,
    localRuntimeRows };
}

async function publishSeed(desktop, api, seeded) {
  const [localAssets] = await api.assetPaths.scanAssets(api.activeDir, api.activeDir, api.options);
  assert.ok(localAssets.has(attachmentKey(seeded.attachmentId, seeded.attachmentHash)),
    `production asset scanner must find the promoted chat attachment; keys=${[...localAssets.keys()].join(',')}; roots=${JSON.stringify(api.assetFilenames.SYNCED_ASSET_DIRS.get('active'))}`);
  const snapshot = api.transfer.collectLocalManifest(desktop.storage, desktop.deviceId, true, desktop.options.logger);
  assert.ok(snapshot.changes.length > 0, 'desktop seed must produce production sync changes');
  await api.upload.uploadEnrichedChanges(desktop.cloud, snapshot.changes, desktop.options,
    desktop.openState, api.compression.compression);
  await api.manifest.uploadManifest(desktop.cloud, snapshot.manifest, desktop.options, desktop.openState);
  const assets = await api.assetSync.syncAssetsWithTombstones(desktop.cloud, api.activeDir, api.activeDir, 'Upload', api.options);
  assert.equal(assets.upload_failures.length, 0, 'desktop attachment asset upload must succeed');
  assert.ok(assets.uploaded > 0, 'desktop attachment asset must be published');
  return snapshot;
}

async function verifyFreshAssetDownload(desktop, api, seeded, entry, root) {
  const remote = await desktop.cloud.get(entry.object_key);
  assert.ok(remote, 'uploaded attachment object must be readable');
  const fresh = mkdtempSync(join(root, 's328-asset-fresh-'));
  const downloaded = await api.assetSync.syncAssetsWithTombstones(desktop.cloud, fresh, fresh, 'Download', api.options);
  const localPath = join(fresh, 'chat_attachments', seeded.attachmentId, seeded.attachmentHash);
  assert.equal(downloaded.download_failures.length, 0, 'production asset download must succeed');
  assert.ok(readFileSync(localPath).equals(DESKTOP_ATTACHMENT_BYTES), 'fresh asset download must preserve exact attachment bytes');

  const corrupted = Buffer.from(remote);
  corrupted[corrupted.length - 1] ^= 1;
  await desktop.cloud.put(entry.object_key, corrupted);
  const rejectedRoot = mkdtempSync(join(root, 's328-asset-corrupt-'));
  let rejected;
  try {
    rejected = await api.assetSync.syncAssetsWithTombstones(desktop.cloud, rejectedRoot, rejectedRoot, 'Download', api.options);
  } finally {
    await desktop.cloud.put(entry.object_key, remote);
  }
  const rejectedPath = join(rejectedRoot, 'chat_attachments', seeded.attachmentId, seeded.attachmentHash);
  assert.ok(rejected.download_failures.includes(attachmentKey(seeded.attachmentId, seeded.attachmentHash)),
    'corrupted asset must be reported by the production asset reader');
  assert.ok(!existsSync(rejectedPath), 'corrupted asset must not land in the destination');
  rmSync(fresh, { recursive: true, force: true });
  rmSync(rejectedRoot, { recursive: true, force: true });
}

export async function openS328DesktopFixture(root, webdav) {
  preserveDesktopIncrementUrl();
  let desktop;
  try {
    desktop = await openDesktopFixture(root, webdav, false);
    const api = await fixtureApi(desktop);
    api.desktop = desktop;
    return { ...desktop, webdav, s328: api, close() {
      try { desktop.close(); }
      finally { desktopPathResolver?.deregister(); desktopPathResolver = undefined; }
    } };
  } catch {
    let closeFailed = false;
    try { desktop?.close(); } catch { closeFailed = true; }
    finally { desktopPathResolver?.deregister(); desktopPathResolver = undefined; }
    throw safeStageError(closeFailed ? 'open-desktop-cleanup' : 'open-desktop');
  }
}

export async function seedS328Desktop(desktop, root) {
  const api = desktop.s328 ?? await fixtureApi(desktop);
  api.desktop = desktop;
  const seeded = seedRows(api);
  await publishSeed(desktop, api, seeded);
  const objects = desktop.webdav.snapshot();
  const groups = await desktop.inspectChanges(objects);
  const deviceBatches = groups.get(desktop.deviceId) ?? [];
  assert.ok(deviceBatches.length > 0, 'production desktop transfer must publish a decoded batch');
  const changes = deviceBatches.flatMap(batch => batch.changes);
  const serializedChanges = JSON.stringify(changes);
  const wireRow = (table, id) => changes.find(change => change.table_name === table && change.record_id === id)?.data;
  assert.ok(wireRow('chat_v2_sessions', seeded.sessionId), 'wire must include the persisted chat session');
  const userWire = wireRow('chat_v2_messages', seeded.userMessageId);
  const assistantWire = wireRow('chat_v2_messages', seeded.assistantMessageId);
  assert.ok(userWire && assistantWire, 'wire must include the production-built user and assistant messages');
  assert.equal(userWire.session_id, seeded.sessionId, 'wire user message must point to the seeded session');
  assert.equal(assistantWire.session_id, seeded.sessionId, 'wire assistant message must point to the seeded session');
  assert.equal(assistantWire.active_variant_id, seeded.variantBId, 'wire assistant must retain active variant B');
  const attachmentWire = wireRow('chat_v2_attachments', seeded.attachmentId);
  assert.ok(attachmentWire && attachmentWire.message_id === seeded.userMessageId
    && attachmentWire.storage_path === `active/chat_attachments/${seeded.attachmentId}/${seeded.attachmentHash}`
    && attachmentWire.content_hash === seeded.attachmentHash,
  'wire attachment metadata must retain its message and asset association');
  for (const blockId of [seeded.userBlockId, seeded.memoryBlockId, 'blk_s328_desktop_choice_a', 'blk_s328_desktop_choice_b']) {
    const block = wireRow('chat_v2_blocks', blockId);
    assert.ok(block && block.message_id === (blockId === seeded.userBlockId ? seeded.userMessageId : seeded.assistantMessageId),
      'wire block must retain its owning message association');
  }
  assert.ok(changes.every(change => !forbiddenTables.has(change.table_name)), 'local runtime tables must be excluded from wire changes');
  assert.ok(!serializedChanges.includes(PRIVATE_MARKER), 'private runtime marker must be absent from decoded wire changes');
  const manifests = await desktop.inspectManifests(objects);
  const published = manifests.get(desktop.deviceId);
  assert.ok(published && BigInt(published.published_max_seq) === deviceBatches.at(-1).sequence,
    'desktop manifest must publish the production change sequence');
  const assetOptions = api.options;
  const assetManifest = await api.assetManifest.downloadAssetsManifest(desktop.cloud, assetOptions);
  const asset = assetManifest.entries.get(attachmentKey(seeded.attachmentId, seeded.attachmentHash));
  assert.ok(asset && asset.sha256 === seeded.attachmentHash && asset.size === BigInt(DESKTOP_ATTACHMENT_BYTES.byteLength),
    'asset manifest must preserve the attachment hash and size');
  assert.ok(objects.has(`/dav/${REPOSITORY}/${asset.object_key}`), 'asset manifest object must be present in WebDAV');
  await verifyFreshAssetDownload(desktop, api, seeded, asset, root);
  return { ...seeded, api, initialChanges: changes.length, initialBatches: deviceBatches.length };
}

function localRuntimeRows(api, sessionId) {
  return {
    goal: api.db.get('SELECT * FROM chat_v2_goals WHERE session_id = ?1', [sessionId]),
    sessionState: api.db.get('SELECT * FROM chat_v2_session_state WHERE session_id = ?1', [sessionId]),
    outbox: api.db.get('SELECT * FROM completion_outbox WHERE delivery_id = ?1', ['delivery_s328_local']),
  };
}

export function assertS328OriginalSession(desktop, seeded, expectedMessageCount, expectedAttachmentCount) {
  const api = seeded.api ?? desktop.s328;
  const session = api.sessions.getSession(api.db, seeded.sessionId);
  const messages = api.messages.getSessionMessages(api.db, seeded.sessionId);
  assert.ok(session?.id === seeded.sessionId && session.title === SESSION_TITLE,
    'production session reader must retain the original synthetic session');
  assert.equal(messages.length, expectedMessageCount, 'session message count changed');
  const user = messages.find(message => message.id === seeded.userMessageId);
  const assistant = messages.find(message => message.id === seeded.assistantMessageId);
  assert.ok(user?.role === 'user' && assistant?.role === 'assistant', 'original session messages must remain present');
  const userBlocks = api.blocks.getMessageBlocks(api.db, user.id);
  const assistantBlocks = api.blocks.getMessageBlocks(api.db, assistant.id);
  assertSafeEqual(user.blockIds, [seeded.userBlockId], 'original user block association changed');
  const userBlock = userBlocks.find(block => block.id === seeded.userBlockId);
  assert.ok(userBlock?.messageId === user.id && userBlock.content === QUESTION,
    'original user message body or block ownership changed');
  const assistantBlockA = assistantBlocks.find(block => block.id === 'blk_s328_desktop_choice_a');
  const assistantBlockB = assistantBlocks.find(block => block.id === 'blk_s328_desktop_choice_b');
  const memoryBlock = assistantBlocks.find(block => block.id === seeded.memoryBlockId);
  assertSafeEqual(assistant.blockIds, [seeded.memoryBlockId, 'blk_s328_desktop_choice_a', 'blk_s328_desktop_choice_b'],
    'original assistant block associations changed');
  assert.ok(assistantBlocks.length === 3 && assistantBlockA?.messageId === assistant.id && assistantBlockA.content === VARIANT_A
    && assistantBlockA.status === 'success' && assistantBlockB?.messageId === assistant.id && assistantBlockB.content === VARIANT_B
    && assistantBlockB.status === 'success', 'original variant content mismatch');
  const variantA = assistant.variants?.find(variant => variant.id === seeded.variantAId);
  const variantB = assistant.variants?.find(variant => variant.id === seeded.variantBId);
  assert.ok(assistant.activeVariantId === seeded.variantBId && assistant.variants?.length === 2
    && variantA?.status === 'success' && variantA.blockIds.length === 1 && variantA.blockIds[0] === assistantBlockA.id
    && variantB?.status === 'success' && variantB.blockIds.length === 1 && variantB.blockIds[0] === assistantBlockB.id,
  'original variants, active selection, or variant block ownership changed');
  assertSafeEqual(assistantBlockA.citations, [{ type: 'memory', title: MEMORY_TITLE, snippet: MEMORY_CONTENT, score: 1 }],
    'original citation changed');
  assertSafeEqual(user._meta?.contextSnapshot?.userRefs, [{ resourceId: seeded.memoryResourceId,
    hash: seeded.memoryHash, typeId: 'note', displayName: MEMORY_TITLE }], 'original userRefs changed');
  assert.ok(assistant.sharedContext?.memoryBlockId === seeded.memoryBlockId
    && assistant.sharedContext.memorySources?.length === 1, 'original shared memory context changed');
  assert.ok(memoryBlock?.type === 'memory' && memoryBlock.messageId === assistant.id && memoryBlock.status === 'success',
    'original memory block association changed');
  const memorySources = memoryBlock.toolOutput?.sources;
  const memorySource = Array.isArray(memorySources) ? memorySources[0] : undefined;
  const contextSource = assistant.sharedContext.memorySources[0];
  assert.ok(memorySource?.metadata?.noteId === seeded.memoryNoteId && memorySource.metadata.sourceNoteIds?.includes(seeded.memoryNoteId)
    && memorySource.metadata.resourceId === seeded.memoryResourceId && memorySource.metadata.hash === seeded.memoryHash
    && contextSource.metadata?.noteId === seeded.memoryNoteId && contextSource.metadata.resourceId === seeded.memoryResourceId
    && contextSource.metadata.hash === seeded.memoryHash,
  'original memory source identity or hash changed');
  const memoryNote = desktop.notes.getNoteWithContent(seeded.memoryNoteId, api.vfsDb);
  const memoryResource = api.vfsDb.get('SELECT id, hash, data, source_id, source_table FROM resources WHERE id = ?1', [seeded.memoryResourceId]);
  assert.ok(memoryNote?.[0].title === MEMORY_TITLE && memoryNote[0].resourceId === seeded.memoryResourceId
    && memoryNote[1] === MEMORY_CONTENT && memoryResource?.id === seeded.memoryResourceId
    && memoryResource.hash === seeded.memoryHash && memoryResource.data === MEMORY_CONTENT
    && memoryResource.source_id === seeded.memoryNoteId && memoryResource.source_table === 'notes',
  'original VFS memory note, provenance, or hash changed');

  const userAttachmentMeta = user.attachments?.find(attachment => attachment.id === seeded.attachmentId);
  assert.ok(userAttachmentMeta?.name === DESKTOP_ATTACHMENT_NAME && userAttachmentMeta.type === 'document'
    && userAttachmentMeta.mimeType === 'text/plain' && userAttachmentMeta.size === DESKTOP_ATTACHMENT_BYTES.byteLength
    && !Object.hasOwn(userAttachmentMeta, 'resourceId'), 'original user attachment metadata changed');
  const attachments = api.db.all(`SELECT id, message_id, name, type, mime_type, size, status, storage_path, content_hash, deleted_at
    FROM chat_v2_attachments WHERE message_id IN (SELECT id FROM chat_v2_messages WHERE session_id = ?1)
      AND deleted_at IS NULL ORDER BY id`, [seeded.sessionId]);
  assert.equal(attachments.length, expectedAttachmentCount, 'live attachment count changed');
  const originalAttachment = attachments.find(attachment => attachment.id === seeded.attachmentId);
  const expectedPath = attachmentKey(seeded.attachmentId, seeded.attachmentHash);
  assert.ok(originalAttachment?.message_id === seeded.userMessageId && originalAttachment.name === DESKTOP_ATTACHMENT_NAME
    && originalAttachment.type === 'document' && originalAttachment.mime_type === 'text/plain'
    && Number(originalAttachment.size) === DESKTOP_ATTACHMENT_BYTES.byteLength && originalAttachment.status === 'ready'
    && originalAttachment.storage_path === expectedPath && originalAttachment.content_hash === seeded.attachmentHash
    && originalAttachment.deleted_at === null, 'original attachment row, state, path, or hash changed');
  const originalBytes = resolveChatAttachment({ activeDir: api.activeDir, storagePath: originalAttachment.storage_path,
    expectedSha256: seeded.attachmentHash });
  assert.ok(Buffer.from(originalBytes).equals(DESKTOP_ATTACHMENT_BYTES), 'original attachment bytes changed');

  assertSafeEqual(localRuntimeRows(api, seeded.sessionId), seeded.localRuntimeRows,
    'desktop-local goal, session state, or outbox lease changed');
  assert.ok(seeded.localRuntimeRows.goal.objective === PRIVATE_MARKER && seeded.localRuntimeRows.goal.status === 'active'
    && seeded.localRuntimeRows.sessionState.input_value === PRIVATE_MARKER
    && seeded.localRuntimeRows.outbox.state === 'claimed' && seeded.localRuntimeRows.outbox.claim_owner === PRIVATE_MARKER
    && seeded.localRuntimeRows.outbox.claim_expiry !== null && seeded.localRuntimeRows.outbox.payload_json.includes(PRIVATE_MARKER),
  'desktop-local runtime rows must retain their seeded markers');
  return { session, messages, user, assistant, userBlocks, assistantBlocks, attachments };
}

export async function readS328DesktopSeed(desktop, seeded) {
  const api = seeded.api ?? desktop.s328 ?? await fixtureApi(desktop);
  const integrity = assertS328OriginalSession(desktop, { ...seeded, api }, 2, 1);
  const objects = desktop.webdav.snapshot();
  const groups = await desktop.inspectChanges(objects);
  const localChanges = (groups.get(desktop.deviceId) ?? []).flatMap(batch => batch.changes);
  const wire = JSON.stringify(localChanges);
  const manifests = await desktop.inspectManifests(objects);
  const assetManifest = await api.assetManifest.downloadAssetsManifest(desktop.cloud, api.options);
  const asset = assetManifest.entries.get(attachmentKey(seeded.attachmentId, seeded.attachmentHash));
  assert.ok(localChanges.every(change => !forbiddenTables.has(change.table_name)) && !wire.includes(PRIVATE_MARKER),
    'runtime tables and private marker must be absent from all decoded desktop wire changes');
  assert.ok(asset?.sha256 === seeded.attachmentHash && manifests.has(desktop.deviceId),
    'production manifests must reference the chat attachment and desktop device');
  return { messageCount: integrity.messages.length, blockCount: integrity.userBlocks.length + integrity.assistantBlocks.length,
    attachmentCount: integrity.attachments.length, variantCount: integrity.assistant.variants?.length ?? 0,
    activeVariantB: integrity.assistant.activeVariantId === seeded.variantBId,
    blockOwnership: true, citationAndUserRef: true, memoryBlock: true, localGoal: true, privateWireExcluded: true,
    manifestLinkage: true, freshAssetDownload: true, corruptAssetRejected: true };
}

function conversationIdentity(api, sessionId) {
  const messages = api.messages.getSessionMessages(api.db, sessionId);
  return {
    messages: messages.map(message => ({ id: message.id, role: message.role,
      blockIds: api.blocks.getMessageBlocks(api.db, message.id).map(block => block.id).sort() }))
      .sort((left, right) => left.id.localeCompare(right.id)),
    attachments: api.db.all(`SELECT id, message_id, name, storage_path, content_hash, status, deleted_at
      FROM chat_v2_attachments WHERE message_id IN (SELECT id FROM chat_v2_messages WHERE session_id = ?1)
      ORDER BY id`, [sessionId]),
  };
}

async function verifyAndroidContinuation(desktop, seeded, api) {
  const objects = desktop.webdav.snapshot();
  const groups = await desktop.inspectChanges(objects);
  const androidGroups = [...groups].filter(([device]) => device !== desktop.deviceId);
  if (androidGroups.length === 0) {
    throw Object.assign(new Error('Android continuation missing'), { s328Code: 'ANDROID_CONTINUATION_MISSING' });
  }
  assert.ok(androidGroups.length === 1, 'unexpected additional WebDAV writer in the local fixture');
  const androidChanges = androidGroups[0][1].flatMap(batch => batch.changes);
  assert.ok(androidChanges.some(change => change.table_name === 'chat_v2_messages' && change.data?.session_id === seeded.sessionId),
    'Android wire must include the continued session messages');
  assert.ok(androidChanges.every(change => !forbiddenTables.has(change.table_name)), 'Android wire must contain portable rows only');
  assert.ok(!JSON.stringify(androidChanges).includes('s328-android-local-only'), 'Android local runtime marker must not be published');

  const received = await desktop.receive();
  assert.equal(received.result.total_failed, 0, 'desktop production apply must succeed');
  assert.equal(received.result.total_incomplete_skipped, 0, 'desktop production apply must not skip incomplete rows');
  const assetResult = await api.assetSync.syncAssetsWithTombstones(desktop.cloud, api.activeDir, api.activeDir, 'Download', api.options);
  assert.equal(assetResult.download_failures.length, 0, 'desktop production asset reader must receive Android attachments');
  const firstIntegrity = assertS328OriginalSession(desktop, seeded, 4, 2);
  const newMessages = firstIntegrity.messages.filter(message => ![seeded.userMessageId, seeded.assistantMessageId].includes(message.id));
  assert.equal(newMessages.length, 2, 'Android must append exactly two messages');
  const androidUser = newMessages.find(message => message.role === 'user' && message.id !== seeded.userMessageId);
  const androidAssistant = newMessages.find(message => message.role === 'assistant' && message.id !== seeded.assistantMessageId);
  assert.ok(androidUser && androidAssistant, 'desktop production reader must find the appended Android question and answer');
  const androidUserBlocks = api.blocks.getMessageBlocks(api.db, androidUser.id);
  const androidAssistantBlocks = api.blocks.getMessageBlocks(api.db, androidAssistant.id);
  assert.ok(androidUserBlocks.some(block => block.messageId === androidUser.id && block.content === ANDROID_QUESTION)
    && androidAssistantBlocks.some(block => block.messageId === androidAssistant.id && block.content === ANDROID_ANSWER),
  'Android continuation body or block ownership changed');
  const androidAttachments = api.db.all(`SELECT id, message_id, name, type, mime_type, size, storage_path, content_hash, status, deleted_at
    FROM chat_v2_attachments WHERE message_id = ?1 AND name = 'android.txt' AND deleted_at IS NULL`, [androidUser.id]);
  assert.equal(androidAttachments.length, 1, 'Android user message must own exactly one live android.txt attachment');
  const androidAttachment = androidAttachments[0];
  const androidHash = digest(ANDROID_ATTACHMENT_BYTES);
  assert.ok(androidAttachment.message_id === androidUser.id && androidAttachment.type === 'document'
    && androidAttachment.mime_type === 'text/plain' && Number(androidAttachment.size) === ANDROID_ATTACHMENT_BYTES.byteLength
    && androidAttachment.status === 'ready' && androidAttachment.content_hash === androidHash
    && androidAttachment.storage_path === attachmentKey(androidAttachment.id, androidHash),
  'Android attachment row, owner, state, path, or hash changed');
  const androidBytes = resolveChatAttachment({ activeDir: api.activeDir, storagePath: androidAttachment.storage_path,
    expectedSha256: androidHash });
  assert.ok(Buffer.from(androidBytes).equals(ANDROID_ATTACHMENT_BYTES), 'production attachment reader must return Android attachment bytes');
  const firstIdentity = conversationIdentity(api, seeded.sessionId);

  const repeated = await desktop.receive();
  assert.equal(repeated.result.total_failed, 0, 'repeated desktop apply must succeed');
  const finalIntegrity = assertS328OriginalSession(desktop, seeded, 4, 2);
  const finalIdentity = conversationIdentity(api, seeded.sessionId);
  assertSafeEqual(finalIdentity, firstIdentity, 'message, block, and attachment IDs must remain stable after repeated receive');
  const finalBlockCount = finalIntegrity.messages.reduce((count, message) =>
    count + api.blocks.getMessageBlocks(api.db, message.id).length, 0);
  return { receivedMessages: 2, repeatedMessageCount: finalIntegrity.messages.length,
    finalMessageCount: finalIntegrity.messages.length, finalBlockCount, finalAttachmentCount: finalIntegrity.attachments.length,
    androidAttachmentHash: androidHash, androidAttachmentId: androidAttachment.id };
}

export async function withS328Desktop(runAndroid) {
  assert.equal(typeof runAndroid, 'function', 'Android continuation callback is required');
  const started = performance.now();
  let root;
  let webdav;
  let desktop;
  let result;
  let failureStage = null;
  let androidContinuationMissing = false;
  let stage = 'temporary-root';
  const cleanupFailures = [];
  try {
    root = mkdtempSync(join(tmpdir(), 's328-desktop-roundtrip-'));
    stage = 'webdav-start';
    webdav = await startWebDavFixture();
    stage = 'open-desktop';
    desktop = await openS328DesktopFixture(root, webdav);
    stage = 'seed-desktop';
    const seeded = await seedS328Desktop(desktop, root);
    const facts = await readS328DesktopSeed(desktop, seeded);
    stage = 'android-continuation';
    await runAndroid({ port: webdav.port, endpoint: webdav.endpoint, username: webdav.username, password: webdav.password,
      repository: REPOSITORY, sessionId: seeded.sessionId, attachmentId: seeded.attachmentId,
      attachmentHash: seeded.attachmentHash, memoryNoteId: seeded.memoryNoteId,
      memoryResourceId: seeded.memoryResourceId, memoryHash: seeded.memoryHash });
    stage = 'desktop-readback';
    const readback = await verifyAndroidContinuation(desktop, seeded, seeded.api);
    result = { unit: 'S3.28', stage: 'desktop-readback-verified', repository: REPOSITORY,
      elapsedMs: Math.round(performance.now() - started), sessionId: seeded.sessionId,
      initialMessageCount: facts.messageCount, messageCount: readback.finalMessageCount,
      initialBlockCount: facts.blockCount, blockCount: readback.finalBlockCount,
      initialAttachmentCount: facts.attachmentCount, attachmentCount: readback.finalAttachmentCount,
      attachmentHash: seeded.attachmentHash, memoryNoteId: seeded.memoryNoteId, memoryResourceId: seeded.memoryResourceId,
      memoryHash: seeded.memoryHash, ...readback };
  } catch (error) {
    androidContinuationMissing = error?.s328Code === 'ANDROID_CONTINUATION_MISSING';
    failureStage = androidContinuationMissing ? 'android-continuation' : stage;
  } finally {
    try { desktop?.close(); } catch { cleanupFailures.push('desktop-close'); }
    try { await webdav?.close(); } catch { cleanupFailures.push('webdav-close'); }
    try { if (root !== undefined) rmSync(root, { recursive: true, force: true }); }
    catch { cleanupFailures.push('temporary-root-cleanup'); }
  }
  if (androidContinuationMissing && cleanupFailures.length === 0) throw new Error('Android continuation missing');
  if (failureStage !== null || cleanupFailures.length > 0) {
    const stageName = failureStage ?? 'cleanup';
    const cleanup = cleanupFailures.length === 0 ? '' : `; cleanup ${cleanupFailures.join(',')}`;
    throw safeStageError(`${stageName}${cleanup}`);
  }
  return result;
}
