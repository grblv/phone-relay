import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import type { PairingSession } from '../../src/tailnet/contracts';
import type { NotificationView } from '../../src/web/mirroringViews';
import {
  SnapshotReader,
  type SnapshotReadPorts,
} from '../../src/web/snapshotReader';
import { day, snapshotReceiver } from './snapshotReceiver';

type Receiver = Awaited<ReturnType<typeof snapshotReceiver>>;

beforeEach(() => {
  vi.useFakeTimers({
    toFake: ['Date', 'performance', 'setTimeout', 'clearTimeout'],
  });
});
afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

/** The receiver's session for this browser, naming the snapshot it holds. */
function sessionOf(receiver: Receiver): PairingSession {
  const { protocol, owner, origin } = receiver.context;
  return {
    protocol,
    owner,
    origin,
    phone: {
      installation: receiver.phone.installation,
      publicKey: receiver.browser.profile.phoneKey,
    },
    recipients: [],
    captureAvailable: true,
    snapshotRevision: receiver.response().revision,
    pairing: null,
    version: 'v1',
  };
}

/** A reader of `receiver`'s snapshot, with ports that keep the replay record as the vault does. */
function reading(receiver: Receiver) {
  const views: NotificationView[] = [];
  const reader = new SnapshotReader((view) => views.push(view));
  const ports: SnapshotReadPorts = {
    fence: async () => {},
    request: (path) => receiver.answer(path),
    beforeShow: async () => {},
    commitReplay: async (replay) => {
      const { browser } = receiver;
      if (replay)
        browser.profile = { ...browser.profile, notificationReplay: replay };
      if (
        JSON.stringify(browser.profile.notificationReplay) !==
        JSON.stringify(replay)
      )
        throw new Error('A newer verified snapshot superseded this one.');
    },
  };
  return {
    reader,
    views,
    view: () => views.at(-1)!,
    read: (poll = false, session: Partial<PairingSession> = {}) =>
      reader.read({
        profile: receiver.browser.profile,
        session: { ...sessionOf(receiver), ...session },
        poll,
        ports,
      }),
  };
}

test('an expired notification snapshot is never decrypted, by this reader or a new one', async () => {
  const receiver = await snapshotReceiver(day);
  const first = reading(receiver);
  await first.read();
  expect(first.view().status).toBe('expired');
  const restarted = reading(receiver);
  await restarted.read();
  expect(restarted.view().status).toBe('expired');
  expect(receiver.reads.records).toBe(0);
});

test('a failed check keeps the last records, marked unavailable, until the snapshot expires', async () => {
  const receiver = await snapshotReceiver();
  const r = reading(receiver);
  await r.read();
  r.reader.fail();
  expect(r.view()).toMatchObject({
    status: 'unavailable',
    acceptedAt: receiver.acceptedAt,
  });
  expect(r.view().records[0]?.body).toBe('Release this content');
  // Expiry follows receiver time, even when the computer's clock jumps back.
  vi.setSystemTime(Date.now() - day * 7);
  await vi.advanceTimersByTimeAsync(999);
  expect(r.view().records).toHaveLength(1);
  await vi.advanceTimersByTimeAsync(1);
  expect(r.view()).toEqual({
    status: 'expired',
    records: [],
    acceptedAt: receiver.acceptedAt,
  });
  r.reader.fail();
  expect(r.view().status).toBe('expired');
});

test('synchronized empty snapshots expire too', async () => {
  const r = reading(await snapshotReceiver(day - 1000, 'synced', true));
  await r.read();
  expect(r.view()).toMatchObject({ status: 'synced', records: [] });
  await vi.advanceTimersByTimeAsync(1000);
  expect(r.view().status).toBe('expired');
});

test('reading the same snapshot again does not delay its expiry, but a new empty phone sync does', async () => {
  const receiver = await snapshotReceiver();
  const r = reading(receiver);
  await r.read();
  await vi.advanceTimersByTimeAsync(500);
  await r.read();
  await vi.advanceTimersByTimeAsync(500);
  expect(r.view().status).toBe('expired');
  const nextSync = await receiver.renewEmpty();
  await r.read();
  expect(r.view()).toMatchObject({
    status: 'synced',
    records: [],
    acceptedAt: nextSync,
  });
  await vi.advanceTimersByTimeAsync(1000);
  expect(r.view().status).toBe('synced');
});

test('a snapshot without authoritative receiver time is refused, and the failed check shows nothing', async () => {
  const receiver = await snapshotReceiver();
  receiver.setResponse({ ...receiver.response(), serverNow: Number.NaN });
  const r = reading(receiver);
  await expect(r.read()).rejects.toThrow('Authoritative freshness');
  r.reader.fail();
  expect(r.view()).toEqual({ status: 'unavailable', records: [] });
});

