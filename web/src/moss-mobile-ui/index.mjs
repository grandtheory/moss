/**
 * Profile entry for the vendored dsh-web-mobile 3.3.6.
 *
 * The Host half lives in ./lib/index.js; the browser half is discovered from
 * package.json's `dsh.client` declaration and served from ./lib/client.js.
 * Moss-specific adaptation stays in @moss/workbench-client, not here.
 */
export * from './lib/index.js'
