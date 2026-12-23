import { expect, test } from 'vitest';
import {
  notificationStatus,
  pairingCardShown,
  pairingSteps,
  relayHops,
  relayLabel,
} from '../../src/web/dashboardStatus';
import type {
  CheckFailure,
  NotificationView,
  PairingView,
} from '../../src/web/mirroringViews';
import type { NotificationContent } from '../../src/tailnet/contracts';

const paired: PairingView = { status: 'paired', phoneEnrolled: true };
const record: NotificationContent = {
  protocol: 'phone-relay-pairing/1',
  owner: 'owner',
  origin: 'https://test.example.ts.net',
  installation: 'phone',
  epoch: 1,
  revision: 1,
  id: 'one',
  appName: 'Chat',
  appId: 'chat',
  title: 'Title',
  body: 'Body',
  notificationTime: 1,
  truncated: false,
};

test('every notification status has its headline and tone', () => {
  const expected: Record<
    NotificationView['status'],
    [headline: string, tone: string]
  > = {
    loading: ['Checking…', 'waiting'],
    pending: ['Waiting for the phone’s first sync', 'waiting'],
    unpaired: ['Pair this browser', 'action'],
    'authorization-required': ['Not your Tailscale login', 'action'],
    'setup-required': ['Phone setup needed', 'action'],
    stopped: ['Mirroring off on the phone', 'off'],
    expired: ['Out of date · no sync in 24 h', 'failed'],
    unavailable: ['Can’t reach the receiver', 'failed'],
    synced: ['Paired & synced', 'ok'],
  };
  for (const [status, [headline, tone]] of Object.entries(expected)) {
    const shown = notificationStatus(
      { status: status as NotificationView['status'], records: [] },
      { status: 'unpaired', phoneEnrolled: true },
    );
    expect(shown.headline, status).toBe(headline);
    expect(shown.tone, status).toBe(tone);
    expect(shown.headline.length).toBeLessThanOrEqual(40);
    expect(sentences(shown.details.reason ?? ''), status).toBeLessThanOrEqual(
      3,
    );
  }
});

const sentences = (text: string) => text.trim().split(/(?<=[.?!…])\s+/).length;

test('checking says only that it is checking', () => {
  for (const pairing of [
    { status: 'unpaired', phoneEnrolled: true },
    { status: 'loading', phoneEnrolled: null },
  ] satisfies PairingView[]) {
    const shown = notificationStatus(
      {
        status: pairing.status === 'loading' ? 'unpaired' : 'loading',
        records: [],
      },
      pairing,
    );
    expect(shown.headline).toBe('Checking…');
    expect(shown.details.reason).not.toMatch(/encrypted|secure/i);
  }
});

test('no notification status explains itself away', () => {
  for (const status of [
    'synced',
    'expired',
    'unavailable',
    'unpaired',
  ] as const) {
    for (const records of [[], [record]]) {
      const reason = notificationStatus(
        { status, records, acceptedAt: 1 },
        { status: 'unpaired', phoneEnrolled: false },
      ).details.reason;
      expect(reason, status).not.toMatch(
        /not proof|does not prove|not guaranteed|not confirmed|not assumed/i,
      );
    }
  }
});

// Phone, link, receiver, link, browser: what the browser can tell about each part of the relay.
test('the relay dots mark the part of the relay each notification status is about', () => {
  const expected: Record<NotificationView['status'], string> = {
    synced: 'ok ok ok ok ok',
    loading: 'unknown unknown waiting waiting ok',
    pending: 'waiting waiting ok ok ok',
    stopped: 'off off ok ok ok',
    'setup-required': 'action action ok ok ok',
    expired: 'failed failed ok ok ok',
    unavailable: 'unknown unknown failed failed ok',
    unpaired: 'unknown unknown ok action action',
    'authorization-required': 'unknown unknown ok action action',
  };
  for (const [status, hops] of Object.entries(expected)) {
    const shown = relayHops(
      { status: status as NotificationView['status'], records: [] },
      { status: 'unpaired', phoneEnrolled: true },
    );
    expect(
      [
        shown.phone,
        shown.phoneLink,
        shown.receiver,
        shown.browserLink,
        shown.browser,
      ].join(' '),
      status,
    ).toBe(hops);
  }
});

test('while pairing, the relay dots point at the phone or this browser', () => {
  const unpaired: NotificationView = { status: 'unpaired', records: [] };
  const hops = (pairing: PairingView) => {
    const shown = relayHops(unpaired, pairing);
    return [
      shown.phone,
      shown.phoneLink,
      shown.receiver,
      shown.browserLink,
      shown.browser,
    ].join(' ');
  };
  expect(hops({ status: 'loading', phoneEnrolled: null })).toBe(
    'unknown unknown waiting waiting ok',
  );
  expect(hops({ status: 'pending', phoneEnrolled: true })).toBe(
    'action action ok waiting waiting',
  );
  expect(hops({ status: 'unpaired', phoneEnrolled: false })).toBe(
    'action action ok action action',
  );
});

test('the relay label says in words what each dot shows', () => {
  expect(
    relayLabel(relayHops({ status: 'expired', records: [] }, paired)),
  ).toBe('Phone: Failed, receiver: OK, this browser: OK');
  expect(
    relayLabel(relayHops({ status: 'unavailable', records: [] }, paired)),
  ).toBe('Phone: unknown, receiver: Failed, this browser: OK');
  expect(
    relayLabel(
      relayHops(
        { status: 'unpaired', records: [] },
        {
          status: 'unpaired',
          phoneEnrolled: true,
        },
      ),
    ),
  ).toBe('Phone: unknown, receiver: OK, this browser: Action needed');
});

