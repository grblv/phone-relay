import { execFile } from 'node:child_process';
import { once } from 'node:events';
import { chmod, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import type { AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { promisify } from 'node:util';
import { expect, onTestFinished, test } from 'vitest';

/** What `status` on the receiver's host says about a receiver that answers this host's own login with `session`. */
async function ownerSessionCheck(session: number) {
  const directory = await mkdtemp(join(tmpdir(), 'deploy-checks-'));
  onTestFinished(() => rm(directory, { recursive: true }));
  // The host's service manager and container engine play no part in the check.
  await mkdir(join(directory, 'bin'));
  for (const command of ['podman', 'systemctl', 'loginctl']) {
    await writeFile(join(directory, 'bin', command), '#!/bin/sh\n');
    await chmod(join(directory, 'bin', command), 0o755);
  }
  const receiver = createServer((request, response) => {
    response.statusCode = request.url!.startsWith('/api/mirroring/session')
      ? session
      : 200;
    response.end();
  });
  receiver.listen(0, '127.0.0.1');
  await once(receiver, 'listening');
  onTestFinished(() => void receiver.close());
  const { stdout } = await promisify(execFile)(
    'bash',
    ['src/tailnet/deploy/remote.sh', 'status'],
    {
      env: {
        PATH: `${join(directory, 'bin')}:${process.env.PATH}`,
        HOME: directory,
        RECEIVER_DATA_DIR: join(directory, 'data'),
        RECEIVER_ORIGIN: `http://127.0.0.1:${(receiver.address() as AddressInfo).port}`,
        RECEIVER_PORT: '3000',
        RECEIVER_SMOKE_PORT: '3100',
        RECEIVER_UNIT: 'phone-relay-test',
      },
    },
  );
  return stdout.split('\n').find((line) => line.includes('-session '));
}

test("a deploy check passes only when the receiver accepts the host's own login", async () => {
  expect(await ownerSessionCheck(200)).toBe('check owner-session ok');
  for (const refused of [401, 403])
    expect(await ownerSessionCheck(refused)).toBe(
      `check owner-session FAIL expected 200 got ${refused}`,
    );
});
