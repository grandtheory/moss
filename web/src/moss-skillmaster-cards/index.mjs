/**
 * Host half of the SkillMaster CLI cards.
 *
 * The cards are rendered by the browser bundle (`./client.js`) from `tool/call`
 * events whose bash command is an `skmr` search or invoke. This module exists
 * so the profile mounts the package as an ordinary DSH plugin and the client
 * scan finds `dsh.client` in package.json.
 */
export const name = 'moss-skillmaster-cards'

export function apply() {
  // No Host-side service: the card reads the command text the model already ran.
}
