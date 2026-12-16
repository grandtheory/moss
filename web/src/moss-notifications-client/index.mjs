// Host half of the Moss Android notifications settings package.
//
// The settings section and standalone presence reporter live in `client.js`;
// this module exists so DSH's client-module scan finds `dsh.client` in
// package.json and the profile can mount it as an ordinary plugin.

export const name = 'moss-notifications-client'

export function apply() {}
