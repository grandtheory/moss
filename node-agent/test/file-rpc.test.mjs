import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { createFileRpc } from '../src/file-rpc.mjs';

async function fixture() {
  const root = await fsp.mkdtemp(path.join(os.tmpdir(), 'moss-file-rpc-'));
  const mossHome = path.join(root, 'Moss');
  const projectDir = 'projects/demo';
  const project = path.join(mossHome, projectDir);
  await fsp.mkdir(path.join(project, 'sub'), { recursive: true });
  await fsp.writeFile(path.join(project, 'a.md'), 'line1\nline2\nline3\n');
  await fsp.writeFile(path.join(project, 'sub', 'b.bin'), Buffer.from([0, 1, 2, 3, 4]));
  return { root, mossHome, projectDir, project };
}

test('file-rpc lists and reads with DSH shapes inside project only', async () => {
  const f = await fixture();
  const sent = [];
  const rpc = createFileRpc({
    getContext: () => ({ mossHome: f.mossHome, projectDir: f.projectDir }),
    send: frame => sent.push(frame),
  });
  await rpc.handle({ type: 'local.file.rpc', requestId: 'r1', method: 'list', params: { path: '' } });
  assert.equal(sent.at(-1).type, 'local.file.result');
  const listing = sent.at(-1).result.value;
  assert.equal(listing.path, '');
  assert.deepEqual(listing.entries.map(e => [e.name, e.type]), [['a.md', 'file'], ['sub', 'directory']]);
  await rpc.handle({ type: 'local.file.rpc', requestId: 'r2', method: 'read', params: { path: 'a.md', offset: 2, limit: 2 } });
  const text = sent.at(-1).result.value;
  assert.equal(text.text, 'line2\nline3');
  assert.equal(text.lines, 2);
  assert.equal(text.eof, true);
  await rpc.handle({ type: 'local.file.rpc', requestId: 'r3', method: 'stat', params: { path: '../outside' } });
  assert.equal(sent.at(-1).result.ok, false);
  assert.match(sent.at(-1).result.error.code, /workspace-file\//);
  await fsp.rm(f.root, { recursive: true, force: true });
});

test('file-rpc rejects symlink escape and streams bytes with cancel', async () => {
  const f = await fixture();
  const outside = path.join(f.root, 'outside.txt');
  await fsp.writeFile(outside, 'secret');
  fs.symlinkSync(outside, path.join(f.project, 'link.txt'));
  const sent = [];
  const rpc = createFileRpc({
    getContext: () => ({ mossHome: f.mossHome, projectDir: f.projectDir }),
    send: frame => sent.push(frame),
  });
  await rpc.handle({ type: 'local.file.rpc', requestId: 'r4', method: 'read', params: { path: 'link.txt' } });
  assert.equal(sent.at(-1).result.ok, false);
  assert.equal(sent.at(-1).result.error.code, 'workspace-file/outside-workspace');
  await rpc.handle({ type: 'local.file.readBytes.open', streamId: 's1', params: { path: 'sub/b.bin', range: { offset: 1, length: 2 } } });
  await new Promise(resolve => setTimeout(resolve, 30));
  const chunk = sent.find(frame => frame.type === 'local.file.chunk');
  assert.equal(Buffer.from(chunk.dataBase64, 'base64').toString('hex'), '0102');
  assert.ok(sent.some(frame => frame.type === 'local.file.end' && frame.eof === false));
  await fsp.rm(f.root, { recursive: true, force: true });
});
