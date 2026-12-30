import assert from 'node:assert/strict';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import {
  configPath, loadConfig, MOSS_HOME_FIXED, MOSS_HOME_INVALID,
  MOSS_HOME_MISSING, MOSS_HOME_NOT_EMPTY, MossHomeError,
} from '../src/config.mjs';

async function tempEnv() {
  const root = await fsp.mkdtemp(path.join(os.tmpdir(), 'moss-config-'));
  const homeDir = path.join(root, 'home');
  const runtimeDir = path.join(root, 'runtime');
  await fsp.mkdir(homeDir, { recursive: true });
  return { root, homeDir, runtimeDir };
}

test('loadConfig creates a custom Moss home on first join and rejects invalid paths', async () => {
  const env = await tempEnv();
  try {
    const custom = path.join(env.homeDir, 'Work');
    const config = await loadConfig(env.runtimeDir, { mossHome: custom }, { homeDir: env.homeDir });
    assert.equal(config.mossHome, await fsp.realpath(custom));
    assert.equal(fs.statSync(custom).isDirectory(), true);
    const stat = fs.statSync(configPath(env.runtimeDir));
    assert.equal(stat.mode & 0o777, 0o600);
    const saved = JSON.parse(fs.readFileSync(configPath(env.runtimeDir), 'utf8'));
    assert.equal(saved.mossHome, config.mossHome);

    for (const bad of [
      'relative/path', '', 'bad\u0000path', '~other/Moss', '/',
      env.homeDir, path.dirname(env.homeDir), '/System', env.runtimeDir,
      path.join(env.runtimeDir, 'nested'), env.root,
      true,
    ]) {
      await assert.rejects(
        loadConfig(env.runtimeDir, { mossHome: bad }, { homeDir: env.homeDir }),
        err => err instanceof MossHomeError && err.code === MOSS_HOME_INVALID,
        `expected ${JSON.stringify(bad)} to be rejected`);
    }
  } finally { fs.rmSync(env.root, { recursive: true, force: true }); }
});

test('loadConfig expands ~ and prompts for Moss home only when nothing is configured', async () => {
  const env = await tempEnv();
  try {
    let prompts = 0;
    const prompted = await loadConfig(env.runtimeDir, {}, {
      homeDir: env.homeDir,
      promptMossHome: async (fallback) => {
        prompts += 1;
        assert.equal(fallback, path.join(env.homeDir, 'Moss'));
        return '~/CustomMoss';
      },
    });
    assert.equal(prompts, 1);
    assert.equal(prompted.mossHome, await fsp.realpath(path.join(env.homeDir, 'CustomMoss')));

    const defaulted = path.join(env.root, 'runtime-default');
    const config = await loadConfig(defaulted, {}, {
      homeDir: env.homeDir,
      promptMossHome: async () => '',
    });
    assert.equal(config.mossHome, await fsp.realpath(path.join(env.homeDir, 'Moss')));

    const again = await loadConfig(env.runtimeDir, {}, {
      homeDir: env.homeDir,
      promptMossHome: async () => { throw new Error('should not prompt again'); },
    });
    assert.equal(again.mossHome, prompted.mossHome);
  } finally { fs.rmSync(env.root, { recursive: true, force: true }); }
});

test('loadConfig rejects non-empty foreign dirs but accepts a Moss home with projects/', async () => {
  const env = await tempEnv();
  try {
    const foreign = path.join(env.homeDir, 'Documents');
    await fsp.mkdir(foreign, { recursive: true });
    await fsp.writeFile(path.join(foreign, 'notes.txt'), 'x');
    await assert.rejects(
      loadConfig(env.runtimeDir, { mossHome: foreign }, { homeDir: env.homeDir }),
      err => err instanceof MossHomeError && err.code === MOSS_HOME_NOT_EMPTY);

    const dotStoreOnly = path.join(env.homeDir, 'FinderFolder');
    await fsp.mkdir(dotStoreOnly, { recursive: true });
    await fsp.writeFile(path.join(dotStoreOnly, '.DS_Store'), '');
    const allowed = await loadConfig(env.runtimeDir, { mossHome: dotStoreOnly }, { homeDir: env.homeDir });
    assert.equal(allowed.mossHome, await fsp.realpath(dotStoreOnly));

    const existing = path.join(env.homeDir, 'ExistingMoss');
    await fsp.mkdir(path.join(existing, 'projects'), { recursive: true });
    const reused = await loadConfig(env.runtimeDir, { mossHome: existing }, { homeDir: env.homeDir });
    assert.equal(reused.mossHome, await fsp.realpath(existing));

    fs.rmSync(dotStoreOnly, { recursive: true, force: true });
    await fsp.writeFile(path.join(env.homeDir, 'a-file'), 'x');
    await assert.rejects(
      loadConfig(env.runtimeDir, { mossHome: path.join(env.homeDir, 'a-file') }, { homeDir: env.homeDir }),
      err => err instanceof MossHomeError && err.code === MOSS_HOME_INVALID);
  } finally { fs.rmSync(env.root, { recursive: true, force: true }); }
});

