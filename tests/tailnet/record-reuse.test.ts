import { expect, test, vi } from 'vitest';
import { CompactEncrypt, importJWK } from 'jose';
import {
  notificationLimits,
  protocol,
  type NotificationManifest,
  type SnapshotResponse,
} from '../../src/tailnet/contracts.js';
import {
  bindingCommitment,
  newBrowserIdentity,
  type PairedBrowser,
} from '../../src/web/mirroringPairing.js';
import { MirroringLifetime } from '../../src/web/mirroringLifetime.js';
import { MirroringAuthorizationError } from '../../src/web/mirroringRequest.js';
import { softwarePhone } from './softwarePhone.js';

async function fixture() {
  const identity = await newBrowserIdentity(
    'owner',
    'https://receiver.example.ts.net',
  );
  const phone = await softwarePhone(identity);
  const state = {
    profile: {
      ...identity,
      installation: phone.installation,
      approvalEpoch: 1,
      phoneKey: phone.key,
    } as PairedBrowser,
    generation: 0,
    authorized: true,
    recipient: true,
    networkFailure: false,
    authorizationFailure: false,
    saveFailure: false,
    storageFailure: false,
    beforeSave: undefined as (() => Promise<void>) | undefined,
    response: {} as SnapshotResponse,
    beforeRecord: undefined as ((id: string) => Promise<void>) | undefined,
  };
  const scope = {
    protocol,
    owner: identity.owner,
    origin: identity.origin,
    installation: phone.installation,
  };
  const encrypt = async (value: unknown) => [
    {
      browserId: identity.browserId,
      jwe: await new CompactEncrypt(
        new TextEncoder().encode(JSON.stringify(value)),
      )
        .setProtectedHeader({
          alg: 'ECDH-ES+A128KW',
          enc: 'A128GCM',
          kid: identity.browserId,
        })
        .encrypt(await importJWK(identity.publicKey, 'ECDH-ES+A128KW')),
    },
  ];
  const records = new Map<string, string>();
  const record = async (
    id: string,
    revision: number,
    body: string,
    epoch = 1,
  ) => {
    const { records: built } = await phone.publish(
      [
        {
          id,
          appName: 'Synthetic',
          title: 'Title',
          body,
          notificationTime: 1,
          truncated: false,
        },
      ],
      [identity],
      { revision, epoch },
    );
    const jws = built[0]!.jws;
    records.set(id, jws);
    return { id, revision, hash: await bindingCommitment(jws) };
  };
  const publish = async (
    revision: number,
    references: NotificationManifest['records'],
    overrides: Partial<NotificationManifest> = {},
    acceptedAt = 1000 + revision,
  ) => {
    state.response = {
      revision,
      serverNow: 2000,
      snapshot: {
        acceptedAt,
        jws: (
          await phone.publish([], [], {
            revision,
            epoch: 1,
            records: references,
            ...overrides,
          })
        ).snapshot.jws,
      },
    };
  };
  const vault = {
    load: async () => {
      if (state.storageFailure) throw new Error('Synthetic storage failure');
      return { generation: state.generation, profile: state.profile };
    },
    save: async (_owner: string, generation: number, next: PairedBrowser) => {
      if (state.saveFailure || generation !== state.generation) return false;
      state.profile = next;
      await state.beforeSave?.();
      return true;
    },
    forget: async () => {
      state.generation++;
      return { deleted: true, notified: true };
    },
    announceRevocation: () => {},
    onChange: () => () => {},
  };
  const request = vi.fn(async <T>(path: string): Promise<T> => {
    if (state.authorizationFailure) throw new MirroringAuthorizationError();
    if (state.networkFailure) throw new TypeError('Synthetic network loss');
    if (path.startsWith('/session'))
      return {
        ...scope,
        phone: {
          installation: phone.installation,
          publicKey: state.profile.phoneKey,
        },
        recipients: state.recipient
          ? [{ browserId: identity.browserId, publicKey: identity.publicKey }]
          : [],
      } as T;
    if (path.startsWith('/snapshots?')) return state.response as T;
    const id = /^\/records\/([\w-]+)\?/.exec(path)?.[1];
    if (!id || !records.has(id)) throw new Error('Unexpected fixture request');
    await state.beforeRecord?.(id);
    return { jws: records.get(id)! } as T;
  });
  const open = () =>
    new MirroringLifetime(
      identity.owner,
      identity.origin,
      () => vault,
      async <T>(path: string) => (await request(path)) as T,
      () => state.authorized,
    );
  const client = open();
  const reads = () =>
    request.mock.calls.filter(([path]) => path.startsWith('/records/')).length;
  return {
    client,
    state,
    request,
    record,
    publish,
    encrypt,
    scope,
    open,
    reads,
  };
}

