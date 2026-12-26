import { expect, test, vi } from 'vitest';
import { protocol } from '../../src/tailnet/contracts.js';
import {
  newBrowserIdentity,
  type PairedBrowser,
} from '../../src/web/mirroringPairing.js';
import {
  MirroringLifetime,
  type NotificationView,
} from '../../src/web/mirroringLifetime.js';
import { MirroringAuthorizationError } from '../../src/web/mirroringRequest.js';
import { softwarePhone } from './softwarePhone.js';

const where = { owner: 'owner', origin: 'https://receiver.example.ts.net' };

const base64 = (bytes: Uint8Array) => Buffer.from(bytes).toString('base64');
/** A PNG signature and IHDR chunk declaring the given size, padded to `length` bytes. */
function pngHeader(width: number, height: number, length = 33) {
  const bytes = new Uint8Array(length);
  bytes.set([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const view = new DataView(bytes.buffer);
  view.setUint32(8, 13);
  bytes.set(new TextEncoder().encode('IHDR'), 12);
  view.setUint32(16, width);
  view.setUint32(20, height);
  bytes.set([8, 6, 0, 0, 0], 24);
  return bytes;
}
const svgIcon = new TextEncoder().encode(
  '<svg xmlns="http://www.w3.org/2000/svg" width="48" height="48"><script>alert(1)</script></svg>',
);
const webpIcon = new Uint8Array([
  ...new TextEncoder().encode('RIFF'),
  0x1a,
  0,
  0,
  0,
  ...new TextEncoder().encode('WEBPVP8L'),
  ...new Uint8Array(18),
]);

test('a late first-sync result cannot show pending after another tab accepted an eligible replay head', async () => {
  const phone = await softwarePhone(where);
  const identity = await newBrowserIdentity(where.owner, where.origin);
  let profile: PairedBrowser = {
    ...identity,
    installation: phone.installation,
    approvalEpoch: 4,
    phoneKey: phone.key,
  };
  const scope = {
    protocol,
    owner: profile.owner,
    origin: profile.origin,
    installation: phone.installation,
  };
  const sign = async (epoch: number, revision: number) =>
    (await phone.publish([], [], { epoch, revision, state: 'stopped' }))
      .snapshot.jws;
  const previous = await sign(3, 22);
  const eligible = await sign(4, 23);
  const vault = {
    load: async () => ({ generation: 0, profile }),
    save: async (_owner: string, _generation: number, next: PairedBrowser) => {
      profile = next;
      return true;
    },
    forget: async () => {
      throw new Error('No forget in this two-lifetime regression');
    },
    announceRevocation: () => {},
    onChange: () => () => {},
  };
  let entered!: () => void;
  let release!: () => void;
  const fetching = new Promise<void>((resolve) => {
    entered = resolve;
  });
  const held = new Promise<void>((resolve) => {
    release = resolve;
  });
  const client = (waiting: boolean) =>
    new MirroringLifetime(
      profile.owner,
      profile.origin,
      () => vault,
      async <T>(path: string): Promise<T> => {
        if (path.startsWith('/session'))
          return {
            ...scope,
            phone: {
              installation: phone.installation,
              publicKey: profile.phoneKey,
              epoch: 4,
              sequence: 4,
            },
            recipients: [
              { browserId: profile.browserId, publicKey: profile.publicKey },
            ],
          } as T;
        expect(path).toMatch(/^\/snapshots\?/);
        if (waiting) {
          entered();
          await held;
        }
        return {
          snapshot: { jws: waiting ? previous : eligible, acceptedAt: 1000 },
          serverNow: 2000,
          revision: waiting ? 22 : 23,
        } as T;
      },
      () => true,
    );
  const waiting = client(true);
  const accepted = client(false);
  const late = waiting.check();
  try {
    await fetching;
    await accepted.check();
    expect(accepted.getSnapshot().notifications.status).toBe('stopped');
    expect(profile.notificationReplay?.revision).toBe(23);
    const replay = profile.notificationReplay;
    release();
    await late;
    expect(waiting.getSnapshot().notifications.status).toBe('unavailable');
    expect(profile.notificationReplay).toEqual(replay);
  } finally {
    release();
    await late;
    waiting.close();
    accepted.close();
  }
});

test('a newly paired browser awaits its first eligible snapshot instead of failing on the previous recipient epoch', async () => {
  const phone = await softwarePhone(where);
  const identity = await newBrowserIdentity(where.owner, where.origin);
  let profile: PairedBrowser = {
    ...identity,
    installation: phone.installation,
    approvalEpoch: 4,
    phoneKey: phone.key,
  };
  const scope = {
    protocol,
    owner: profile.owner,
    origin: profile.origin,
    installation: phone.installation,
  };
  const manifest = async (fields: Record<string, unknown>) =>
    (await phone.publish([], [], fields)).snapshot.jws;
  const previous = await manifest({
    epoch: 3,
    revision: 22,
    state: 'stopped',
    records: [],
  });
  let snapshot = previous;
  let revision = 22;
  let saves = 0;
  const client = new MirroringLifetime(
    profile.owner,
    profile.origin,
    () => ({
      load: async () => ({ generation: 0, profile }),
      save: async (
        _owner: string,
        _generation: number,
        next: PairedBrowser,
      ) => {
        saves++;
        profile = next;
        return true;
      },
      forget: async () => {
        throw new Error('This fixture never forgets its pairing');
      },
      announceRevocation: () => {},
      onChange: () => () => {},
    }),
    async <T>(path: string): Promise<T> => {
      if (path.startsWith('/session'))
        return {
          ...scope,
          phone: {
            installation: phone.installation,
            publicKey: profile.phoneKey,
            epoch: 4,
            sequence: 4,
          },
          recipients: [
            { browserId: profile.browserId, publicKey: profile.publicKey },
          ],
        } as T;
      expect(path).toMatch(/^\/snapshots\?/);
      return {
        snapshot: { jws: snapshot, acceptedAt: 1000 },
        serverNow: 2000,
        revision,
      } as T;
    },
    () => true,
  );
  try {
    await client.check();
    expect(client.getSnapshot().pairing.status).toBe('paired');
    expect(client.getSnapshot().notifications).toEqual({
      status: 'pending',
      records: [],
    });
    expect(saves).toBe(0);
    expect(profile.notificationReplay).toBeUndefined();
    snapshot = await manifest({
      epoch: 3,
      revision: 21,
      state: 'synced',
      records: [{ id: 'old-record', hash: '0'.repeat(64) }],
    });
    revision = 21;
    await client.check();
    expect(client.getSnapshot().notifications).toEqual({
      status: 'pending',
      records: [],
    });
    expect(saves).toBe(0);
    snapshot = previous.split('.').slice(0, 2).join('.') + '.' + 'A'.repeat(86);
    revision = 22;
    await client.check();
    expect(client.getSnapshot().notifications.status).toBe('unavailable');
    expect(saves).toBe(0);
    snapshot = await manifest({
      epoch: 4,
      revision: 23,
      state: 'stopped',
      records: [],
    });
    revision = 23;
    await client.check();
    expect(client.getSnapshot().notifications.status).toBe('stopped');
    expect(profile.notificationReplay?.revision).toBe(23);
    const replay = profile.notificationReplay;
    snapshot = previous;
    revision = 22;
    await client.check();
    expect(client.getSnapshot().notifications.status).toBe('unavailable');
    expect(profile.notificationReplay).toEqual(replay);
    expect(saves).toBe(1);
  } finally {
    client.close();
  }
});

test('observed pinned-browser revocation fences an already-running real decryption', async () => {
  const phone = await softwarePhone(where);
  const identity = await newBrowserIdentity(where.owner, where.origin);
  const profile: PairedBrowser = {
    ...identity,
    installation: phone.installation,
    phoneKey: phone.key,
  };
  const scope = {
    protocol,
    owner: profile.owner,
    origin: profile.origin,
    installation: phone.installation,
    epoch: 1,
    revision: 1,
  };
  const publication = await phone.publish(
    [
      {
        id: 'record',
        appName: 'Synthetic',
        title: 'Private fixture',
        body: 'Never restore after revocation',
        notificationTime: 1,
        truncated: false,
      },
    ],
    [profile],
    { epoch: 1, revision: 1 },
  );
  const record = publication.records[0]!.jws;
  const snapshot = publication.snapshot.jws;
  let recipients = [
    { browserId: profile.browserId, publicKey: profile.publicKey },
  ];
  let saved = profile;
  const vault = {
    load: async () => ({ generation: 0, profile: saved }),
    save: async (_owner: string, _generation: number, next: PairedBrowser) => {
      saved = next;
      return true;
    },
    forget: async () => {
      throw new Error('No local forget in this regression');
    },
    announceRevocation: () => {},
    onChange: () => () => {},
  };
  let entered!: () => void;
  let release!: () => void;
  const decrypting = new Promise<void>((resolve) => {
    entered = resolve;
  });
  const held = new Promise<void>((resolve) => {
    release = resolve;
  });
  const decrypt = crypto.subtle.decrypt.bind(crypto.subtle);
  const gate = vi
    .spyOn(crypto.subtle, 'decrypt')
    .mockImplementation(async (...args) => {
      const plaintext = await decrypt(...args);
      entered();
      await held;
      return plaintext;
    });
  const owner = new MirroringLifetime(
    profile.owner,
    profile.origin,
    () => vault,
    async <T>(path: string): Promise<T> => {
      if (path.startsWith('/session'))
        return {
          ...scope,
          phone: {
            installation: phone.installation,
            publicKey: profile.phoneKey,
          },
          recipients,
        } as T;
      return (
        path.startsWith('/snapshots')
          ? {
              snapshot: { jws: snapshot, acceptedAt: 1 },
              serverNow: 2,
              revision: 1,
            }
          : { jws: record }
      ) as T;
    },
    () => true,
  );
  const late = owner.check();
  try {
    await decrypting;
    recipients = [];
    await owner.check();
    expect(owner.getSnapshot().notifications.status).toBe('unpaired');
    release();
    await late;
    expect(owner.getSnapshot().notifications).toEqual({
      status: 'unpaired',
      records: [],
    });
  } finally {
    release();
    await late;
    owner.close();
    gate.mockRestore();
  }
});

test('verified browser snapshots replace updates, remove records and persist replay metadata but never plaintext', async () => {
  const phone = await softwarePhone(where);
  const identity = await newBrowserIdentity(where.owner, where.origin);
  let profile: PairedBrowser = {
    ...identity,
    installation: phone.installation,
    phoneKey: phone.key,
  };
  let response: unknown;
  let recordJws = '';
  const vault = {
    load: async () => ({ generation: 0, profile }),
    save: async (_owner: string, _generation: number, next: PairedBrowser) => {
      profile = next;
      return true;
    },
    announceRevocation: () => {},
    onChange: () => () => {},
    forget: async () => {
      throw new Error('Forget is exercised at the lifetime/storage seams');
    },
  };
  const views: NotificationView[] = [];
  let authorized = true;
  const transport = {
    delayed: undefined as Promise<void> | undefined,
    authorizationFailure: false,
    networkFailure: false,
  };
  const requests: string[] = [];
  const client = new MirroringLifetime(
    'owner',
    identity.origin,
    () => vault,
    async <T>(path: string): Promise<T> => {
      requests.push(path);
      if (transport.authorizationFailure)
        throw new MirroringAuthorizationError();
      if (transport.networkFailure)
        throw new TypeError('Synthetic network loss');
      if (path.startsWith('/session'))
        return {
          protocol,
          origin: identity.origin,
          owner: 'owner',
          phone: {
            installation: phone.installation,
            publicKey: profile.phoneKey,
          },
          recipients: [
            { browserId: profile.browserId, publicKey: profile.publicKey },
          ],
        } as T;
      if (path.startsWith('/snapshots')) await transport.delayed;
      return (
        path.startsWith('/snapshots') ? response : { jws: recordJws }
      ) as T;
    },
    () => authorized,
  );
  client.subscribe(() => views.push(client.getSnapshot().notifications));
  async function publish(
    revision: number,
    body: string | null,
    override: Record<string, unknown> = {},
    state: 'synced' | 'stopped' | 'setup-required' = 'synced',
  ) {
    const publication = await phone.publish(
      body === null
        ? []
        : [
            {
              id: 'opaque',
              appName: 'Synthetic',
              title: 'Title',
              body,
              notificationTime: 42,
              truncated: false,
              ...override,
              recordId: 'opaque',
            },
          ],
      [profile],
      { epoch: 1, revision, state },
    );
    recordJws = publication.records[0]?.jws ?? recordJws;
    response = {
      snapshot: {
        jws: publication.snapshot.jws,
        acceptedAt: 1000 + revision,
      },
      revision,
      serverNow: 2000,
    };
  }
  await publish(1, 'Private first');
  await client.check();
  expect(views.at(-1)).toMatchObject({
    status: 'synced',
    acceptedAt: 1001,
    records: [{ id: 'opaque', body: 'Private first' }],
  });
  expect(views.at(-1)?.records[0]).not.toHaveProperty('appIcon');
  expect(JSON.stringify(profile)).not.toContain('Private first');
  requests.length = 0;
  await client.check();
  expect(views.at(-1)).toMatchObject({
    status: 'synced',
    acceptedAt: 1001,
    records: [{ id: 'opaque', body: 'Private first' }],
  });
  expect(requests.filter((path) => path.startsWith('/session'))).toHaveLength(
    1,
  );
  expect(
    requests.filter((path) => path.startsWith('/snapshots?')),
  ).toHaveLength(1);
  expect(requests.filter((path) => path.startsWith('/records/'))).toHaveLength(
    0,
  );
  expect(profile.notificationReplay?.acceptedAt).toBe(1001);
  expect(JSON.stringify(profile)).not.toContain('Private first');
  transport.networkFailure = true;
  await client.check();
  expect(views.at(-1)).toMatchObject({
    status: 'unavailable',
    acceptedAt: 1001,
    records: [{ id: 'opaque', body: 'Private first' }],
  });
  transport.networkFailure = false;
  await client.check();
  expect(views.at(-1)).toMatchObject({ status: 'synced', acceptedAt: 1001 });
  const otherBrowser = {
    appName: '',
    title: '',
    body: '',
    pushedText: true,
    otherBrowser: true,
  };
  for (const override of [
    { appId: 42 },
    { appId: 'a'.repeat(101) },
    { groupId: { private: true } },
    { groupId: 'unsafe/key' },
    { groupSummary: 'yes' },
    { groupSummary: true },
    { owner: 'other' },
    { installation: 'other' },
    { id: 'other' },
    { revision: 9 },
    { epoch: 9 },
    { notificationTime: Number.MAX_SAFE_INTEGER },
    { expandedText: '😀'.repeat(16_000) },
    { expandedTitle: '😀'.repeat(16_000) },
    { summaryText: '😀'.repeat(16_000) },
    { lines: ['😀'.repeat(16_000)] },
    { pushedText: 'yes' },
    { ...otherBrowser, otherBrowser: 'yes' },
    { ...otherBrowser, pushedText: undefined },
    { ...otherBrowser, body: 'Not for this browser' },
    { ...otherBrowser, lines: ['Not for this browser'] },
    { ...otherBrowser, appIcon: base64(pngHeader(48, 48)) },
    { appIcon: 42 },
    { appIcon: '' },
    { appIcon: 'not base64!' },
    { appIcon: base64(svgIcon) },
    { appIcon: base64(webpIcon) },
    { appIcon: base64(pngHeader(97, 48)) },
    { appIcon: base64(pngHeader(48, 0)) },
    { appIcon: base64(pngHeader(48, 48, 8_193)) },
  ]) {
    await publish(2, 'Never display', override);
    await client.check();
    expect(views.at(-1)?.status).toBe('unavailable');
    expect(views.at(-1)?.records.map((record) => record.body)).toEqual([
      'Private first',
    ]);
  }
  transport.authorizationFailure = true;
  await client.check();
  expect(views.at(-1)).toEqual({
    status: 'authorization-required',
    records: [],
  });
  transport.authorizationFailure = false;
  const icon = base64(pngHeader(48, 48, 8_192));
  await publish(2, 'Private update', { appIcon: icon, pushedText: true });
  await client.check();
  expect(views.at(-1)?.records.map((record) => record.body)).toEqual([
    'Private update',
  ]);
  expect(views.at(-1)?.records[0]).toMatchObject({
    appIcon: icon,
    pushedText: true,
  });
  await publish(3, '', otherBrowser);
  await client.check();
  expect(views.at(-1)).toMatchObject({
    status: 'synced',
    records: [{ id: 'opaque', body: '', otherBrowser: true }],
  });
  await publish(4, null);
  await client.check();
  expect(views.at(-1)).toMatchObject({
    status: 'synced',
    records: [],
    acceptedAt: 1004,
  });
  await publish(1, 'Replay');
  await client.check();
  expect(views.at(-1)?.status).toBe('unavailable');
  await publish(5, 'Before stop');
  await client.check();
  for (const [revision, state] of [
    [6, 'stopped'],
    [7, 'setup-required'],
  ] as const) {
    await publish(revision, null, {}, state);
    await client.check();
    expect(views.at(-1)).toMatchObject({ status: state, records: [] });
    expect(views.at(-1)?.acceptedAt).toBeUndefined();
    transport.networkFailure = true;
    await client.check();
    expect(views.at(-1)).toMatchObject({ status: 'unavailable', records: [] });
    transport.networkFailure = false;
  }
  await publish(8, 'Late plaintext');
  let release!: () => void;
  transport.delayed = new Promise<void>((resolve) => {
    release = resolve;
  });
  const late = client.check();
  await new Promise<void>((resolve) => setImmediate(resolve));
  authorized = false;
  client.close();
  const count = views.length;
  release();
  await late;
  expect(views).toHaveLength(count);
});