test.each([8_640_000_000_000_001, Number.MAX_SAFE_INTEGER])(
  'a receiver time of %d, beyond the latest displayable date, is refused and the last verified snapshot stays',
  async (time) => {
    const receiver = await snapshotReceiver();
    const r = reading(receiver);
    await r.read();
    await receiver.renewEmpty(time);
    await expect(r.read()).rejects.toThrow();
    r.reader.fail();
    expect(r.view().acceptedAt).toBe(receiver.acceptedAt);
    expect(r.view().records[0]?.body).toBe('Release this content');
  },
);

test('after the receiver clock steps back, a newer phone snapshot is accepted without renewing an old one', async () => {
  const receiver = await snapshotReceiver(60_000);
  const stepped = receiver.acceptedAt - 1000;
  await receiver.renewEmpty(stepped);
  const r = reading(receiver);
  await r.read();
  expect(r.view()).toMatchObject({
    status: 'synced',
    records: [],
    acceptedAt: stepped,
  });
  const restarted = reading(receiver);
  await restarted.read();
  expect(restarted.view().acceptedAt).toBe(stepped);
  // The same revision still cannot change its acceptance time.
  await receiver.renewEmpty(stepped + 5000);
  await expect(restarted.read()).rejects.toThrow();
  restarted.reader.fail();
  expect(restarted.view().acceptedAt).toBe(stepped);
});

test.each([
  ['expiry', 'decrypt'],
  ['uncertain elapsed time', 'decrypt'],
  ['expiry', 'verify'],
  ['uncertain elapsed time', 'verify'],
] as const)(
  '%s during %s cannot restore readable content from changed or warm records',
  async (reason, operation) => {
    const receiver = await snapshotReceiver();
    const r = reading(receiver);
    await r.read();
    if (operation === 'decrypt') await receiver.changeRecord();
    let entered!: () => void;
    let release!: () => void;
    const started = new Promise<void>((resolve) => {
      entered = resolve;
    });
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    const hold = async <T>(value: T) => {
      entered();
      await held;
      return value;
    };
    if (operation === 'decrypt') {
      const decrypt = crypto.subtle.decrypt.bind(crypto.subtle);
      vi.spyOn(crypto.subtle, 'decrypt').mockImplementation(async (...args) =>
        hold(await decrypt(...args)),
      );
    } else {
      const verify = crypto.subtle.verify.bind(crypto.subtle);
      vi.spyOn(crypto.subtle, 'verify').mockImplementation(async (...args) =>
        hold(await verify(...args)),
      );
    }
    const shown = r.views.length;
    const pending = r.read().catch(() => r.reader.fail());
    await started;
    if (reason === 'expiry') await vi.advanceTimersByTimeAsync(1000);
    else vi.setSystemTime(Date.now() + day * 2);
    release();
    await pending;
    expect(r.views.slice(shown).map((view) => view.status)).not.toContain(
      'synced',
    );
    expect(r.view().records).toEqual([]);
  },
);

test('losing the receiver time to sleep hides the list, and the next poll reads the snapshot anew', async () => {
  const receiver = await snapshotReceiver(60_000);
  const r = reading(receiver);
  await r.read();
  expect(r.reader.clockLost()).toBe(false);
  vi.setSystemTime(Date.now() + day * 2);
  expect(r.reader.clockLost()).toBe(true);
  expect(r.view()).toEqual({ status: 'loading', records: [] });
  expect(await r.read(true)).toBe('read');
  expect(receiver.reads.snapshots).toBe(2);
});

test('a poll skips the snapshot already shown, unless the session names no revision or a fresh read was asked for', async () => {
  const receiver = await snapshotReceiver(60_000);
  const r = reading(receiver);
  await r.read();
  expect(await r.read(true)).toBe('unchanged');
  expect(await r.read(true, { snapshotRevision: undefined })).toBe('read');
  r.reader.readAnew();
  expect(await r.read(true)).toBe('read');
  expect(await r.read(false)).toBe('read');
  expect(receiver.reads.snapshots).toBe(4);
});

test('clearing forgets the snapshot read: the view shows the status, and a poll reads anew', async () => {
  const receiver = await snapshotReceiver(60_000);
  const r = reading(receiver);
  await r.read();
  expect(r.reader.serverNow()).toBeGreaterThan(0);
  r.reader.clear('authorization-required');
  expect(r.view()).toEqual({ status: 'authorization-required', records: [] });
  expect(r.reader.serverNow()).toBe(0);
  await vi.advanceTimersByTimeAsync(day);
  expect(r.view().status).toBe('authorization-required');
  expect(await r.read(true)).toBe('read');
});
