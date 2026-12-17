import { open, readFile, rm } from 'node:fs/promises';
import { join, dirname } from 'node:path';
import { PairingStore } from './pairingStore.js';
import { privateOrigin } from './validation.js';
import type { ReceiverConfig } from './server.js';
import QRCode from 'qrcode';

// Local host administration only. Never exposes an HTTP provisioning operation.
process.umask(0o077);
const configFile = process.argv[2];
if (!configFile)
  throw new Error(
    'Usage: node lib/provision.js /private/config.json [current-installation-id]',
  );
const config = JSON.parse(await readFile(configFile, 'utf8')) as ReceiverConfig;
const store = new PairingStore(
  config.databaseFile,
  privateOrigin(config.origin),
  config.ownerId,
);
const [codeFile, qrFile] = ['enrollment-code.json', 'enrollment-code.png'].map(
  (name) => join(dirname(configFile), name),
) as [string, string];
const reserved: string[] = [];
try {
  // Reserve the output before invalidating any previous enrollment authority.
  const output = await open(codeFile, 'wx', 0o600);
  reserved.push(codeFile);
  try {
    const qr = await open(qrFile, 'wx', 0o600);
    reserved.push(qrFile);
    try {
      const code = store.issueEnrollment(process.argv[3]);
      // Both files contain bootstrap authority. Keep local/private; never serve them.
      await output.writeFile(JSON.stringify(code));
      await output.sync();
      await qr.writeFile(
        await QRCode.toBuffer(JSON.stringify(code), {
          errorCorrectionLevel: 'M',
          width: 800,
          margin: 4,
        }),
      );
      await qr.sync();
    } finally {
      await qr.close();
    }
  } finally {
    await output.close();
  }
} catch (error) {
  // Remove only files this run reserved: empty or partial outputs would block the
  // next run, and a partial code is useless once a new one is issued.
  await Promise.all(reserved.map((file) => rm(file, { force: true })));
  throw error;
} finally {
  store.close();
}
