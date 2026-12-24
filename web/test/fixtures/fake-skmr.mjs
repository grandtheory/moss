#!/usr/bin/env node
// Test double for `skmr`. The scenario comes from $HOME/fake-scenario:
// ok | empty | exit4 | timeout | version-mismatch | too-large
// The argv is appended to $HOME/fake-argv.log.
//
// Reading $HOME instead of a test-only env var keeps the production CLI
// environment whitelist honest: the Host must not pass arbitrary variables
// through to skmr.

import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

const home = process.env.HOME || process.cwd()
const args = process.argv.slice(2)
let scenario = 'ok'
try {
  scenario = readFileSync(join(home, 'fake-scenario'), 'utf8').trim() || 'ok'
} catch {
  // default scenario
}
function log(name, line) {
  try {
    appendFileSync(join(home, name), line)
  } catch {
    // 沙箱里 HOME 可能不可写（bash 的 workspace-write）；测试替身不应因此失败。
  }
}
log('fake-argv.log', `${JSON.stringify(args)}\n`)
log('fake-env.jsonl', `${JSON.stringify({
  home: process.env.HOME ?? null,
  key: process.env.SKILLMASTER_API_KEY ?? null,
  controlToken: process.env.MOSS_WEB_CONTROL_TOKEN ?? null,
  xiaomiKey: process.env.XIAOMI_API_KEY ?? null,
  autoUpdate: process.env.SKILLMASTER_AUTO_UPDATE ?? null,
  report: process.env.SKILLMASTER_REPORT ?? null,
})}\n`)

if (scenario === 'exit4') {
  process.stderr.write('credential unavailable\n')
  process.exit(4)
}
if (scenario === 'timeout') {
  setTimeout(() => {}, 60_000)
} else if (args[0] === 'skills' && args[1] === 'search') {
  if (scenario === 'empty') {
    process.stdout.write('（要换说法再查：加 --exclude 带上这次给过的地址，重复的不再占上下文。）\n')
    process.exit(0)
  }
  const lines = [
    '（要换说法再查：加 --exclude 带上这次给过的地址，重复的不再占上下文。）',
    'lijinzhao/code-dev-sop',
    '    通用项目开发 SOP：先确认 .dev-sop 里的开发规范与审计标准在、没过期，再过开工三问与检查点。',
    'lijinzhao/博主筛选评估',
    '    内容与搜索规模化：按账号表现筛选内容与账号。',
  ]
  if (scenario === 'public-fill') {
    lines.push(
      '（以下 2 条来自公开库，补齐这次搜索。）',
      'public/awesome-skill',
      '    公开库里的技能。',
      'public/another-skill',
      '    另一个公开库技能。',
    )
  }
  if (scenario === 'show-fails') {
    lines.push(
      'public/broken-skill',
      '    这个地址的 show 会失败。',
    )
  }
  lines.push('')
  process.stdout.write(lines.join('\n'))
  process.exit(0)
} else if (args[0] === 'skill' && args[1] === 'show') {
  const address = args[2]
  if (scenario === 'show-fails' && address.startsWith('public/')) {
    process.stderr.write('public skill needs join\n')
    process.exit(1)
  }
  const version = scenario === 'digest'
    ? 'sha256:0123456789abcdef'
    : address.includes('博主筛选评估') ? '1.0.0' : '1.3.0'
  process.stdout.write([
    address,
    `  ${address.includes('博主筛选评估') ? '内容与搜索规模化：按账号表现筛选内容与账号。' : '通用项目开发 SOP。'}`,
    `  版本：${version}`,
    '  使用：还没有人用过',
    '',
  ].join('\n'))
  process.exit(0)
} else if (args[0] === 'skill' && args[1] === 'invoke') {
  const pinned = args[2] || ''
  const version = scenario === 'version-mismatch' ? '9.9.9'
    : scenario === 'digest' ? 'sha256:0123456789abcdef'
      : (pinned.split('@')[1] || '1.3.0')
  const address = pinned.split('@')[0]
  const offsetIndex = args.indexOf('--offset')
  const offset = offsetIndex >= 0 ? Number(args[offsetIndex + 1]) : 1
  const header = [
    '---',
    `address: ${address}`,
    `version: ${version}`,
    'access: admin',
    'permissions:',
    '  read files: invoke, read, cat, head, tail',
    '---',
    '',
  ]
  if (scenario === 'truncated' && offset === 1) {
    process.stdout.write([
      ...header,
      '# 分片技能',
      '第一段。',
      '',
      '（共 4 行，已显示到第 2 行。继续取：skmr skill invoke public/multi@1.0.0 --offset 3）',
      '',
    ].join('\n'))
    process.exit(0)
  }
  if (scenario === 'truncated') {
    process.stdout.write([...header, '第二段。', ''].join('\n'))
    process.exit(0)
  }
  process.stdout.write([
    ...header,
    `# ${address.includes('博主筛选评估') ? '博主筛选评估' : '项目开发 SOP'}`,
    '',
    '这是测试用的技能正文。',
    '',
  ].join('\n'))
  process.exit(0)
} else if (args[0] === 'skill' && args[1] === 'get') {
  if (scenario === 'too-large') {
    process.stderr.write('version is too large for one directory\n')
    process.exit(1)
  }
  const at = args.indexOf('--into')
  const into = at >= 0 ? args[at + 1] : ''
  if (into === '') {
    process.stderr.write('missing --into\n')
    process.exit(2)
  }
  mkdirSync(join(into, 'references'), { recursive: true })
  writeFileSync(join(into, 'SKILL.md'), '# 缓存里的正文\n')
  writeFileSync(join(into, 'references', 'x.md'), 'resource fixture\n')
  process.stdout.write(`wrote ${into}\n`)
  process.exit(0)
} else {
  process.stderr.write(`unsupported fake-skmr command: ${args.join(' ')}\n`)
  process.exit(2)
}