test('warm snapshots fetch only changed records while renewals, removals and empty states retain complete verified views', async () => {
  const f = await fixture();
  try {
    const a = await f.record('a', 1, 'Private A');
    const b = await f.record('b', 1, 'Private B');
    await f.publish(1, [a, b]);
    await f.client.check();
    expect(f.reads()).toBe(2);
    const original = f.client.getSnapshot().notifications.records;
    f.request.mockClear();
    await f.client.check();
    expect(f.reads()).toBe(0);
    expect(f.request.mock.calls).toHaveLength(2);
    expect(f.client.getSnapshot().notifications.records).toEqual(original);
    expect(f.state.profile.notificationReplay?.acceptedAt).toBe(1001);

    await f.publish(2, [a, b], {
      details: await f.encrypt({
        ...f.scope,
        type: 'notification-details',
        epoch: 1,
        revision: 2,
        omitted: 7,
      }),
    });
    await f.client.check();
    expect(f.reads()).toBe(0);
    expect(f.client.getSnapshot().notifications).toMatchObject({
      acceptedAt: 1002,
      omitted: 7,
      records: original,
    });
    const changed = await f.record('a', 3, 'Private update');
    await f.publish(3, [changed, b]);
    await f.client.check();
    expect(f.reads()).toBe(1);
    expect(
      f.client.getSnapshot().notifications.records.map((r) => r.body),
    ).toEqual(['Private update', 'Private B']);
    expect(f.client.getSnapshot().notifications.records[1]).toBe(original[1]);
    expect(JSON.stringify(f.state.profile)).not.toContain('Private');
    await f.publish(4, [b]);
    await f.client.check();
    expect(f.reads()).toBe(1);
    expect(f.client.getSnapshot().notifications.records).toEqual([original[1]]);
    await f.publish(5, [changed, b]);
    await f.client.check();
    expect(f.reads()).toBe(2);
    for (const [revision, state] of [
      [6, 'synced'],
      [7, 'stopped'],
      [8, 'setup-required'],
    ] as const) {
      await f.publish(revision, [], { state });
      await f.client.check();
      expect(f.client.getSnapshot().notifications).toMatchObject({
        status: state,
        records: [],
      });
    }
    await f.publish(9, [b]);
    await f.client.check();
    expect(f.reads()).toBe(3);
  } finally {
    f.client.close();
  }
});

test('a cold cache fetches records with bounded concurrency and keeps manifest order', async () => {
  const f = await fixture();
  try {
    const references = [];
    // Reverse identity order shows results follow the manifest, not completion.
    for (let index = 19; index >= 0; index--)
      references.push(await f.record(`r${index}`, 1, `Private ${index}`));
    await f.publish(1, references);
    let inFlight = 0;
    let peak = 0;
    f.state.beforeRecord = async () => {
      peak = Math.max(peak, ++inFlight);
      await new Promise((resolve) => setTimeout(resolve, 5));
      inFlight--;
    };
    await f.client.check();
    expect(f.reads()).toBe(20);
    expect(peak).toBeGreaterThan(1);
    expect(peak).toBeLessThanOrEqual(8);
    expect(
      f.client.getSnapshot().notifications.records.map((r) => r.id),
    ).toEqual(references.map((reference) => reference.id));
  } finally {
    f.client.close();
  }
});

