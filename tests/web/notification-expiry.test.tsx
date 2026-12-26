// @vitest-environment happy-dom
import { act, cleanup, render, screen, within } from '@testing-library/react';
import '@testing-library/jest-dom/vitest';
import { Profiler } from 'react';
import { afterEach, expect, onTestFinished, test, vi } from 'vitest';
import { Dashboard } from '../../src/web/Dashboard';
import { ConnectionDebug } from '../../src/web/ConnectionDebug';
import { MirroringLifetime } from '../../src/web/mirroringLifetime';
import type { VaultChange } from '../../src/web/mirroringPairingVault';
import type { PairedBrowser } from '../../src/web/mirroringPairing';
import {
  MirroringAuthorizationError,
  ReceiverError,
} from '../../src/web/mirroringRequest';
import { sessionWait } from '../../src/tailnet/contracts';
import { day, snapshotReceiver } from './snapshotReceiver';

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
  const receiver = await snapshotReceiver(age, state, empty);
  const { browser, phone, context } = receiver;
  let offline = false;
  /** The host is gone: requests, held ones too, run into their timeout. */
  let silent = false;
  let refusal: Error | undefined;
  let authorized = true;
  const reads = { session: 0, held: 0 };
  // Long-poll receiver: `after=` equal to the current version holds until woken,
  // 25 s pass or the browser aborts; `answerAtOnce` simulates the held-request cap.
  const wakers = new Set<() => void>();
  let answerAtOnce = false;
  let phoneReplaced = false;
  /** Another tab forgot this browser: storage holds a new, empty generation. */
  let forgotten = false;
  // Like the real vault, a changing save notifies this tab's listeners with its source.
  const changes = new Set<(change: VaultChange) => void>();
  let announcements = 0;
  let slowVault = false;
  const vault = {
    load: async () => {
      if (slowVault) await new Promise((resolve) => setImmediate(resolve));
      return forgotten
        ? { generation: 1, profile: null }
        : { generation: 0, profile: browser.profile };
    },
    save: async (
      owner: string,
      _generation: number,
      value: PairedBrowser,
      _current?: () => boolean,
      source?: object,
    ) => {
      const changed = JSON.stringify(value) !== JSON.stringify(browser.profile);
      browser.profile = value;
      if (changed)
        for (const listener of changes)
          listener({ owner, type: 'changed', ...(source ? { source } : {}) });
      return true;
    },
    forget: async () => ({ deleted: true, notified: true }),
    announceRevocation: (owner: string, source: object) => {
      announcements++;
      for (const listener of changes)
        listener({ owner, type: 'revoked', source });
    },
    onChange: (listener: (change: VaultChange) => void) => {
      changes.add(listener);
      return () => {
        changes.delete(listener);
      };
    },
  };
  const makeOwner = () => {
    const owner = new MirroringLifetime(
      browser.profile.owner,
      browser.profile.origin,
      () => vault,
      async <T,>(
        path: string,
        _body?: unknown,
        _current?: unknown,
        options?: { signal?: AbortSignal; timeoutMs?: number },
      ): Promise<T> => {
        const timeout = async () => {
          await new Promise((resolve) => {
            setTimeout(resolve, options?.timeoutMs ?? 15_000);
            options?.signal?.addEventListener('abort', resolve);
          });
          throw new ReceiverError('Can’t reach the receiver.', false);
        };
        if (silent) await timeout();
        if (offline)
          throw new ReceiverError('Can’t reach the receiver.', false);
        if (refusal) throw refusal;
        if (!path.startsWith('/session')) return receiver.answer<T>(path);
        reads.session++;
        const after = new URL(path, browser.profile.origin).searchParams.get(
          'after',
        );
        if (
          longPollReceiver &&
          after === `v${receiver.response().revision}` &&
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
          if (silent) await timeout();
          if (offline)
            throw new ReceiverError('Can’t reach the receiver.', false);
        }
        const { revision } = receiver.response();
        return {
          ...context,
          phone: {
            installation: phoneReplaced ? 'replacement' : phone.installation,
            publicKey: browser.profile.phoneKey,
          },
          recipients: [
            {
              browserId: browser.profile.browserId,
              publicKey: browser.profile.publicKey,
            },
          ],
          ...(legacyReceiver ? {} : { snapshotRevision: revision }),
          ...(longPollReceiver ? { version: `v${revision}` } : {}),
        } as T;
      },
      () => authorized,
      debugConnection,
    );
    owners.push(owner);
    return owner;
  };
  const owner = makeOwner();
  render(<Dashboard owner={owner} />);
  await act(() => owner.check());
  return {
    owner,
    makeOwner,
    acceptedAt: receiver.acceptedAt,
    recordReads: () => receiver.reads.records,
    reads: () => ({
      session: reads.session,
      snapshots: receiver.reads.snapshots,
      held: reads.held,
    }),
    wake: () => {
      for (const done of [...wakers]) done();
    },
    holdSnapshots: receiver.holdSnapshots,
    answerAtOnce: () => {
      answerAtOnce = true;
    },
    /** Each load takes a task of its own, as IndexedDB's do. */
    slowVault: () => {
      slowVault = true;
    },
    offline: () => {
      offline = true;
    },
    online: () => {
      offline = false;
    },
    silence: () => {
      silent = true;
    },
    refuse: (error: Error) => {
      refusal = error;
    },
    unauthorize: () => {
      authorized = false;
    },
    forgetElsewhere: () => {
      forgotten = true;
      for (const listener of changes)
        listener({ owner: browser.profile.owner, type: 'changed' });
    },
    announcements: () => announcements,
    /** Another tab's announcement arrives, however old it is. */
    revokedElsewhere: () => {
      for (const listener of changes)
        listener({ owner: browser.profile.owner, type: 'revoked' });
    },
    replacePhone: () => {
      phoneReplaced = true;
      receiver.setResponse({
        ...receiver.response(),
        revision: receiver.response().revision + 1,
      });
    },
    response: receiver.setResponse,
    snapshot: receiver.snapshot,
    changeRecord: receiver.changeRecord,
    renewEmpty: receiver.renewEmpty,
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

test('a failed check gives the receiver’s reason, or that its snapshot could not be verified', async () => {
  const f = await fixture(60_000);
  const { response } = f;
  response({ snapshot: null, revision: 2, serverNow: Number.NaN });
  await act(() => f.owner.check());
  expect(screen.getByRole('status')).toHaveTextContent(
    'Couldn’t verify the notifications',
  );
  f.refuse(new ReceiverError('Database is locked', true));
  await act(() => f.owner.check());
  expect(screen.getByRole('status')).toHaveTextContent(
    'The receiver reported an error',
  );
  expect(f.owner.getSnapshot().notifications).toMatchObject({
    failure: { kind: 'refused', message: 'Database is locked' },
  });
  expect(document.body).not.toHaveTextContent('Check Tailscale');
  // The last verified list stays.
  expect(f.owner.getSnapshot().notifications.records).toHaveLength(1);
});

test('after a sleep the dashboard is checking, not out of reach', async () => {
  const f = await fixture(60_000);
  vi.setSystemTime(Date.now() + 2 * 3_600_000);
  await act(async () => f.owner.setActive(true));
  f.offline();
  expect(screen.queryByText('Can’t reach the receiver')).toBeNull();
});

test('a login refused while pushing or dismissing is the reason given', async () => {
  const f = await fixture(60_000);
  const [record] = f.owner.getSnapshot().notifications.records;
  const refused = 'The receiver refused this Tailscale login.';
  f.refuse(new MirroringAuthorizationError(refused));
  await expect(f.owner.pushText('id', 'text')).rejects.toThrow(refused);
  await expect(f.owner.removeText('id')).rejects.toThrow(refused);
  await expect(act(() => f.owner.dismiss(record!))).rejects.toThrow(refused);
  // Also when the computer slept first, so the login is refused while reading the time.
  vi.setSystemTime(Date.now() + 2 * 3_600_000);
  await expect(act(() => f.owner.pushText('id', 'text'))).rejects.toThrow(
    refused,
  );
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

test('a held request that keeps failing gives the reason and keeps the last list', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(5_000));
  f.offline();
  await act(async () => f.wake());
  await act(() => vi.advanceTimersByTimeAsync(9_000));
  expect(screen.getByRole('status')).toHaveTextContent('Paired & synced');
  await act(() => vi.advanceTimersByTimeAsync(4_000));
  expect(screen.getByRole('status')).toHaveTextContent(
    'Can’t reach the receiver',
  );
  expect(screen.getByText(/^Last verified sync · /)).toBeInTheDocument();
  expect(screen.getByText('Release this content')).toBeInTheDocument();
  // The reason follows the failure: the host is back, its receiver isn't.
  f.online();
  f.refuse(new ReceiverError('Receiver unavailable (HTTP 502).', true));
  await act(() => vi.advanceTimersByTimeAsync(3_000));
  expect(screen.getByRole('status')).toHaveTextContent(
    'The receiver reported an error',
  );
});

test('short drops that the next retry makes good show no error, however close together', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(5_000));
  const statuses = new Set<string>();
  f.owner.subscribe(() => {
    statuses.add(f.owner.getSnapshot().notifications.status);
  });
  for (let drop = 0; drop < 2; drop++) {
    f.offline();
    await act(async () => f.wake());
    await act(() => vi.advanceTimersByTimeAsync(1_000));
    f.online();
    // Long enough for the retry, but shorter than the receiver holds a request.
    await act(() => vi.advanceTimersByTimeAsync(15_000));
  }
  expect(statuses).not.toContain('unavailable');
  expect(f.owner.getSnapshot().notifications.status).toBe('synced');
});

