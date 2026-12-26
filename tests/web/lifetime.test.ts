// @vitest-environment happy-dom
import { afterEach, expect, test, vi } from 'vitest';
import { MirroringLifetime } from '../../src/web/mirroringLifetime';
import {
  newBrowserIdentity,
  browserPairingCode,
} from '../../src/web/mirroringPairing';
import type { BrowserPairingProfile } from '../../src/web/mirroringPairingVault';
import { protocol } from '../../src/tailnet/contracts';

afterEach(() => {
  vi.useRealTimers();
  Reflect.deleteProperty(document, 'hidden');
});

test('hidden tabs expire QR authority without network polling and disposal stops scheduling', async () => {
  vi.useFakeTimers();
  const origin = 'https://receiver.example.ts.net';
  const identity = await newBrowserIdentity('owner', origin);
  const result = {
    protocol,
    origin,
    owner: 'owner',
    installation: 'phone',
    requestId: 'request',
    browserId: identity.browserId,
    publicKey: identity.publicKey,
    commitment: identity.commitment,
    confirmationCommitment: identity.confirmationCommitment,
    expiresAt: Date.now() + 300_000,
    serverNow: Date.now(),
    status: 'pending' as const,
    approvalJws: null,
  };
  let row = {
    generation: 0,
    profile: browserPairingCode(identity, result)
      .profile as BrowserPairingProfile | null,
  };
  const vault = {
    load: async () => ({ ...row }),
    save: async () => {
      throw new Error('Existing pending profile needs no replacement');
    },
    forget: async () => {
      row = { generation: row.generation + 1, profile: null };
      return { deleted: true, notified: true };
    },
    announceRevocation: () => {},
    onChange: () => () => {},
  };
  const requests = vi.fn(async <T>(path: string): Promise<T> => {
    if (path.startsWith('/session'))
      return {
        protocol,
        origin,
        owner: 'owner',
        recipients: [],
        phone: {
          installation: 'phone',
          publicKey: { ...identity.publicKey, kid: 'phone' },
          sequence: 0,
          epoch: 0,
        },
      } as T;
    return result as T;
  });
  const owner = new MirroringLifetime(
    'owner',
    origin,
    () => vault,
    requests,
    () => true,
  );
  try {
    await owner.check();
    expect(owner.getSnapshot().pairing.code?.browserId).toBe(
      identity.browserId,
    );
    const before = requests.mock.calls.length;
    Object.defineProperty(document, 'hidden', {
      configurable: true,
      value: true,
    });
    owner.setActive(true);
    await vi.advanceTimersByTimeAsync(300_001);
    expect(owner.getSnapshot().pairing.code).toBeUndefined();
    expect(row.profile).toBeNull();
    expect(requests).toHaveBeenCalledTimes(before);
    owner.close();
    Object.defineProperty(document, 'hidden', {
      configurable: true,
      value: false,
    });
    window.dispatchEvent(new Event('online'));
    document.dispatchEvent(new Event('visibilitychange'));
    await vi.advanceTimersByTimeAsync(30_000);
    expect(requests).toHaveBeenCalledTimes(before);
  } finally {
    owner.close();
  }
});