test('a failed record stops later records from being fetched', async () => {
  const f = await fixture();
  try {
    const references = [];
    for (let index = 0; index < 20; index++)
      references.push(await f.record(`r${index}`, 1, `Private ${index}`));
    // A wrong hash fails verification of the first record.
    references[0] = { ...references[0]!, hash: 'f'.repeat(64) };
    await f.publish(1, references);
    await f.client.check();
    expect(f.client.getSnapshot().notifications.records).toEqual([]);
    expect(f.reads()).toBeLessThanOrEqual(9);
  } finally {
    f.client.close();
  }
});

test('a record authorization rejection clears plaintext while failed-check workers drain', async () => {
  const f = await fixture();
  const pending = new Map<string, (error?: Error) => void>();
  try {
    const original = await f.record('original', 1, 'Private A');
    await f.publish(1, [original]);
    await f.client.check();
    expect(f.client.getSnapshot().notifications.records[0]?.id).toBe(
      'original',
    );
    const references = await Promise.all(
      Array.from({ length: 9 }, (_, i) => f.record(`r${i}`, 2, 'Private B')),
    );
    await f.publish(2, references);
    f.request.mockClear();
    f.state.beforeRecord = (id) =>
      new Promise<void>((resolve, reject) =>
        pending.set(id, (error) => (error ? reject(error) : resolve())),
      );
    const checking = f.client.check();
    await vi.waitFor(() => expect(pending.size).toBe(8));
    pending.get('r0')!(new TypeError('Network unavailable'));
    await new Promise<void>((resolve) => setImmediate(resolve));
    pending.get('r1')!(new MirroringAuthorizationError());
    await new Promise<void>((resolve) => setImmediate(resolve));
    expect(f.client.getSnapshot().notifications).toMatchObject({
      status: 'authorization-required',
      records: [],
    });
    f.state.beforeRecord = undefined;
    await f.client.check();
    expect(f.reads()).toBe(8);
    for (const release of pending.values()) release();
    await checking;
    expect(f.reads()).toBe(8);
    await f.client.check();
    expect(f.client.getSnapshot().notifications.records).toHaveLength(9);
  } finally {
    for (const release of pending.values()) release();
    f.client.close();
  }
});

test.each([
  { name: 'non-string hash', invalid: { hash: ['0'.repeat(64)] } },
  { name: 'null revision', invalid: { revision: null } },
])(
  'a $name rejects the entire manifest before any record fetch',
  async ({ invalid }) => {
    const f = await fixture();
    try {
      const a = await f.record('a', 1, 'Private A');
      const b = await f.record('b', 1, 'Private B');
      await f.publish(1, [a, { ...b, ...invalid } as unknown as typeof b]);
      await f.client.check();
      expect(f.client.getSnapshot().notifications.status).toBe('unavailable');
      expect(f.reads()).toBe(0);
    } finally {
      f.client.close();
    }
  },
);

test('failed candidates and failed replay persistence cannot seed reusable records', async () => {
  const f = await fixture();
  try {
    const a = await f.record('a', 1, 'Private A');
    await f.publish(1, [a]);
    await f.client.check();
    const b = await f.record('b', 2, 'Private candidate');
    f.request.mockClear();
    await f.publish(2, [a, b, { ...b, id: 'missing' }]);
    await f.client.check();
    expect(f.client.getSnapshot().notifications.status).toBe('unavailable');
    expect(f.state.profile.notificationReplay?.revision).toBe(1);
    expect(
      f.client.getSnapshot().notifications.records.map((r) => r.id),
    ).toEqual(['a']);
    await f.publish(2, [a, b]);
    f.state.saveFailure = true;
    await f.client.check();
    expect(f.state.profile.notificationReplay?.revision).toBe(1);
    f.state.saveFailure = false;
    await f.client.check();
    expect(f.reads()).toBe(4);
    expect(
      f.client.getSnapshot().notifications.records.map((r) => r.id),
    ).toEqual(['a', 'b']);
    f.request.mockClear();
    await f.client.check();
    expect(f.reads()).toBe(0);
  } finally {
    f.client.close();
  }
});