test('paired config keeps Moss home fixed and does not recreate a missing dir', async () => {
  const env = await tempEnv();
  try {
    const home = path.join(env.homeDir, 'Moss');
    const other = path.join(env.homeDir, 'Other');
    await loadConfig(env.runtimeDir, { mossHome: home }, { homeDir: env.homeDir });
    const same = await loadConfig(env.runtimeDir, { mossHome: home }, {
      homeDir: env.homeDir, paired: true,
    });
    assert.equal(same.mossHome, await fsp.realpath(home));
    await assert.rejects(
      loadConfig(env.runtimeDir, { mossHome: other }, { homeDir: env.homeDir, paired: true }),
      err => err instanceof MossHomeError && err.code === MOSS_HOME_FIXED);

    fs.rmSync(home, { recursive: true, force: true });
    await assert.rejects(
      loadConfig(env.runtimeDir, {}, { homeDir: env.homeDir, paired: true }),
      err => err instanceof MossHomeError && err.code === MOSS_HOME_MISSING);
    assert.equal(fs.existsSync(home), false);
  } finally { fs.rmSync(env.root, { recursive: true, force: true }); }
});

test('paired node rejects a missing saved home/config and accepts the same explicit path', async () => {
  const env = await tempEnv();
  try {
    const home = path.join(env.homeDir, 'Moss');
    await loadConfig(env.runtimeDir, { mossHome: '~/Moss' }, { homeDir: env.homeDir });
    const same = await loadConfig(env.runtimeDir, { mossHome: '~/Moss' }, {
      homeDir: env.homeDir, paired: true,
    });
    assert.equal(same.mossHome, await fsp.realpath(home));

    const noConfigRuntime = path.join(env.root, 'runtime-empty');
    await fsp.mkdir(noConfigRuntime, { recursive: true });
    await assert.rejects(
      loadConfig(noConfigRuntime, {}, { homeDir: env.homeDir, paired: true }),
      err => err instanceof MossHomeError && err.code === MOSS_HOME_FIXED);

    const persisted = await loadConfig(noConfigRuntime, { mossHome: path.join(env.homeDir, 'Gone') },
      { homeDir: env.homeDir });
    fs.rmSync(persisted.mossHome, { recursive: true, force: true });
    await assert.rejects(
      loadConfig(noConfigRuntime, {}, { homeDir: env.homeDir }),
      err => err instanceof MossHomeError && err.code === MOSS_HOME_MISSING);
  } finally { fs.rmSync(env.root, { recursive: true, force: true }); }
});

test('unpaired explicit path may change config; symlinks resolve and stay inside safety rules', async () => {
  const env = await tempEnv();
  try {
    const first = path.join(env.homeDir, 'First');
    const second = path.join(env.homeDir, 'Second');
    await loadConfig(env.runtimeDir, { mossHome: first }, { homeDir: env.homeDir });
    const changed = await loadConfig(env.runtimeDir, { mossHome: second }, { homeDir: env.homeDir });
    assert.equal(changed.mossHome, await fsp.realpath(second));

    const target = path.join(env.homeDir, 'Target');
    await fsp.mkdir(target, { recursive: true });
    const link = path.join(env.homeDir, 'Link');
    await fsp.symlink(target, link);
    const linked = await loadConfig(env.runtimeDir, { mossHome: link }, { homeDir: env.homeDir });
    assert.equal(linked.mossHome, await fsp.realpath(target));

    const homeLink = path.join(env.root, 'HomeLink');
    await fsp.symlink(env.homeDir, homeLink);
    await assert.rejects(
      loadConfig(env.runtimeDir, { mossHome: homeLink }, { homeDir: env.homeDir }),
      err => err instanceof MossHomeError && err.code === MOSS_HOME_INVALID);
  } finally { fs.rmSync(env.root, { recursive: true, force: true }); }
});
