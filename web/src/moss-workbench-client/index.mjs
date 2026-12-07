// Host half of the Moss workbench client package.
//
// It has no Host behavior: the Remote and the runtime observations live in
// `moss-runtime-plugin`, while this package exists so DSH's client-module scan
// finds the browser bundle declared by package.json `dsh.client`.

export const name = 'moss-workbench-client'

export function apply() {}