test('warm records never bypass manifest signatures, references, replay, context or details validation', async () => {
  const f = await fixture();
  try {
    const a = await f.record('a', 1, 'Private A');
    await f.publish(1, [a]);
    await f.client.check();
    const head = f.state.profile.notificationReplay;
    const original = f.state.response;
    for (const references of [
      [a, a],
      [{ ...a, hash: 'bad' }],
      [{ ...a, hash: '0'.repeat(64) }],
      [{ ...a, revision: 3 }],
      [{ ...a, revision: 0 }],
      [{ ...a, id: '../a' }],
    ]) {
      await f.publish(2, references);
      await f.client.check();
      expect(f.client.getSnapshot().notifications.status).toBe('unavailable');
      expect(f.state.profile.notificationReplay).toEqual(head);
    }
    for (const overrides of [
      { owner: 'other' },
      { origin: 'https://other.example.ts.net' },
      { installation: 'replacement' },
      { epoch: 0 },
      {
        details: await f.encrypt({
          ...f.scope,
          revision: 2,
          epoch: 1,
          omitted: 5,
        }),
      },
    ]) {
      await f.publish(2, [a], overrides);
      await f.client.check();
      expect(f.client.getSnapshot().notifications.status).toBe('unavailable');
      expect(f.state.profile.notificationReplay).toEqual(head);
    }
    // A seen revision cannot return with another acceptance time, earlier or later.
    for (const acceptedAt of [999, 1002]) {
      f.state.response = {
        ...original,
        snapshot: { ...original.snapshot!, acceptedAt },
      };
      await f.client.check();
      expect(f.client.getSnapshot().notifications.status).toBe('unavailable');
      expect(f.state.profile.notificationReplay).toEqual(head);
    }
    f.state.response = {
      ...original,
      snapshot: {
        ...original.snapshot!,
        jws:
          original.snapshot!.jws.split('.').slice(0, 2).join('.') +
          '.' +
          'A'.repeat(86),
      },
    };
    await f.client.check();
    expect(f.client.getSnapshot().notifications.status).toBe('unavailable');
    f.state.response = original;
    f.request.mockClear();
    await f.client.check();
    expect(f.client.getSnapshot().notifications.status).toBe('synced');
    expect(f.reads()).toBe(0);
  } finally {
    f.client.close();
  }
});

test('legacy references resolve to each manifest revision and recipient epochs require fresh decryption', async () => {
  const f = await fixture();
  try {
    const a = await f.record('a', 1, 'Private A');
    await f.publish(1, [{ id: a.id, hash: a.hash }]);
    await f.client.check();
    f.request.mockClear();
    await f.publish(2, [{ id: a.id, hash: a.hash }]);
    await f.client.check();
    expect(f.reads()).toBe(1);
    expect(f.client.getSnapshot().notifications.status).toBe('unavailable');
    await f.publish(2, [a], { epoch: 2 });
    await f.client.check();
    expect(f.reads()).toBe(2);
    expect(f.client.getSnapshot().notifications.status).toBe('unavailable');
    const fresh = await f.record('a', 2, 'Private epoch', 2);
    await f.publish(2, [fresh], { epoch: 2 });
    await f.client.check();
    expect(f.reads()).toBe(3);
    expect(f.client.getSnapshot().notifications.records[0]?.epoch).toBe(2);
    await f.publish(3, [fresh], { epoch: 2 });
    await f.client.check();
    expect(f.reads()).toBe(3);
  } finally {
    f.client.close();
  }
});

