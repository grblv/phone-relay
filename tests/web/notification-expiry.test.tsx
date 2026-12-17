// @vitest-environment happy-dom
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  within,
} from '@testing-library/react';
import '@testing-library/jest-dom/vitest';
import { Profiler } from 'react';
import { afterEach, expect, onTestFinished, test, vi } from 'vitest';
import {
  MirroringStatus,
  NotificationMirroring,
} from '../../src/web/NotificationMirroring';
import { ConnectionDebug } from '../../src/web/ConnectionDebug';
import { MirroringLifetime } from '../../src/web/mirroringLifetime';
import type { VaultChange } from '../../src/web/mirroringPairingVault';
import {
  bindingCommitment,
  newBrowserIdentity,
  type PairedBrowser,
} from '../../src/web/mirroringPairing';
import {
  protocol,
  sessionWait,
  type SnapshotResponse,
} from '../../src/tailnet/contracts';
import { softwarePhone } from '../tailnet/softwarePhone';

const day = 86_400_000;
const owners: MirroringLifetime[] = [];
afterEach(() => {
  for (const owner of owners.splice(0)) owner.close();
  Reflect.deleteProperty(document, 'hidden');
  cleanup();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

async function fixture(
  age = day - 1000,
  state = 'synced',
  empty = false,
  legacyReceiver = false,
  longPollReceiver = false,
  debugConnection = false,
) {
  vi.useFakeTimers({
    toFake: [
      'Date',
      'performance',
      'setTimeout',
      'clearTimeout',
      'setInterval',
      'clearInterval',
    ],
  });
  const identity = await newBrowserIdentity(
    'owner',
    'https://receiver.example.ts.net',
  );
  const phone = await softwarePhone(identity);
  let profile: PairedBrowser = {
    ...identity,
    installation: phone.installation,
    phoneKey: phone.key,
  };
  const context = {
    protocol,
    owner: profile.owner,
    origin: profile.origin,
    installation: phone.installation,
    epoch: 1,
    revision: 1,
  };
  async function encryptedRecord(revision: number) {
    const { records } = await phone.publish(
      [
        {
          id: 'record',
          appName: 'Synthetic',
          title: 'Private sample',
          body: 'Release this content',
          notificationTime: 1,
          truncated: false,
        },
      ],
      [profile],
      { epoch: context.epoch, revision },
    );
    return records[0]!.jws;
  }
  let record = await encryptedRecord(1);
  const references =
    empty || state !== 'synced'
      ? []
      : [{ id: 'record', hash: await bindingCommitment(record) }];
  const manifest = async (fields: Record<string, unknown>) =>
    (await phone.publish([], [], { ...context, ...fields })).snapshot.jws;
  const snapshot = await manifest({
    state,
    records: references,
  });
  const acceptedAt = 1_000_000;
  let response: SnapshotResponse = {
    snapshot: { jws: snapshot, acceptedAt },
    revision: 1,
    serverNow: acceptedAt + age,
  };
  let offline = false;
  let authorized = true;
  /** While set, snapshot reads wait for it and then answer with what was current when asked. */
  let snapshotHold: Promise<void> | undefined;
  let recordReads = 0;
  const reads = { session: 0, snapshots: 0, held: 0 };
  // Long-poll receiver: `after=` equal to the current version holds until woken,
  // 25 s pass or the browser aborts; `answerAtOnce` simulates the held-request cap.
  const wakers = new Set<() => void>();
  let answerAtOnce = false;
  let phoneReplaced = false;
  /** Another tab forgot this browser: storage holds a new, empty generation. */
  let forgotten = false;
  // Like the real vault, a changing save notifies this tab's listeners with its source.
  const changes = new Set<(change: VaultChange) => void>();
  const vault = {
    load: async () =>
      forgotten ? { generation: 1, profile: null } : { generation: 0, profile },
    save: async (
      owner: string,
      _generation: number,
      value: PairedBrowser,
      _current?: () => boolean,
      source?: object,
    ) => {
      const changed = JSON.stringify(value) !== JSON.stringify(profile);
      profile = value;
      if (changed)
        for (const listener of changes)
          listener({ owner, type: 'changed', ...(source ? { source } : {}) });
      return true;
    },
    forget: async () => ({ deleted: true, notified: true }),
    onChange: (listener: (change: VaultChange) => void) => {
      changes.add(listener);
      return () => {
        changes.delete(listener);
      };
    },
  };
  const makeOwner = () => {
    const owner = new MirroringLifetime(
      profile.owner,
      profile.origin,
      () => vault,
      async <T,>(
        path: string,
        _body?: unknown,
        _current?: unknown,
        options?: { signal?: AbortSignal },
      ): Promise<T> => {
        if (offline) throw new TypeError('Synthetic offline');
        if (path.startsWith('/session')) {
          reads.session++;
          const after = new URL(path, profile.origin).searchParams.get('after');
          if (
            longPollReceiver &&
            after === `v${response.revision}` &&
            !answerAtOnce
          ) {
            reads.held++;
            await new Promise<void>((resolve, reject) => {
              const done = () => {
                clearTimeout(timer);
                wakers.delete(done);
                resolve();
              };
              const timer = setTimeout(done, sessionWait.holdMs);
              wakers.add(done);
              options?.signal?.addEventListener('abort', () => {
                clearTimeout(timer);
                wakers.delete(done);
                reject(new DOMException('Aborted', 'AbortError'));
              });
            });
          }
          return {
            ...context,
            phone: {
              installation: phoneReplaced ? 'replacement' : phone.installation,
              publicKey: profile.phoneKey,
            },
            recipients: [
              { browserId: profile.browserId, publicKey: profile.publicKey },
            ],
            captureAvailable: true,
            ...(legacyReceiver ? {} : { snapshotRevision: response.revision }),
            ...(longPollReceiver ? { version: `v${response.revision}` } : {}),
          } as T;
        }
        if (path.startsWith('/snapshots')) {
          reads.snapshots++;
          const answer = response;
          if (snapshotHold) await snapshotHold;
          return answer as T;
        }
        recordReads++;
        return { jws: record } as T;
      },
      () => authorized,
      debugConnection,
    );
    owners.push(owner);
    return owner;
  };
  const owner = makeOwner();
  render(
    <>
      <MirroringStatus owner={owner} />
      <NotificationMirroring owner={owner} />
    </>,
  );
  await act(() => owner.check());
  return {
    owner,
    makeOwner,
    acceptedAt,
    recordReads: () => recordReads,
    reads: () => ({ ...reads }),
    wake: () => {
      for (const done of [...wakers]) done();
    },
    holdSnapshots: () => {
      let release!: () => void;
      snapshotHold = new Promise<void>((resolve) => {
        release = resolve;
      });
      return () => {
        snapshotHold = undefined;
        release();
      };
    },
    answerAtOnce: () => {
      answerAtOnce = true;
    },
    offline: () => {
      offline = true;
    },
    online: () => {
      offline = false;
    },
    unauthorize: () => {
      authorized = false;
    },
    forgetElsewhere: () => {
      forgotten = true;
      for (const listener of changes)
        listener({ owner: profile.owner, type: 'changed' });
    },
    replacePhone: () => {
      phoneReplaced = true;
      response = { ...response, revision: response.revision + 1 };
    },
    response: (value: SnapshotResponse) => {
      response = value;
    },
    snapshot,
    changeRecord: async () => {
      record = await encryptedRecord(2);
      response = {
        revision: 2,
        serverNow: acceptedAt + age,
        snapshot: {
          acceptedAt,
          jws: await manifest({
            revision: 2,
            records: [{ id: 'record', hash: await bindingCommitment(record) }],
          }),
        },
      };
    },
    /** A newer signed empty snapshot, accepted at `time` (default: one second later). */
    renewEmpty: async (time?: number) => {
      const jws = await manifest({ revision: 2 });
      const nextSync = time ?? response.serverNow + 1000;
      response = {
        snapshot: { jws, acceptedAt: nextSync },
        revision: 2,
        serverNow: nextSync,
      };
      return nextSync;
    },
  };
}

test('last-synced content expires at the server-anchored boundary while disconnected, without another event', async () => {
  const f = await fixture();
  expect(screen.getByText('Release this content')).toBeInTheDocument();
  f.offline();
  await act(() => f.owner.check());
  expect(screen.getByRole('status')).toHaveTextContent(
    'Can’t reach the receiver',
  );
  expect(screen.getByText(/^Last verified sync · /)).toBeInTheDocument();
  vi.setSystemTime(Date.now() - day * 7);
  await act(() => vi.advanceTimersByTimeAsync(999));
  expect(screen.getByText('Release this content')).toBeInTheDocument();
  await act(() => vi.advanceTimersByTimeAsync(1));
  expect(screen.queryByText('Release this content')).not.toBeInTheDocument();
  expect(screen.getByRole('status')).toHaveTextContent(
    'Out of date · no sync in 24 h',
  );
  expect(f.owner.getSnapshot().notifications.records).toEqual([]);
  await act(() => f.owner.check());
  expect(f.owner.getSnapshot().notifications.status).toBe('expired');
});

test('resume clears content when a suspended clock cannot establish freshness, before attempting offline recovery', async () => {
  const f = await fixture();
  f.offline();
  await act(async () => {
    f.owner.setActive(true);
  });
  vi.setSystemTime(Date.now() + day * 2);
  await act(async () => {
    window.dispatchEvent(new Event('pageshow'));
  });
  expect(screen.queryByText('Release this content')).not.toBeInTheDocument();
  expect(f.owner.getSnapshot().notifications).toMatchObject({
    status: 'unavailable',
    records: [],
  });
});

test.each([
  ['expiry', 'decrypt'],
  ['uncertain elapsed time', 'decrypt'],
  ['expiry', 'verify'],
  ['uncertain elapsed time', 'verify'],
] as const)(
  '%s during %s cannot restore readable content from changed or warm records',
  async (reason, operation) => {
    const f = await fixture();
    if (operation === 'decrypt') await f.changeRecord();
    let entered!: () => void;
    let release!: () => void;
    const started = new Promise<void>((resolve) => {
      entered = resolve;
    });
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    const hold = async <T,>(value: T) => {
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
    const pending = f.owner.check();
    await started;
    if (reason === 'expiry') await act(() => vi.advanceTimersByTimeAsync(1000));
    else vi.setSystemTime(Date.now() + day * 2);
    const statuses: string[] = [];
    f.owner.subscribe(() =>
      statuses.push(f.owner.getSnapshot().notifications.status),
    );
    await act(async () => {
      release();
      await pending;
    });
    expect(statuses).not.toContain('synced');
    expect(f.owner.getSnapshot().notifications.records).toEqual([]);
  },
);

test('missing authoritative time cannot display even a correctly signed snapshot after refresh', async () => {
  const f = await fixture();
  f.response({
    snapshot: { jws: f.snapshot, acceptedAt: f.acceptedAt },
    revision: 1,
    serverNow: Number.NaN,
  });
  const refreshed = f.makeOwner();
  await refreshed.check();
  expect(refreshed.getSnapshot().notifications).toEqual({
    status: 'unavailable',
    records: [],
  });
});

test.each([8_640_000_000_000_001, Number.MAX_SAFE_INTEGER])(
  'a receiver time of %d, beyond the latest displayable date, is rejected and the dashboard keeps the last verified snapshot',
  async (time) => {
    const f = await fixture();
    await f.renewEmpty(time);
    await act(() => f.owner.check());
    // The rejected time is never shown; the last verified snapshot stays.
    expect(f.owner.getSnapshot().notifications.acceptedAt).toBe(f.acceptedAt);
    expect(screen.getByText('Release this content')).toBeInTheDocument();
  },
);

test('after the receiver clock steps back, a newer phone snapshot is accepted without renewing an old one', async () => {
  const f = await fixture(60_000);
  const stepped = f.acceptedAt - 1000;
  await f.renewEmpty(stepped);
  await act(() => f.owner.check());
  expect(f.owner.getSnapshot().notifications).toMatchObject({
    status: 'synced',
    records: [],
    acceptedAt: stepped,
  });
  expect(screen.queryByText('Release this content')).not.toBeInTheDocument();
  const restarted = f.makeOwner();
  await restarted.check();
  expect(restarted.getSnapshot().notifications.acceptedAt).toBe(stepped);
  // The same revision still cannot change its acceptance time.
  await f.renewEmpty(stepped + 5000);
  await restarted.check();
  expect(restarted.getSnapshot().notifications.acceptedAt).toBe(stepped);
});

test('fetching and restarting do not renew an expired snapshot or decrypt its records', async () => {
  const f = await fixture(day);
  expect(f.recordReads()).toBe(0);
  expect(f.owner.getSnapshot().notifications.status).toBe('expired');
  const restarted = f.makeOwner();
  await restarted.check();
  expect(restarted.getSnapshot().notifications.status).toBe('expired');
  expect(f.recordReads()).toBe(0);
});

test('repeated cached freshness cannot restart the lifetime but a new empty phone observation can', async () => {
  const f = await fixture();
  await act(() => vi.advanceTimersByTimeAsync(500));
  await act(() => f.owner.check());
  await act(() => vi.advanceTimersByTimeAsync(500));
  expect(f.owner.getSnapshot().notifications.status).toBe('expired');
  const nextSync = await f.renewEmpty();
  await act(() => f.owner.check());
  expect(f.owner.getSnapshot().notifications).toMatchObject({
    status: 'synced',
    records: [],
    acceptedAt: nextSync,
  });
  await act(() => vi.advanceTimersByTimeAsync(1000));
  expect(f.owner.getSnapshot().notifications.status).toBe('synced');
});

test('scheduled polls read one session per check and skip the snapshot until the phone commits a new one', async () => {
  const f = await fixture(60_000);
  expect(f.reads()).toMatchObject({ session: 1, snapshots: 1 });
  await act(async () => {
    f.owner.setActive(true);
  });
  // A receiver that answers at once is read again at once, then every 3 s.
  await act(() => vi.advanceTimersByTimeAsync(6000));
  expect(f.reads()).toMatchObject({ session: 5, snapshots: 1 });
  expect(screen.getByText('Release this content')).toBeInTheDocument();

  await f.changeRecord();
  const records = f.recordReads();
  await act(() => vi.advanceTimersByTimeAsync(3000));
  await vi.waitFor(() =>
    expect(f.owner.getSnapshot().notifications.records[0]?.revision).toBe(2),
  );
  expect(f.reads()).toMatchObject({ session: 6, snapshots: 2 });
  expect(f.recordReads()).toBe(records + 1);
  expect(f.owner.getSnapshot().notifications.status).toBe('synced');

  await act(() => vi.advanceTimersByTimeAsync(3000));
  expect(f.reads()).toMatchObject({ session: 7, snapshots: 2 });
  await act(() => f.owner.check());
  expect(f.reads()).toMatchObject({ session: 8, snapshots: 3 });
});

test('a poll re-reads the snapshot once the server-time anchor is lost', async () => {
  const f = await fixture(60_000);
  await act(async () => {
    f.owner.setActive(true);
  });
  await act(() => vi.advanceTimersByTimeAsync(0));
  expect(f.reads().snapshots).toBe(1);
  vi.setSystemTime(Date.now() + day * 2);
  await act(async () => {
    window.dispatchEvent(new Event('pageshow'));
  });
  await vi.waitFor(() => expect(f.reads().snapshots).toBe(2));
});

test('receivers that do not report a snapshot revision have the snapshot read on every poll', async () => {
  const f = await fixture(60_000, 'synced', false, true);
  expect(f.reads().snapshots).toBe(1);
  await act(async () => {
    f.owner.setActive(true);
  });
  await vi.waitFor(() => expect(f.reads().snapshots).toBe(2));
});

test('a visible tab holds one session request and reads the snapshot only when the phone commits', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  expect(f.reads()).toEqual({ session: 1, snapshots: 1, held: 0 });
  await act(async () => {
    f.owner.setActive(true);
  });
  await act(() => vi.advanceTimersByTimeAsync(20_000));
  // One resume check, then a single held request; the 3 s timer stays local.
  expect(f.reads()).toEqual({ session: 3, snapshots: 1, held: 1 });
  await act(() => vi.advanceTimersByTimeAsync(5_100));
  // The unchanged 25 s answer runs no check and is replaced by the next hold.
  expect(f.reads()).toEqual({ session: 4, snapshots: 1, held: 2 });

  await f.changeRecord();
  f.wake();
  await vi.waitFor(() =>
    expect(f.owner.getSnapshot().notifications.records[0]?.revision).toBe(2),
  );
  // The woken answer is the check's session: no second session read.
  expect(f.reads()).toEqual({ session: 4, snapshots: 2, held: 2 });
  await act(() => vi.advanceTimersByTimeAsync(3_000));
  expect(f.reads()).toMatchObject({ session: 5, snapshots: 2, held: 3 });
});

test('hiding the tab cancels its held request and showing it resumes with a check', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => {
    f.owner.setActive(true);
  });
  await act(() => vi.advanceTimersByTimeAsync(0));
  expect(f.reads()).toEqual({ session: 3, snapshots: 1, held: 1 });
  Object.defineProperty(document, 'hidden', {
    configurable: true,
    value: true,
  });
  await act(async () => {
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await act(() => vi.advanceTimersByTimeAsync(60_000));
  expect(f.reads()).toEqual({ session: 3, snapshots: 1, held: 1 });
  Object.defineProperty(document, 'hidden', {
    configurable: true,
    value: false,
  });
  await act(async () => {
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await act(() => vi.advanceTimersByTimeAsync(0));
  expect(f.reads()).toEqual({ session: 5, snapshots: 1, held: 2 });
});

test('early unchanged answers and failures never long-poll faster than every 3 s', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  f.answerAtOnce();
  await act(async () => {
    f.owner.setActive(true);
  });
  await act(() => vi.advanceTimersByTimeAsync(8_999));
  // The resume check, then long-polls at 0, 3 and 6 s.
  expect(f.reads().session).toBe(5);
  f.offline();
  await act(() => vi.advanceTimersByTimeAsync(9_000));
  expect(f.reads().session).toBe(5);
  expect(f.owner.getSnapshot().notifications.status).toBe('synced');
});

test('connection diagnostics are absent by default, including after a failed check', async () => {
  const f = await fixture(60_000);
  render(<ConnectionDebug owner={f.owner} />);
  expect(f.owner.getSnapshot().connectionDebug).toBeUndefined();
  f.offline();
  await act(() => f.owner.check());
  expect(f.owner.getSnapshot().connectionDebug).toBeUndefined();
  expect(
    screen.queryByText('Connection debug · this tab'),
  ).not.toBeInTheDocument();
});

test('opted-in diagnostics distinguish a healthy long-poll wait from failure and show verified state', async () => {
  const f = await fixture(60_000, 'synced', false, false, true, true);
  render(<ConnectionDebug owner={f.owner} />);
  expect(screen.getByText('Connection debug · this tab')).toBeInTheDocument();
  expect(
    screen.getByText(/Snapshot verification completed · synced/),
  ).toBeInTheDocument();
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(20_000));
  expect(f.owner.getSnapshot().connectionDebug?.at(-1)?.message).toBe(
    'Long-poll wait started',
  );
  expect(
    f.owner
      .getSnapshot()
      .connectionDebug?.some(
        (event) => event.message === 'Session request failed',
      ),
  ).toBe(false);
  await act(() => vi.advanceTimersByTimeAsync(5_100));
  expect(f.owner.getSnapshot().connectionDebug).toContainEqual(
    expect.objectContaining({
      message: 'Session response received',
      durationMs: sessionWait.holdMs,
    }),
  );
  expect(f.reads().snapshots).toBe(1);
});

test('connection diagnostics record failed attempts and recovery without exposing exception or notification data', async () => {
  const f = await fixture(60_000, 'synced', false, false, true, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  f.offline();
  await act(async () => f.wake());
  await act(() => vi.advanceTimersByTimeAsync(3000));
  expect(f.owner.getSnapshot().connectionDebug).toContainEqual(
    expect.objectContaining({ message: 'Session request failed' }),
  );
  f.online();
  await act(() => vi.advanceTimersByTimeAsync(3000));
  // A newly started wait is not recovery evidence until its response arrives.
  expect(
    f.owner
      .getSnapshot()
      .connectionDebug?.some(
        (event) => event.message === 'Session request recovered',
      ),
  ).toBe(false);
  await act(() => vi.advanceTimersByTimeAsync(sessionWait.holdMs));
  const events = f.owner.getSnapshot().connectionDebug!;
  const failure = events.findIndex(
    (event) => event.message === 'Session request failed',
  );
  const retry = events.findIndex(
    (event) => event.message === 'Session retry started',
  );
  const recovery = events.findIndex(
    (event) => event.message === 'Session request recovered',
  );
  expect(failure).toBeGreaterThan(-1);
  expect(retry).toBeGreaterThan(failure);
  expect(recovery).toBeGreaterThan(retry);
  // A recovered unchanged session is not a new verified snapshot or phone renewal.
  expect(f.reads().snapshots).toBe(1);
  expect(
    events
      .slice(recovery)
      .some((event) => event.message === 'Snapshot verification completed'),
  ).toBe(false);
  for (const privateValue of [
    'Synthetic offline',
    'Private sample',
    'Release this content',
    'browserId',
    'installation',
    'receiver.example.ts.net',
    'Bearer',
  ])
    expect(JSON.stringify(events)).not.toContain(privateValue);
});

test('debug-only events do not re-render the notification list', async () => {
  const f = await fixture(60_000, 'synced', false, false, true, true);
  let commits = 0;
  render(
    <Profiler id="notifications" onRender={() => commits++}>
      <NotificationMirroring owner={f.owner} />
    </Profiler>,
  );
  const before = commits;
  const logged = f.owner.getSnapshot().connectionDebug!.length;
  await act(async () => {
    window.dispatchEvent(new Event('offline'));
    f.owner.setActive(true);
  });
  // Startup and offline events reach the log only.
  expect(f.owner.getSnapshot().connectionDebug!.length).toBeGreaterThan(logged);
  expect(commits).toBe(before);
});

test('a failed resume check does not relabel a concurrent healthy long-poll as recovered', async () => {
  const f = await fixture(60_000, 'synced', false, false, true, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  // The held wait is already in flight; only the resume check's own read fails.
  f.offline();
  await act(async () => window.dispatchEvent(new Event('online')));
  await act(() => vi.advanceTimersByTimeAsync(0));
  f.online();
  expect(f.owner.getSnapshot().connectionDebug).toContainEqual(
    expect.objectContaining({ message: 'Session request failed' }),
  );
  await act(() => vi.advanceTimersByTimeAsync(sessionWait.holdMs));
  const messages = f.owner
    .getSnapshot()
    .connectionDebug!.map((event) => event.message);
  expect(messages).not.toContain('Session request recovered');
  // The held wait's own answer is a plain response, not a recovery.
  expect(messages.at(-1)).toBe('Session response received');
});

test('a hidden tab keeps hearing of changes while desktop notifications are on, and stops once they are off', async () => {
  vi.stubGlobal('Notification', { permission: 'granted' });
  onTestFinished(() => {
    localStorage.clear();
    vi.unstubAllGlobals();
  });
  const f = await fixture(60_000, 'synced', false, false, true, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  Object.defineProperty(document, 'hidden', {
    configurable: true,
    value: true,
  });
  await act(async () => document.dispatchEvent(new Event('visibilitychange')));
  expect(
    f.owner.getSnapshot().connectionDebug!.map(({ message }) => message),
  ).not.toContain('Tab hidden; receiver checks paused');
  await f.changeRecord();
  f.wake();
  await vi.waitFor(() =>
    expect(f.owner.getSnapshot().notifications.records[0]?.revision).toBe(2),
  );

  localStorage.setItem('phone-relay-desktop-notifications', 'off');
  await act(() => vi.advanceTimersByTimeAsync(3_000));
  const before = f.reads();
  await act(() => vi.advanceTimersByTimeAsync(60_000));
  expect(f.reads()).toEqual(before);
});

test('a dormant tab keeps its list without asking the receiver, and reads it anew once active', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  await act(async () => f.owner.setDormant(true));
  const before = f.reads();
  const list = f.owner.getSnapshot().notifications;
  expect(list.records).toHaveLength(1);
  await f.changeRecord();
  f.wake();
  window.dispatchEvent(new Event('online'));
  await act(() => vi.advanceTimersByTimeAsync(60_000));
  expect(f.reads()).toEqual(before);
  expect(f.owner.getSnapshot().notifications).toBe(list);

  await act(async () => f.owner.setDormant(false));
  await vi.waitFor(() =>
    expect(f.owner.getSnapshot().notifications.records[0]?.revision).toBe(2),
  );
});

test('a dormant tab still clears its list 24 hours after the last sync', async () => {
  const f = await fixture();
  await act(async () => f.owner.setActive(true));
  await act(async () => f.owner.setDormant(true));
  await act(() => vi.advanceTimersByTimeAsync(1_001));
  expect(f.owner.getSnapshot().notifications).toMatchObject({
    status: 'expired',
    records: [],
  });
});

test('debug visibility cancellation is not recorded as a receiver failure and showing the tab rechecks', async () => {
  const f = await fixture(60_000, 'synced', false, false, true, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  Object.defineProperty(document, 'hidden', {
    configurable: true,
    value: true,
  });
  await act(async () => document.dispatchEvent(new Event('visibilitychange')));
  const hidden = f.owner.getSnapshot().connectionDebug!;
  expect(hidden).toContainEqual(
    expect.objectContaining({
      message: 'Tab hidden; receiver checks paused',
    }),
  );
  expect(hidden).toContainEqual(
    expect.objectContaining({
      message: 'Session wait cancelled',
    }),
  );
  expect(
    hidden.some((event) => event.message === 'Session request failed'),
  ).toBe(false);
  const before = f.reads().session;
  await act(() => vi.advanceTimersByTimeAsync(30_000));
  expect(f.reads().session).toBe(before);
  Object.defineProperty(document, 'hidden', {
    configurable: true,
    value: false,
  });
  await act(async () => document.dispatchEvent(new Event('visibilitychange')));
  await act(() => vi.advanceTimersByTimeAsync(0));
  expect(f.owner.getSnapshot().connectionDebug).toContainEqual(
    expect.objectContaining({
      message: 'Tab visible; checking receiver',
    }),
  );
  expect(f.reads().session).toBeGreaterThan(before);
});

test('a browser forgotten in another tab shows as unpaired at once, while its session wait is held', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  expect(f.reads().held).toBe(1);
  await act(async () => f.forgetElsewhere());
  await act(() => vi.advanceTimersByTimeAsync(0));
  expect(f.owner.getSnapshot().pairing).toMatchObject({
    status: 'unpaired',
    phoneEnrolled: true,
  });
  expect(f.owner.getSnapshot().notifications.records).toEqual([]);
});

test('a browser the phone no longer pins offers to forget it, not a pairing that cannot start', async () => {
  const f = await fixture(60_000, 'synced', false, false, true, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  f.replacePhone();
  await act(async () => f.wake());
  await act(() => vi.advanceTimersByTimeAsync(3000));
  expect(f.owner.getSnapshot().pairing.error).toContain('no longer authorized');
  expect(
    screen.queryByRole('button', { name: 'Pair this browser' }),
  ).not.toBeInTheDocument();
  expect(
    screen.getByRole('button', { name: 'Forget this browser' }),
  ).toBeInTheDocument();
});

test('a check that overlaps one still reading the snapshot leaves no newer commit unread', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  const release = f.holdSnapshots();
  const first = f.owner.check();
  await act(() => vi.advanceTimersByTimeAsync(0));
  // The phone commits and answers the held wait; that check overlaps the first.
  await f.renewEmpty();
  f.wake();
  await act(() => vi.advanceTimersByTimeAsync(0));
  release();
  await act(() => first);
  // The newer commit is read within a few seconds, not after the next one.
  await act(() => vi.advanceTimersByTimeAsync(5000));
  await act(() =>
    vi.waitFor(() =>
      expect(f.owner.getSnapshot().notifications.records).toEqual([]),
    ),
  );
});

test('a rejected pairing keeps its diagnostics and long-polls instead of rechecking every pass', async () => {
  const f = await fixture(60_000, 'synced', false, false, true, true);
  render(<ConnectionDebug owner={f.owner} />);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  f.replacePhone();
  await act(async () => f.wake());
  await act(() => vi.advanceTimersByTimeAsync(3000));
  expect(f.owner.getSnapshot().pairing).toMatchObject({
    status: 'unpaired',
    phoneEnrolled: true,
    error: expect.stringContaining('no longer authorized'),
  });
  // Logged before the rejection, so present only if the rejection kept the log.
  const verified = expect.objectContaining({
    message: 'Snapshot verification completed',
  });
  expect(f.owner.getSnapshot().connectionDebug).toContainEqual(verified);
  const first = f.owner.getSnapshot().connectionDebug![0]!;
  const before = f.reads().session;
  await act(() => vi.advanceTimersByTimeAsync(20_000));
  // An unchanged rejection is held by the receiver, not re-read every 3 s.
  expect(f.reads().session - before).toBeLessThanOrEqual(1);
  expect(f.owner.getSnapshot().connectionDebug![0]).toEqual(first);
  expect(f.owner.getSnapshot().connectionDebug).toContainEqual(verified);
  expect(screen.getByText('Connection debug · this tab')).toBeInTheDocument();
});

test('the connection debug panel lists events newest first', async () => {
  const f = await fixture(60_000, 'synced', false, false, false, true);
  render(<ConnectionDebug owner={f.owner} />);
  await act(() => vi.advanceTimersByTimeAsync(1000));
  await act(() => f.owner.check());
  const events = f.owner.getSnapshot().connectionDebug!;
  const items = within(
    screen.getByRole('list', { name: 'Connection debug events' }),
  ).getAllByRole('listitem');
  expect(items).toHaveLength(events.length);
  expect(items.map((item) => item.querySelector('time')!.dateTime)).toEqual(
    events.map((event) => new Date(event.at).toISOString()).reverse(),
  );
  expect(items[0]).toHaveTextContent(events.at(-1)!.message);
  expect(items.at(-1)).toHaveTextContent(events[0]!.message);
});

test('connection diagnostics retain only 100 events and clear on authorization loss and disposal', async () => {
  const f = await fixture(60_000, 'synced', false, false, false, true);
  render(<ConnectionDebug owner={f.owner} />);
  for (let index = 0; index < 60; index++) await act(() => f.owner.check());
  const events = f.owner.getSnapshot().connectionDebug!;
  expect(events).toHaveLength(100);
  expect(events[0]!.id).toBeGreaterThan(1);
  expect(events.at(-1)!.id - events[0]!.id).toBe(99);
  const replacement = f.makeOwner();
  expect(replacement.getSnapshot().connectionDebug).toBeUndefined();
  await act(() => replacement.check());
  expect(replacement.getSnapshot().connectionDebug).toHaveLength(3);
  expect(replacement.getSnapshot().connectionDebug![0]!.id).toBe(1);
  f.unauthorize();
  expect(f.owner.getSnapshot().connectionDebug).toBeUndefined();
  await act(async () => f.owner.close());
  expect(
    screen.queryByText('Connection debug · this tab'),
  ).not.toBeInTheDocument();
  expect(f.owner.getSnapshot().connectionDebug).toBeUndefined();
});

test('disposing a debug lifetime cancels its wait without letting late results restore the log', async () => {
  const f = await fixture(60_000, 'synced', false, false, true, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  await act(async () => f.owner.close());
  await act(() => vi.advanceTimersByTimeAsync(60_000));
  expect(f.owner.getSnapshot().connectionDebug).toBeUndefined();
});

test.each(['stopped', 'setup-required'])(
  'old %s controls remain distinct from expired synchronized content',
  async (state) => {
    const f = await fixture(day * 2, state);
    expect(f.owner.getSnapshot().notifications.status).toBe(state);
    expect(screen.queryByText(/Snapshot expired/)).not.toBeInTheDocument();
  },
);

test('synchronized empty snapshots expire too, without a claim about whether the phone is offline', async () => {
  const f = await fixture(day - 1000, 'synced', true);
  expect(screen.getByText('No notifications')).toBeInTheDocument();
  await act(() => vi.advanceTimersByTimeAsync(1000));
  expect(f.owner.getSnapshot().notifications.status).toBe('expired');
  fireEvent.click(screen.getByRole('button', { name: /details$/ }));
  expect(
    screen.getByText(/No successful phone sync in 24 hours/),
  ).not.toHaveTextContent(/offline/);
});
