import { expect, test, vi } from 'vitest';
import { MirroringLifetime } from '../../src/web/mirroringLifetime.js';
import type {
  BrowserPairingProfile,
  BrowserPairingVault,
} from '../../src/web/mirroringPairingVault.js';
import { protocol } from '../../src/tailnet/contracts.js';

function fixture() {
  let row = { generation: 0, profile: null as BrowserPairingProfile | null };
  let authorized = true;
  const vault = {
    load: async () => ({ ...row }),
    save: async (...args: Parameters<BrowserPairingVault['save']>) => {
      const [, generation, profile, current = () => true] = args;
      if (row.generation !== generation || !current()) return false;
      row = { generation, profile };
      return true;
    },
    forget: async (...args: Parameters<BrowserPairingVault['forget']>) => {
      const [, generation, current = () => true] = args;
      if (generation !== row.generation || !current())
        return { deleted: false, notified: false };
      row = { generation: generation + 1, profile: null };
      return { deleted: true, notified: true };
    },
    announceRevocation: () => {},
    onChange: () => () => {},
  };
  return {
    vault,
    authorized: () => authorized,
    loseAuth: () => {
      authorized = false;
    },
  };
}

test('an unauthorized lifetime cannot load keys, start pairing or read notifications', async () => {
  const state = fixture();
  state.loseAuth();
  const storage = vi.fn(() => state.vault);
  const request = vi.fn(async () => {
    throw new Error('Unauthorized request');
  });
  const owner = new MirroringLifetime(
    'owner',
    'https://receiver.example.ts.net',
    storage,
    request,
    state.authorized,
  );
  await owner.check(true);
  expect(storage).not.toHaveBeenCalled();
  expect(request).not.toHaveBeenCalled();
  expect(owner.getSnapshot().pairing.code).toBeUndefined();
  expect(owner.getSnapshot().notifications.records).toEqual([]);
});

test('a browser that was never paired announces no revocation when the receiver has no phone', async () => {
  const { vault, authorized } = fixture();
  const announceRevocation = vi.fn();
  const origin = 'https://receiver.example.ts.net';
  const lifetime = new MirroringLifetime(
    'owner',
    origin,
    () => ({ ...vault, announceRevocation }),
    async <T>() =>
      ({
        protocol,
        origin,
        owner: 'owner',
        phone: null,
        recipients: [],
        serverNow: Date.now(),
      }) as T,
    authorized,
  );
  await lifetime.check();
  expect(lifetime.getSnapshot().pairing).toMatchObject({
    status: 'unpaired',
    phoneEnrolled: false,
  });
  expect(announceRevocation).not.toHaveBeenCalled();
});

test('forget clears both views immediately and fences a late setup response in the same signed-in account', async () => {
  const state = fixture();
  let release!: (value: unknown) => void;
  const response = new Promise((resolve) => {
    release = resolve;
  });
  const lifetime = new MirroringLifetime(
    'owner',
    'https://receiver.example.ts.net',
    () => state.vault,
    async <T>() => (await response) as T,
    state.authorized,
  );
  const pending = lifetime.check();
  await new Promise<void>((resolve) => setImmediate(resolve));
  const forgetting = lifetime.forget();
  expect(lifetime.getSnapshot().notifications.records).toEqual([]);
  expect(lifetime.getSnapshot().pairing.code).toBeUndefined();
  expect(await forgetting).toEqual({ deleted: true, notified: true });
  release({
    protocol,
    owner: 'owner',
    origin: 'https://receiver.example.ts.net',
    phone: null,
    recipients: [],
  });
  await pending;
  expect(lifetime.getSnapshot().pairing.status).toBe('unpaired');
  expect(lifetime.getSnapshot().notifications.records).toEqual([]);
  lifetime.close();
});
