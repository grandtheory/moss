import assert from 'node:assert/strict';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import {
  autoDir, prepareProjectDir, ProjectDirError, resolveInsideProject,
  slug, validateRelative,
} from '../src/project-dirs.mjs';

async function tempHome() {
  return fsp.mkdtemp(path.join(os.tmpdir(), 'moss-node-home-'));
}

test('slug keeps CJK/letters/digits and normalizes punctuation', () => {
  assert.equal(slug('周报整理'), '周报整理');
  assert.equal(slug('  Hello, World!  '), 'Hello-World');
  assert.equal(slug('a/b:c*d?e"f<g>h|i'), 'a-b-c-d-e-f-g-h-i');
  assert.equal(slug('!!!'), 'project');
  assert.equal(slug(''), 'project');
  assert.equal(autoDir('周报整理'), 'projects/周报整理');
  assert.equal([...slug('x'.repeat(60))].length, 40);
  assert.ok([...slug('a '.repeat(30))].length <= 40);
  assert.equal([...slug('a '.repeat(20))].reduce((n, ch) => n + (ch === '-' ? 1 : 0), 0), 19);
});

test('validateRelative rejects absolute, traversal, NUL and too many segments', () => {
  assert.deepEqual(validateRelative('projects/a-b'), {
    valid: true, normalized: 'projects/a-b', code: null,
  });
  assert.equal(validateRelative('/etc/passwd').code, 'E_PROJECT_DIR_ABSOLUTE');
  assert.equal(validateRelative('C:\\Users\\x').code, 'E_PROJECT_DIR_ABSOLUTE');
  assert.equal(validateRelative('projects/../x').code, 'E_PROJECT_DIR_TRAVERSAL');
  assert.equal(validateRelative('./x').code, 'E_PROJECT_DIR_TRAVERSAL');
  assert.equal(validateRelative('~/.ssh').code, 'E_PROJECT_DIR_INVALID');
  assert.equal(validateRelative('a\0b').code, 'E_PROJECT_DIR_INVALID');
  assert.equal(validateRelative('a//b').code, 'E_PROJECT_DIR_INVALID');
  assert.equal(validateRelative('1/2/3/4/5/6/7/8/9').code, 'E_PROJECT_DIR_INVALID');
  assert.equal(validateRelative('a'.repeat(256)).code, 'E_PROJECT_DIR_INVALID');
});

test('prepareProjectDir auto creates projects/<slug> and suffixes collisions', async () => {
  const home = await tempHome();
  try {
    const first = await prepareProjectDir({ mossHome: home, projectName: '周报整理' });
    assert.deepEqual(first, { projectDir: 'projects/周报整理', created: true, mossHome: await fsp.realpath(home) });
    const second = await prepareProjectDir({ mossHome: home, projectName: '周报整理' });
    assert.equal(second.projectDir, 'projects/周报整理-2');
    assert.equal(second.created, true);
    const third = await prepareProjectDir({ mossHome: home, projectName: '周报整理' });
    assert.equal(third.projectDir, 'projects/周报整理-3');
    assert.equal(fs.statSync(path.join(home, 'projects/周报整理')).isDirectory(), true);
  } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('prepareProjectDir explicit reuses existing directory and rejects file/symlink', async () => {
  const home = await tempHome();
  try {
    await fsp.mkdir(path.join(home, 'projects/existing'), { recursive: true });
    const reused = await prepareProjectDir({
      mossHome: home, projectName: 'x', requestedDir: 'projects/existing', auto: false,
    });
    assert.equal(reused.projectDir, 'projects/existing');
    assert.equal(reused.created, false);
    await fsp.writeFile(path.join(home, 'projects/afile'), 'x');
    await assert.rejects(
      prepareProjectDir({ mossHome: home, projectName: 'x', requestedDir: 'projects/afile', auto: false }),
      err => err instanceof ProjectDirError && err.code === 'E_PROJECT_DIR_NOT_DIRECTORY');
    await fsp.symlink('/tmp', path.join(home, 'projects/link'));
    await assert.rejects(
      prepareProjectDir({ mossHome: home, projectName: 'x', requestedDir: 'projects/link/sub', auto: false }),
      err => err instanceof ProjectDirError && err.code === 'E_PROJECT_DIR_SYMLINK');
  } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('resolveInsideProject rejects traversal and symlink escape', async () => {
  const home = await tempHome();
  try {
    await fsp.mkdir(path.join(home, 'projects/p1'), { recursive: true });
    await fsp.writeFile(path.join(home, 'projects/p1/a.txt'), 'hello');
    const resolved = await resolveInsideProject({
      mossHome: home, projectDir: 'projects/p1', relPath: 'a.txt',
    });
    assert.equal(resolved.relative, 'a.txt');
    await assert.rejects(
      resolveInsideProject({ mossHome: home, projectDir: 'projects/p1', relPath: '../x' }),
      err => err.code === 'E_PROJECT_DIR_TRAVERSAL');
    await fsp.symlink('/etc', path.join(home, 'projects/p1/escape'));
    await assert.rejects(
      resolveInsideProject({ mossHome: home, projectDir: 'projects/p1', relPath: 'escape/passwd' }),
      err => err.code === 'E_PROJECT_DIR_TRAVERSAL');
    await assert.rejects(
      resolveInsideProject({ mossHome: home, projectDir: 'projects/p1', relPath: 'missing.txt' }),
      err => err.code === 'E_FILE_NOT_FOUND');
  } finally { fs.rmSync(home, { recursive: true, force: true }); }
});