test('a receiver that stops answering shows within a minute', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(5_000));
  f.silence();
  await act(async () => f.wake());
  await act(() => vi.advanceTimersByTimeAsync(60_000));
  expect(screen.getByRole('status')).toHaveTextContent(
    'Can’t reach the receiver',
  );
});

test('an unchanged session returns the status to synced at the next retry', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(5_000));
  f.offline();
  await act(async () => f.wake());
  await act(() => vi.advanceTimersByTimeAsync(20_000));
  expect(f.owner.getSnapshot()).toMatchObject({
    pairing: { status: 'unavailable' },
    notifications: { status: 'unavailable' },
  });
  f.online();
  await act(() => vi.advanceTimersByTimeAsync(sessionWait.minIntervalMs));
  await vi.waitFor(() =>
    expect(f.owner.getSnapshot()).toMatchObject({
      pairing: { status: 'paired' },
      notifications: { status: 'synced' },
    }),
  );
  // The retries stop, and one request is held again.
  const { held } = f.reads();
  await act(() => vi.advanceTimersByTimeAsync(20_000));
  expect(f.reads().held).toBe(held + 1);
});

test('hiding the tab during a retry, which cancels it, is not a failure', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(5_000));
  f.offline();
  await act(async () => f.wake());
  f.silence();
  // The retry is still waiting for its answer 12 s after the first failure.
  await act(() => vi.advanceTimersByTimeAsync(12_000));
  Object.defineProperty(document, 'hidden', {
    configurable: true,
    value: true,
  });
  await act(async () => {
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await act(() => vi.advanceTimersByTimeAsync(60_000));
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
  await act(() => vi.advanceTimersByTimeAsync(2_999));
  // The network being back is not recovery evidence until a retry is answered.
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
    'reach the receiver',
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
      <Dashboard owner={f.owner} />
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

test('a row comes back when the phone acknowledged its dismissal before any session listed it', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  const [record] = f.owner.getSnapshot().notifications.records;
  await act(() => f.owner.dismiss(record!));
  expect(f.owner.getSnapshot().dismissals).toHaveLength(1);
  // Nothing is waiting anymore, so the session reads as it did before and no change ends its wait.
  await act(() => vi.advanceTimersByTimeAsync(sessionWait.holdMs + 5_000));
  await vi.waitFor(() =>
    expect(f.owner.getSnapshot().dismissals).toHaveLength(0),
  );
});

test('a revocation one tab learns of clears the others, which stay clear without a network', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  const dormant = f.makeOwner();
  await act(() => dormant.check());
  dormant.setDormant(true);
  expect(dormant.getSnapshot().notifications.records).toHaveLength(1);
  f.replacePhone();
  await act(() => f.owner.check());
  const cleared = {
    pairing: { status: 'unpaired', mustForget: true },
    notifications: { records: [] },
  };
  expect(f.owner.getSnapshot()).toMatchObject(cleared);
  expect(dormant.getSnapshot()).toMatchObject(cleared);

  f.offline();
  dormant.setDormant(false);
  await act(() => dormant.check());
  expect(dormant.getSnapshot().notifications.records).toEqual([]);
});

test('without Web Locks, tabs that all check announce a revocation once', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  const other = f.makeOwner();
  await act(() => other.check());
  f.replacePhone();
  for (const tab of [f.owner, other, f.owner, other])
    await act(() => tab.check());
  expect(f.announcements()).toBe(1);
});

test('an announced revocation that no longer holds hides the notifications only until the check it starts', async () => {
  const f = await fixture(60_000, 'synced', false, false, true);
  await act(async () => f.owner.setActive(true));
  await act(() => vi.advanceTimersByTimeAsync(0));
  act(() => f.revokedElsewhere());
  expect(f.owner.getSnapshot().notifications.records).toEqual([]);
  // Within a second, so long before the held request would end.
  await act(() =>
    vi.waitFor(() =>
      expect(f.owner.getSnapshot().notifications.records).toHaveLength(1),
    ),
  );
});

test.each(['fast', 'slow'])(
  'with %s storage, a rejected pairing keeps its diagnostics and long-polls instead of rechecking every pass',
  async (storage) => {
    const f = await fixture(60_000, 'synced', false, false, true, true);
    if (storage === 'slow') f.slowVault();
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
  },
);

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
