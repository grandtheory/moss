// Local self-signed CA + loopback server certificate for the spike WSS link.
// Nothing here is committed; generated certs live under the gitignored runtime dir.

import { execFileSync } from 'node:child_process'
import { chmodSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

export function ensureTls(runtimeDir) {
  const dir = join(runtimeDir, 'tls')
  mkdirSync(dir, { recursive: true })
  const caKey = join(dir, 'ca-key.pem')
  const caCert = join(dir, 'ca-cert.pem')
  const serverKey = join(dir, 'server-key.pem')
  const serverCert = join(dir, 'server-cert.pem')
  const csr = join(dir, 'server.csr')
  const ext = join(dir, 'server.ext')
  if (existsSync(caCert) && existsSync(serverCert) && existsSync(serverKey)) {
    return { dir, caCert, caKey, serverCert, serverKey }
  }
  const run = args => execFileSync('openssl', args, {
    stdio: ['ignore', 'ignore', 'pipe'],
    cwd: dir,
  })
  run(['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '2',
    '-keyout', 'ca-key.pem', '-out', 'ca-cert.pem',
    '-subj', '/CN=Moss S1 Spike Local CA',
    '-addext', 'basicConstraints=critical,CA:TRUE',
    '-addext', 'keyUsage=critical,keyCertSign,cRLSign'])
  run(['req', '-newkey', 'rsa:2048', '-nodes',
    '-keyout', 'server-key.pem', '-out', 'server.csr',
    '-subj', '/CN=127.0.0.1'])
  writeFileSync(ext, [
    'subjectAltName=IP:127.0.0.1,DNS:localhost',
    'basicConstraints=CA:FALSE',
    'keyUsage=digitalSignature,keyEncipherment',
    'extendedKeyUsage=serverAuth',
    '',
  ].join('\n'))
  run(['x509', '-req', '-in', 'server.csr', '-CA', 'ca-cert.pem', '-CAkey', 'ca-key.pem',
    '-CAcreateserial', '-out', 'server-cert.pem', '-days', '2', '-extfile', ext])
  chmodSync(caKey, 0o600)
  chmodSync(serverKey, 0o600)
  return {
    dir,
    caCert,
    caKey,
    serverCert,
    serverKey,
    caPem: readFileSync(caCert, 'utf8'),
    certPem: readFileSync(serverCert, 'utf8'),
    keyPem: readFileSync(serverKey, 'utf8'),
  }
}
