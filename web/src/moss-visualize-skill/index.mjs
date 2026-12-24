/**
 * Moss-owned `visualize` skill.
 *
 * The `@nagi-ovo/dsh-visualize` package registers its own bundled `visualize`
 * skill at rank 600. This provider registers the same name at rank 250, so the
 * registry picks the Moss contract instead: static-first, no Mermaid fallback,
 * no mandatory design-document reading, and no interaction-first bias. The tool
 * itself, card renderer, sandbox, lint, and card store stay with the plugin.
 */

import { readFile } from 'node:fs/promises'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

export const name = 'moss-visualize-skill'
export const inject = ['skills']

const BODY_PATH = join(dirname(fileURLToPath(import.meta.url)), 'visualize-skill.md')
const RESOURCE_DIR = dirname(BODY_PATH)
const PROVIDER_NAME = 'moss-visualize'
const RANK_ABOVE_BUNDLED = 250

const CANDIDATE = Object.freeze({
  name: 'visualize',
  description:
    'Moss 的卡片作者契约：静态优先、fragment 规则、体积上限、主题变量、'
    + '图片引用和 update；第一次调用 visualize 前加载。',
  invocation: { modelInvocable: true, userInvocable: true },
  provider: PROVIDER_NAME,
  source: 'runtime',
  resourceBase: { kind: 'directory', path: RESOURCE_DIR },
  rank: RANK_ABOVE_BUNDLED,
  locator: BODY_PATH,
})

export function apply(ctx) {
  ctx.skills.registerProvider(() => ({
    name: PROVIDER_NAME,
    list: () => Promise.resolve([CANDIDATE]),
    async get() {
      return {
        name: CANDIDATE.name,
        description: CANDIDATE.description,
        invocation: CANDIDATE.invocation,
        provider: CANDIDATE.provider,
        source: CANDIDATE.source,
        resourceBase: CANDIDATE.resourceBase,
        content: await readFile(BODY_PATH, 'utf8'),
      }
    },
  }))
}