test.each([
  'authorization',
  'recipient',
  'generation',
  'storage',
  'account',
  'forget',
  'close',
  'inactive',
  'expiry',
])(
  '%s releases warm records and later authorized observations start cold',
  async (mode) => {
    const f = await fixture();
    let current = f.client;
    try {
      const a = await f.record('a', 1, 'Private A');
      await f.publish(1, [a]);
      await current.check();
      f.request.mockClear();
      if (mode === 'authorization') {
        f.state.authorizationFailure = true;
        await current.check();
        f.state.authorizationFailure = false;
      } else if (mode === 'recipient') {
        f.state.recipient = false;
        await current.check();
        f.state.recipient = true;
      } else if (mode === 'generation') {
        f.state.generation++;
        await current.check();
      } else if (mode === 'forget') {
        await current.forget();
      } else if (mode === 'storage') {
        f.state.storageFailure = true;
        await current.check();
        f.state.storageFailure = false;
        current.close();
        current = f.open();
      } else if (mode === 'account') {
        f.state.authorized = false;
        await current.check();
        f.state.authorized = true;
        current = f.open();
      } else if (mode === 'close') {
        current.close();
        current = f.open();
      } else if (mode === 'inactive') {
        current.setActive(false);
      } else {
        f.state.response = {
          ...f.state.response,
          serverNow: 1001 + notificationLimits.snapshotLifetimeMs,
        };
        await current.check();
        expect(current.getSnapshot().notifications.status).toBe('expired');
      }
      expect(current.getSnapshot().notifications.records).toEqual([]);
      const nextAcceptedAt = 2000 + notificationLimits.snapshotLifetimeMs;
      await f.publish(2, [a], {}, nextAcceptedAt);
      f.state.response.serverNow = nextAcceptedAt + 1000;
      await current.check();
      expect(current.getSnapshot().notifications.records[0]?.body).toBe(
        'Private A',
      );
      expect(f.reads()).toBe(1);
    } finally {
      current.close();
      f.client.close();
    }
  },
);

test('a newer cross-tab replay head prevents a completed candidate from seeding warm records', async () => {
  const f = await fixture();
  const other = f.open();
  try {
    const a = await f.record('a', 1, 'Private A');
    await f.publish(1, [a]);
    await f.client.check();
    const b = await f.record('b', 2, 'Private B');
    await f.publish(2, [a, b]);
    f.state.beforeSave = async () => {
      f.state.beforeSave = undefined;
      await f.publish(3, [a, b]);
      await other.check();
    };
    await f.client.check();
    expect(f.state.profile.notificationReplay?.revision).toBe(3);
    expect(f.client.getSnapshot().notifications).toMatchObject({
      status: 'unavailable',
      records: [{ id: 'a' }],
    });
    f.request.mockClear();
    await f.client.check();
    expect(f.reads()).toBe(1);
    expect(
      f.client.getSnapshot().notifications.records.map((r) => r.id),
    ).toEqual(['a', 'b']);
  } finally {
    f.client.close();
    other.close();
  }
});

test('forget while a partially reused candidate is fetching fences its completion and releases the previous snapshot', async () => {
  const f = await fixture();
  let release!: () => void;
  let entered!: () => void;
  const started = new Promise<void>((resolve) => {
    entered = resolve;
  });
  const held = new Promise<void>((resolve) => {
    release = resolve;
  });
  try {
    const a = await f.record('a', 1, 'Private A');
    await f.publish(1, [a]);
    await f.client.check();
    const b = await f.record('b', 2, 'Private B');
    await f.publish(2, [a, b]);
    f.state.beforeRecord = async () => {
      entered();
      await held;
    };
    const pending = f.client.check();
    await started;
    await f.client.forget();
    release();
    await pending;
    expect(f.client.getSnapshot().notifications.records).toEqual([]);
    expect(f.state.profile.notificationReplay?.revision).toBe(1);
    f.state.beforeRecord = undefined;
    f.request.mockClear();
    await f.client.check();
    expect(f.reads()).toBe(2);
  } finally {
    release();
    f.client.close();
  }
});
