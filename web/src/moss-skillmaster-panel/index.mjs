/**
 * Host half of the SkillMaster sidebar panel.
 *
 * The panel itself is the browser bundle (`./client.js`); this module exists so
 * the profile can mount the package as an ordinary DSH plugin and the client
 * scan can discover `dsh.client` in package.json.
 */
export const name = 'moss-skillmaster-panel'

export function apply() {
  // The panel talks to the console directly; no Host-side service.
}
