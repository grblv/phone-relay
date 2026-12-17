import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { mkdtemp, rm } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { once } from 'node:events';
import { request as httpRequest } from 'node:http';
import { createPairingReceiver } from '../../src/tailnet/server.js';
import { pairingLifetimeMs } from '../../src/tailnet/contracts.js';
import {
  BrowserPairing,
  type PairingPorts,
  type PairingRow,
} from '../../src/web/browserPairing.js';
import type { PairingView } from '../../src/web/mirroringViews.js';
import { softwarePhone, type SoftwarePhone } from './softwarePhone.js';

// Browser pairing progression against the real receiver, approved by a software phone.
const origin = 'https://skylab.example.ts.net';
const owner = 'configured-owner';
const ownerLogin = 'owner@example.com';
let directory: string;
let receiver: ReturnType<typeof createPairingReceiver>;
let endpoint: string;
let phone: SoftwarePhone;
let row: PairingRow;
let shown: PairingView[];
/** A path whose reply is lost after the receiver handled the request. */
let losing: string | undefined;
let sent: string[];

function call(path: string, data?: unknown) {
  return new Promise<{ status: number; body: ReturnType<typeof JSON.parse> }>(
    (done, fail) => {
      const request = httpRequest(
        `${endpoint}/api/mirroring${path}`,
        {
          method: data === undefined ? 'GET' : 'POST',
          headers: {
            host: new URL(origin).host,
            'tailscale-user-login': ownerLogin,
            'content-type': 'application/json',
          },
        },
        (response) => {
          const chunks: Buffer[] = [];
          response.on('data', (chunk) => chunks.push(chunk));
          response.on('end', () =>
            done({
              status: response.statusCode!,
              body: JSON.parse(Buffer.concat(chunks).toString('utf8')),
            }),
          );
          response.on('error', fail);
        },
      );
      request.on('error', fail);
      request.end(data === undefined ? undefined : JSON.stringify(data));
    },
  );
}

/** One lifetime pass's ports over an in-memory vault row and the receiver's HTTP API. */
const ports: PairingPorts = {
  load: async () => row,
  guard: async () => row,
  persist: async (profile) => {
    row = { ...row, profile };
    return profile;
  },
  session: async (_generation, profile) =>
    (await call(`/session?browserId=${profile?.browserId ?? ''}`)).body,
  send: async <T>(path: string, body?: unknown) => {
    sent.push(path);
    const response = await call(path, body);
    if (response.status !== 200 || (losing && path.startsWith(losing)))
      throw new Error('Receiver unavailable.');
    return response.body as T;
  },
  forget: async () => {
    row = { generation: row.generation + 1, profile: null };
    return { deleted: true, notified: true };
  },
  show: (view) => shown.push(view),
  unpin: (phoneEnrolled) => shown.push({ status: 'unpaired', phoneEnrolled }),
  shown: () => shown.at(-1) ?? { status: 'loading', phoneEnrolled: null },
};
const pairing = () => new BrowserPairing(owner, origin);

beforeEach(async () => {
  vi.useFakeTimers({
    toFake: ['Date'],
    now: Date.parse('2026-12-05T12:00:00Z'),
  });
  directory = await mkdtemp(join(resolve('/tmp'), 'pairing-progression-'));
  receiver = createPairingReceiver(
    {
      origin,
      ownerId: owner,
      ownerLogin,
      databaseFile: join(directory, 'receiver.sqlite'),
      webDirectory: resolve('src/web/dist'),
    },
    { now: () => Date.now() },
  );
  receiver.server.listen(0, '127.0.0.1');
  await once(receiver.server, 'listening');
  const address = receiver.server.address();
  if (!address || typeof address === 'string')
    throw new Error('Test receiver did not start');
  endpoint = `http://127.0.0.1:${address.port}`;
  phone = await softwarePhone({ origin, owner }, () => receiver.store);
  await call('/enroll', await phone.enroll(receiver.store.issueEnrollment()));
  row = { generation: 0, profile: null };
  shown = [];
  losing = undefined;
  sent = [];
});
afterEach(async () => {
  vi.useRealTimers();
  const closed = once(receiver.server, 'close');
  receiver.server.close();
  receiver.server.closeAllConnections();
  await closed;
  await rm(directory, { recursive: true, force: true });
});

test('a started pass shows a QR, and the pass after the phone approves it pairs the browser', async () => {
  await pairing().advance(ports, true);
  const { code } = shown.at(-1)!;
  expect(shown.at(-1)).toMatchObject({
    status: 'pending',
    phoneEnrolled: true,
  });
  expect((await call('/approvals', await phone.approve(code!))).status).toBe(
    200,
  );

  await pairing().advance(ports, false);
  // The phone gave no name, so the browser shows only the start of its ID.
  expect(shown.at(-1)).toEqual({
    status: 'paired',
    phoneEnrolled: true,
    browser: { shortId: code!.browserId.slice(0, 8) },
  });
  expect(row.profile).toMatchObject({
    phoneKey: phone.key,
    installation: phone.installation,
  });
  expect(receiver.store.recipients()).toHaveLength(1);
});

test('a timer tick hides a QR past its lifetime and forgets it without asking the receiver', async () => {
  await pairing().advance(ports, true);
  sent = [];
  vi.setSystemTime(Date.now() + pairingLifetimeMs);
  await pairing().expire(ports);
  expect(shown.slice(-2)).toEqual([
    {
      status: 'unavailable',
      phoneEnrolled: true,
      error:
        'QR expired. A completed pairing recovers by itself; otherwise forget and pair again.',
    },
    {
      status: 'unpaired',
      phoneEnrolled: true,
      error: 'Pairing expired or was cancelled. Create a fresh QR.',
    },
  ]);
  expect(row.profile).toBeNull();
  expect(sent).toEqual([]);
});

test('a lost confirmation reply is recovered on a later pass, even after the QR expires', async () => {
  await pairing().advance(ports, true);
  const { code } = shown.at(-1)!;
  await call('/approvals', await phone.approve(code!));
  losing = '/confirmations';
  await expect(pairing().advance(ports, false)).rejects.toThrow();
  expect(row.profile).toMatchObject({ confirmationStarted: true });

  vi.setSystemTime(Date.now() + pairingLifetimeMs);
  expect(pairing().failed(row.profile, true).error).toMatch(/^QR expired/);
  await pairing().expire(ports);
  expect(row.profile).toMatchObject({ confirmationStarted: true });
  losing = undefined;
  await pairing().advance(ports, false);
  // The phone gave no name, so the browser shows only the start of its ID.
  expect(shown.at(-1)).toEqual({
    status: 'paired',
    phoneEnrolled: true,
    browser: { shortId: code!.browserId.slice(0, 8) },
  });
  expect(row.profile).toMatchObject({ phoneKey: phone.key });
});

test('a cancelled request is forgotten on the next pass', async () => {
  await pairing().advance(ports, true);
  const { code } = shown.at(-1)!;
  expect((await call(`/pairings/${code!.requestId}/cancel`, {})).status).toBe(
    200,
  );
  await pairing().advance(ports, false);
  expect(shown.at(-1)).toMatchObject({ status: 'unpaired' });
  expect(row.profile).toBeNull();
});

test('a pending request for a phone that was since replaced fails the pass', async () => {
  await pairing().advance(ports, true);
  const replacement = await softwarePhone(
    { origin, owner },
    () => receiver.store,
  );
  await call(
    '/enroll',
    await replacement.enroll(
      receiver.store.issueEnrollment(phone.installation),
    ),
  );
  await expect(pairing().advance(ports, false)).rejects.toThrow(
    'Phone replaced.',
  );
});
