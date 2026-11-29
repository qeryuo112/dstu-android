// Regenerate/verify the synthetic S3.12 fixture against the locked desktop sources.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const root = fileURLToPath(new URL('../../', import.meta.url));
const lock = JSON.parse(readFileSync(resolve(root, 'config/source-lock.json'), 'utf8')).repositories.find(it => it.id === 'desktop');
const desktop = resolve(root, '..', lock.path);
const git = (...args) => execFileSync('git', ['-C', desktop, ...args], { encoding: 'utf8' }).trim();
assert.deepEqual(git('rev-parse', 'HEAD', 'HEAD^{tree}').split('\n'), [lock.commit, lock.tree]);
git('diff', '--exit-code', 'HEAD', '--', 'host/plugins/chat-pipeline', 'host/platform');
const source = path => import(pathToFileURL(resolve(desktop, 'host/plugins/chat-pipeline/src', path)).href);
const { combineUserContent } = await source('context.ts');
const { makeSummarySystemMessage } = await source('compaction-prompts.ts');
const { selectImagesWithBudget, retainSelectedImagesForMultimodal } = await source('images.ts');
const { microcompactOldToolOutputs } = await source('microcompact.ts');

const prompt = { query: '你好 & <世界> 🧪', facts: '<runtime_facts>fixed</runtime_facts>',
  refs: ['资源一', '资源二'], volatile: '<context>记忆</context>' };
const promptText = combineUserContent(prompt.query, prompt.facts,
  prompt.refs.map(text => ({ formattedBlocks: [{ type: 'text', text }] })), prompt.volatile).text;
const summary = { text: '早期 <记录> & 要点', id: 'cmp-fixture' };
const { role, content } = makeSummarySystemMessage(summary.text, summary.id);
const image = (messageIndex, { current = false, pinned = false } = {}) => ({ messageIndex, imageIndex: 0,
  turnIndex: messageIndex, isCurrentTurn: current, pinned, retrievalHit: false });
const images = [image(0, { pinned: true }), image(1), image(2, { current: true })];
const selected = selectImagesWithBudget(images, 2, 1);
const rows = images.map(({ messageIndex }) => ({ role: 'user', content: `image-${messageIndex}`, image_base64: [`fixture-${messageIndex}`] }));
retainSelectedImagesForMultimodal(rows, selected);
const toolText = '工具输出数据 '.repeat(100);
const history = [{ role: 'user', content: 'first' },
  { role: 'assistant', content: '', tool_call: { id: 'call-1', tool_name: 'lookup', args_json: {} } },
  { role: 'tool', content: toolText, tool_result: { call_id: 'call-1', ok: true, data_json: toolText } },
  ...['recent-1', 'recent-2', 'recent-3'].map(content => ({ role: 'user', content }))];
assert.equal(microcompactOldToolOutputs(history, 1), 1);
const value = { desktop: lock.commit, prompt: { ...prompt, expected: promptText }, summary: { ...summary, role, expected: content },
  images: { selected: [...selected], droppedNote: rows[1].multimodal_content.at(-1).text },
  tool: { text: toolText, expected: history[2].content } };
const fixture = resolve(root, 'features/chat/backend/src/test/resources/s312-context-oracle.json');
const formatted = JSON.stringify(value, null, 2) + '\n';
if (process.argv.includes('--write')) writeFileSync(fixture, formatted, { flag: 'wx' });
else assert.equal(readFileSync(fixture, 'utf8'), formatted);
console.log(JSON.stringify({ event: 's312.oracle.verified', desktop: lock.commit, cases: 4 }));
