import { expect, test, vi } from 'vitest';
import { MirroringLifetime } from '../../src/web/mirroringLifetime.js';
import type { PairingView } from '../../src/web/mirroringViews.js';
import type {
  BrowserPairingProfile,
  VaultChange,
} from '../../src/web/mirroringPairingVault.js';
import {
  sameKey,
  acceptPhoneApproval,
} from '../../src/web/mirroringPairing.js';
import {
  protocol,
  type PairingResult,
  type PairingSession,
  type PublicKey,
} from '../../src/tailnet/contracts.js';
import { softwarePhone } from './softwarePhone.js';

async function fixture() {
  const owner = 'test-owner';
  const origin = 'https://receiver.example.ts.net';
  const phone = await softwarePhone({ owner, origin }, () => ({
    phone: () => session.phone,
    publicationRevision: () => 0,
  }));
  const phoneKey = phone.key;
  const session: PairingSession = {
    protocol,
    origin,
    owner,
    phone: {
      installation: phone.installation,
      publicKey: phoneKey,
      sequence: 0,
      epoch: 0,
    },
    recipients: [],
    pairing: null,
    version: 'v1',
  };
  let row = { generation: 0, profile: null as BrowserPairingProfile | null };
  let live = true;
  let result: PairingResult | undefined;
  let view: PairingView = { status: 'loading', phoneEnrolled: false };
  const listeners = new Set<(change: VaultChange) => void>();
  const vault = {
    load: vi.fn(async () => ({ ...row })),
    save: vi.fn(
      async (
        _owner: string,
        generation: number,
        profile: BrowserPairingProfile,
      ) => {
        if (generation !== row.generation) return false;
        row = { generation, profile };
        return true;
      },
    ),
    forget: vi.fn(async () => {
      row = { generation: row.generation + 1, profile: null };
      for (const listener of listeners) listener({ owner, type: 'forgotten' });
      return { deleted: true, notified: true };
    }),
    announceRevocation: () => {},
    onChange: (listener: (change: VaultChange) => void) => {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
  };
  const request = vi.fn(
    async (path: string, body?: unknown): Promise<unknown> => {
      if (path.startsWith('/session')) return session;
      if (path === '/pairings') {
        // Durable private key and both secrets must exist before creating authority remotely.
        expect(row.profile).not.toBeNull();
        result ??= {
          ...(body as object),
          protocol,
          owner,
          origin,
          installation: phone.installation,
          requestId: 'test-request',
          status: 'pending',
          approvalJws: null,
          expiresAt: Date.now() + 300_000,
          serverNow: Date.now(),
        } as PairingResult;
        return { ...result };
      }
      if (path === '/pairings/test-request') return { ...result };
      if (path === '/confirmations') {
        expect(
          row.profile &&
            'confirmationStarted' in row.profile &&
            row.profile.confirmationStarted,
        ).toBe(true);
        result!.status = 'paired';
        session.recipients = [
          { browserId: result!.browserId, publicKey: result!.publicKey },
        ];
        return { ...result };
      }
      throw new Error('Unknown fixture route');
    },
  );
  function controller() {
    const lifetime = new MirroringLifetime(
      owner,
      origin,
      () => vault,
      request as <T>(path: string, body?: unknown) => Promise<T>,
      () => live,
    );
    lifetime.subscribe(() => {
      view = lifetime.getSnapshot().pairing;
    });
    return lifetime;
  }
  async function approve(wrongSecret = false) {
    if (!row.profile || !('request' in row.profile))
      throw new Error('No request');
    const profile = row.profile;
    result!.approvalJws = (
      await phone.approve({
        ...profile.request,
        secret: wrongSecret ? 'wrong' : profile.secret,
      })
    ).jws;
    result!.status = 'approved';
  }
  return {
    controller,
    request,
    vault,
    session,
    approve,
    get row() {
      return row;
    },
    get view() {
      return view;
    },
    get result() {
      return result!;
    },
    loseAuth: () => {
      live = false;
    },
  };
}

test('key comparison requires matching EC/P-256 keys, coordinates and identity', () => {
  const key: PublicKey = {
    kty: 'EC',
    crv: 'P-256',
    x: 'test-x',
    y: 'test-y',
    kid: 'test-key',
  };
  expect(sameKey(key, { ...key })).toBe(true);
  for (const field of ['kty', 'crv', 'x', 'y', 'kid'] as const) {
    const other = { ...key, [field]: 'different' };
    expect(sameKey(key, other)).toBe(false);
    expect(sameKey(other, key)).toBe(false);
  }
  for (const invalid of [
    null,
    undefined,
    { ...key, kty: 'RSA' },
    { ...key, crv: 'P-384' },
  ]) {
    const other = invalid as unknown as PublicKey;
    expect(sameKey(other, other)).toBe(false);
    expect(sameKey(key, other)).toBe(false);
    expect(sameKey(other, key)).toBe(false);
  }
});

test('persists before request/QR, verifies proof before confirmation, and keeps only paired keys', async () => {
  const f = await fixture();
  const setup = f.controller();
  await setup.check();
  expect(f.view.status).toBe('unpaired');
  await setup.check(true);
  expect(f.view.status).toBe('pending');
  expect(Object.isFrozen(f.view)).toBe(true);
  expect(Object.isFrozen(f.view.code?.publicKey)).toBe(true);
  expect(f.row.profile!.privateKey.extractable).toBe(false);
  expect(f.request.mock.calls.some(([path]) => path === '/confirmations')).toBe(
    false,
  );
  await f.approve();
  await setup.check();
  expect(f.view.status).toBe('paired');
  expect(f.row.profile && 'secret' in f.row.profile).toBe(false);
  await setup.check();
  expect(f.view.status).toBe('paired');
  setup.close();
});

test('bad encrypted proof never sends confirmation or displays paired', async () => {
  const f = await fixture();
  const setup = f.controller();
  await setup.check(true);
  await f.approve(true);
  await setup.check();
  expect(f.view.status).toBe('unavailable');
  expect(f.request.mock.calls.some(([path]) => path === '/confirmations')).toBe(
    false,
  );
  expect(f.session.recipients).toEqual([]);
  setup.close();
});

test('forget during real key generation prevents subsequent export and commitment digests', async () => {
  const f = await fixture();
  const owner = f.controller();
  let entered!: () => void;
  let release!: () => void;
  const generating = new Promise<void>((resolve) => {
    entered = resolve;
  });
  const held = new Promise<void>((resolve) => {
    release = resolve;
  });
  const generate = crypto.subtle.generateKey.bind(crypto.subtle);
  const gate = vi
    .spyOn(crypto.subtle, 'generateKey')
    .mockImplementation(async (...args) => {
      const keys = await generate(...args);
      entered();
      await held;
      return keys;
    });
  const exported = vi.spyOn(crypto.subtle, 'exportKey');
  const digest = vi.spyOn(crypto.subtle, 'digest');
  const late = owner.check(true);
  try {
    await generating;
    await owner.forget();
    release();
    await late;
    expect(exported).not.toHaveBeenCalled();
    expect(digest).not.toHaveBeenCalled();
    expect(f.row.profile).toBeNull();
    expect(f.view.code).toBeUndefined();
  } finally {
    release();
    await late;
    owner.close();
    gate.mockRestore();
    exported.mockRestore();
    digest.mockRestore();
  }
});

test('forget during real approval decryption prevents subsequent commitment and signature work', async () => {
  const f = await fixture();
  const owner = f.controller();
  await owner.check(true);
  await f.approve();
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
  const digest = vi.spyOn(crypto.subtle, 'digest');
  const verify = vi.spyOn(crypto.subtle, 'verify');
  const late = owner.check();
  try {
    await decrypting;
    const digestsBeforeForget = digest.mock.calls.length;
    const verificationsBeforeForget = verify.mock.calls.length;
    await owner.forget();
    release();
    await late;
    expect(digest).toHaveBeenCalledTimes(digestsBeforeForget);
    expect(verify).toHaveBeenCalledTimes(verificationsBeforeForget);
    expect(f.row.profile).toBeNull();
    expect(f.view.code).toBeUndefined();
  } finally {
    release();
    await late;
    owner.close();
    gate.mockRestore();
    digest.mockRestore();
    verify.mockRestore();
  }
});

test('a late pending response cannot redisplay a QR after another lifetime completes pairing', async () => {
  const f = await fixture();
  const owner = f.controller();
  await owner.check(true);
  const original = f.request.getMockImplementation()!;
  let release!: () => void;
  let entered!: () => void;
  const blocked = new Promise<void>((resolve) => {
    entered = resolve;
  });
  f.request.mockImplementation(async (path, body) => {
    const response = await original(path, body);
    if (path === '/pairings/test-request') {
      entered();
      await new Promise<void>((resolve) => {
        release = resolve;
      });
    }
    return response;
  });
  const late = owner.check();
  await blocked;
  await f.approve();
  const pending = f.row.profile;
  if (!pending || !('request' in pending))
    throw new Error('Pending fixture required');
  const paired = await acceptPhoneApproval(pending, f.result);
  await f.vault.save('test-owner', f.row.generation, {
    ...pending,
    confirmationStarted: true,
  });
  await original('/confirmations', {
    requestId: pending.request.requestId,
    token: pending.confirmationToken,
  });
  await f.vault.save('test-owner', f.row.generation, paired);
  release();
  await late;
  expect(f.view.code).toBeUndefined();
  expect(f.view.status).not.toBe('pending');
  await owner.check();
  expect(f.view.status).toBe('paired');
  owner.close();
});

test('lost confirmation acknowledgement survives controller recreation and QR expiry', async () => {
  const f = await fixture();
  let setup = f.controller();
  await setup.check(true);
  await f.approve();
  const original = f.request.getMockImplementation()!;
  let loseOnce = true;
  f.request.mockImplementation(async (path, body) => {
    const result = await original(path, body);
    if (path === '/confirmations' && loseOnce) {
      loseOnce = false;
      throw new Error('Lost acknowledgement');
    }
    return result;
  });
  await setup.check();
  expect(f.view.status).toBe('unavailable');
  expect(f.row.profile && 'confirmationToken' in f.row.profile).toBe(true);
  setup.close();
  f.result.serverNow = f.result.expiresAt + 1;
  setup = f.controller();
  await setup.check();
  expect(f.view.status).toBe('paired');
  expect(f.row.profile && 'secret' in f.row.profile).toBe(false);
  setup.close();
});

test('request acknowledgement loss retries the same persisted key and commitments', async () => {
  const f = await fixture();
  const setup = f.controller();
  const original = f.request.getMockImplementation()!;
  let loseOnce = true;
  f.request.mockImplementation(async (path, body) => {
    const result = await original(path, body);
    if (path === '/pairings' && loseOnce) {
      loseOnce = false;
      throw new Error('Lost acknowledgement');
    }
    return result;
  });
  await setup.check(true);
  const profile = f.row.profile;
  await setup.check();
  expect(f.view.status).toBe('pending');
  expect(f.row.profile!.browserId).toBe(profile!.browserId);
  const calls = f.request.mock.calls.filter(([path]) => path === '/pairings');
  expect(calls).toHaveLength(2);
  expect(calls[0]![1]).toEqual(calls[1]![1]);
  setup.close();
});

test.each(['auth loss', 'forget', 'close'] as const)(
  'late response after %s cannot restore keys or show paired',
  async (action) => {
    const f = await fixture();
    const setup = f.controller();
    await setup.check(true);
    await f.approve();
    const original = f.request.getMockImplementation()!;
    let release!: () => void;
    let entered!: () => void;
    const blocked = new Promise<void>((resolve) => {
      entered = resolve;
    });
    f.request.mockImplementation(async (path, body) => {
      const result = await original(path, body);
      if (path === '/confirmations') {
        entered();
        await new Promise<void>((resolve) => {
          release = resolve;
        });
      }
      return result;
    });
    const inFlight = setup.check();
    await blocked;
    if (action === 'auth loss') f.loseAuth();
    if (action === 'forget') await setup.forget();
    if (action === 'close') setup.close();
    release();
    await inFlight;
    expect(f.view.status).not.toBe('paired');
    expect(f.row.profile && 'phoneKey' in f.row.profile).toBeFalsy();
    setup.close();
  },
);

test('expired unapproved QR is hidden and its secret is deleted even offline', async () => {
  const f = await fixture();
  const setup = f.controller();
  await setup.check(true);
  if (!f.row.profile || !('request' in f.row.profile))
    throw new Error('Missing request');
  f.row.profile.localExpiresAt = Date.now() - 1;
  await setup.check();
  expect(f.view.code).toBeUndefined();
  expect(f.row.profile).toBeNull();
  setup.close();
});

test('expiry losing to completed pairing revalidates instead of permanently blocking normal checks', async () => {
  const f = await fixture();
  const owner = f.controller();
  await owner.check(true);
  await f.approve();
  const pending = f.row.profile;
  if (!pending || !('request' in pending))
    throw new Error('Pending fixture required');
  const paired = await acceptPhoneApproval(pending, f.result);
  pending.localExpiresAt = Date.now() - 1;
  const original = f.request.getMockImplementation()!;
  f.vault.forget.mockImplementationOnce(async () => {
    await f.vault.save('test-owner', f.row.generation, {
      ...pending,
      confirmationStarted: true,
    });
    await original('/confirmations', {
      requestId: pending.request.requestId,
      token: pending.confirmationToken,
    });
    await f.vault.save('test-owner', f.row.generation, paired);
    return { deleted: false, notified: false };
  });
  await owner.check();
  const before = f.request.mock.calls.length;
  await owner.check();
  expect(f.request.mock.calls.length).toBeGreaterThan(before);
  expect(f.view.status).toBe('paired');
  expect(f.row.profile && 'phoneKey' in f.row.profile).toBe(true);
  owner.close();
});

test.each(['deletion', 'revalidation'] as const)(
  'explicit forget joining expiry %s cannot inherit nonblocking conflict recovery',
  async (phase) => {
    const f = await fixture();
    const owner = f.controller();
    await owner.check(true);
    await f.approve();
    const pending = f.row.profile;
    if (!pending || !('request' in pending))
      throw new Error('Pending fixture required');
    const paired = await acceptPhoneApproval(pending, f.result);
    pending.localExpiresAt = Date.now() - 1;
    let entered!: () => void;
    let release!: () => void;
    const deleting = new Promise<void>((resolve) => {
      entered = resolve;
    });
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    const original = f.request.getMockImplementation()!;
    const completePairing = async () => {
      await f.vault.save('test-owner', f.row.generation, {
        ...pending,
        confirmationStarted: true,
      });
      await original('/confirmations', {
        requestId: pending.request.requestId,
        token: pending.confirmationToken,
      });
      await f.vault.save('test-owner', f.row.generation, paired);
    };
    let conflict = false;
    const load = f.vault.load.getMockImplementation()!;
    f.vault.load.mockImplementation(async () => {
      const row = await load();
      if (phase === 'revalidation' && conflict) {
        conflict = false;
        entered();
        await held;
      }
      return row;
    });
    f.vault.forget.mockImplementationOnce(async () => {
      if (phase === 'deletion') {
        entered();
        await held;
      } else {
        await completePairing();
        conflict = true;
      }
      return { deleted: false, notified: false };
    });
    const expiry = owner.check();
    await deleting;
    const explicit = owner.forget();
    if (phase === 'deletion') await completePairing();
    release();
    await expiry;
    expect(await explicit).toEqual({ deleted: false, notified: false });
    const before = f.request.mock.calls.length;
    await owner.check();
    expect(f.request.mock.calls).toHaveLength(before);
    expect(f.view.status).toBe('unavailable');
    expect(f.row.profile && 'phoneKey' in f.row.profile).toBe(true);
    owner.close();
  },
);

test('no enrollment means no browser authority; replacement invalidates a pending request', async () => {
  const f = await fixture();
  const setup = f.controller();
  const phone = f.session.phone;
  f.session.phone = null;
  await setup.check(true);
  expect(f.row.profile).toBeNull();
  expect(f.view.phoneEnrolled).toBe(false);
  f.session.phone = phone;
  await setup.check(true);
  f.session.phone!.installation = 'replacement';
  await setup.check();
  expect(f.view.code).toBeUndefined();
  expect(f.view.status).toBe('unavailable');
  setup.close();
});