test('a synced status names only the phone’s sync time', () => {
  const acceptedAt = new Date(2026, 10, 27, 22, 14).getTime();
  const shown = notificationStatus(
    {
      status: 'synced',
      records: [record],
      acceptedAt,
    },
    paired,
  );
  expect(shown.headline).toBe(
    `Paired & synced · ${new Date(acceptedAt).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })}`,
  );
});

test('unavailable with a last verified snapshot says the list is from the last sync', () => {
  expect(
    notificationStatus(
      { status: 'unavailable', records: [record], acceptedAt: 1000 },
      paired,
    ).details.reason,
  ).toMatch(/Showing the notifications from the last sync/);
});

test('only a receiver out of reach points at Tailscale; any other failed check gives its own reason', () => {
  const shown = (kind: CheckFailure['kind'], message: string) => {
    const view: NotificationView = {
      status: 'unavailable',
      records: [],
      failure: { kind, message },
    };
    const { headline, details } = notificationStatus(view, paired);
    return [headline, details.reason, relayLabel(relayHops(view, paired))];
  };
  expect(shown('unreachable', 'Can’t reach the receiver.')).toEqual([
    'Can’t reach the receiver',
    'Check Tailscale on this device.',
    'Phone: unknown, receiver: Failed, this browser: OK',
  ]);
  expect(shown('refused', 'Receiver unavailable (HTTP 502).')).toEqual([
    'The receiver reported an error',
    'Receiver unavailable (HTTP 502).',
    'Phone: unknown, receiver: Failed, this browser: OK',
  ]);
  expect(shown('unverified', 'Notification verification failed.')).toEqual([
    'Couldn’t verify the notifications',
    'Notification verification failed.',
    'Phone: unknown, receiver: OK, this browser: Failed',
  ]);
  expect(shown('storage', 'Close other tabs.')).toEqual([
    'Browser storage unavailable',
    'Close other tabs.',
    'Phone: unknown, receiver: unknown, this browser: Failed',
  ]);
});

test('an unpaired browser is told the next pairing step', () => {
  const unpaired = { status: 'unpaired' as const, records: [] };
  expect(
    notificationStatus(unpaired, { status: 'unpaired', phoneEnrolled: true })
      .headline,
  ).toBe('Pair this browser');
  expect(
    notificationStatus(unpaired, { status: 'unpaired', phoneEnrolled: false }),
  ).toMatchObject({ headline: 'Set up the phone first', tone: 'action' });
  expect(
    notificationStatus(unpaired, { status: 'unpaired', phoneEnrolled: false })
      .details.reason,
  ).toMatch(/from your receiver/);
  expect(
    notificationStatus(unpaired, {
      status: 'pending',
      phoneEnrolled: true,
    }),
  ).toMatchObject({ headline: 'Approve on the phone', tone: 'action' });
  expect(
    notificationStatus(unpaired, { status: 'loading', phoneEnrolled: null }),
  ).toMatchObject({ headline: 'Checking…', tone: 'waiting' });
});

test('a synced status says what the dashboard shows and when it clears', () => {
  const reason = notificationStatus(
    { status: 'synced', records: [record], acceptedAt: 1 },
    paired,
  ).details.reason;
  expect(reason).toMatch(/what is on your phone now/);
  expect(reason).toMatch(/24 hours after the last successful phone sync/);
  expect(reason).not.toMatch(/sort|fold/i);
});

test('the pairing steps show how far this browser got', () => {
  expect(pairingSteps({ status: 'unpaired', phoneEnrolled: true })).toEqual([
    'current',
    'not-reached',
    'not-reached',
  ]);
  expect(pairingSteps({ status: 'pending', phoneEnrolled: true })).toEqual([
    'done',
    'current',
    'not-reached',
  ]);
  expect(pairingSteps(paired)).toEqual(['done', 'done', 'done']);
  expect(pairingSteps({ status: 'loading', phoneEnrolled: null })).toEqual([
    'not-reached',
    'not-reached',
    'not-reached',
  ]);
});

test('the pairing card replaces the list only while this browser is not paired', () => {
  const list = { status: 'synced' as const, records: [record], acceptedAt: 1 };
  expect(pairingCardShown(paired, list)).toBe(false);
  expect(
    pairingCardShown({ status: 'loading', phoneEnrolled: null }, list),
  ).toBe(false);
  expect(
    pairingCardShown(
      { status: 'unpaired', phoneEnrolled: true },
      { status: 'unpaired', records: [] },
    ),
  ).toBe(true);
  expect(
    pairingCardShown(
      { status: 'pending', phoneEnrolled: true },
      { status: 'unpaired', records: [] },
    ),
  ).toBe(true);
  // A paired browser that cannot reach the receiver keeps its last verified list.
  expect(
    pairingCardShown(
      { status: 'unavailable', phoneEnrolled: true, error: 'Offline' },
      { status: 'unavailable', records: [record], acceptedAt: 1 },
    ),
  ).toBe(false);
  // A pairing failure with nothing to show keeps the card and its error visible.
  expect(
    pairingCardShown(
      { status: 'unavailable', phoneEnrolled: true, error: 'QR expired.' },
      { status: 'unpaired', records: [] },
    ),
  ).toBe(true);
  // Rejected owner authorization is the status line's to explain.
  expect(
    pairingCardShown(
      { status: 'unavailable', phoneEnrolled: null, error: 'Rejected' },
      { status: 'authorization-required', records: [] },
    ),
  ).toBe(false);
});
