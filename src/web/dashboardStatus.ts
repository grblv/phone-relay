import type {
  CheckFailure,
  NotificationView,
  PairingView,
} from './mirroringViews.js';
import { clockTime } from './RelativeTime.js';
import { type Status, type Tone, toneNames } from './StatusLine.js';

const about =
  'This shows what is on your phone now. Choose what is sent in Select apps on the phone. It clears 24 hours after the last successful phone sync.';

function status(headline: string, tone: Tone, reason: string): Status {
  return { headline, tone, details: { reason } };
}
const checking = (reason: string): Status => ({
  ...status('Checking…', 'waiting', reason),
  loading: true,
});

const failureHeadlines: Record<CheckFailure['kind'], string> = {
  unreachable: 'Can’t reach the receiver',
  refused: 'The receiver reported an error',
  unverified: 'Couldn’t verify the notifications',
  storage: 'Browser storage unavailable',
};
const unreachable: CheckFailure = { kind: 'unreachable', message: '' };

/** The notification status line: one headline and tone, with today's explanation in the details. */
export function notificationStatus(
  view: NotificationView,
  pairing: PairingView,
): Status {
  switch (view.status) {
    case 'loading':
      return checking('Checking for notifications…');
    case 'unpaired':
      if (pairing.status === 'loading')
        return checking('Checking whether this browser is paired…');
      // Approved a moment ago; its first check is on the way.
      if (pairing.status === 'paired')
        return checking('Checking for notifications…');
      if (pairing.status === 'pending')
        return status(
          'Approve on the phone',
          'action',
          'Scan this QR in Phone Relay on your unlocked phone and approve it. The QR works for five minutes; keep it private.',
        );
      if (pairing.phoneEnrolled === false)
        return status(
          'Set up the phone first',
          'action',
          'Set up Phone Relay on your phone with the enrollment QR from your receiver.',
        );
      return status(
        'Pair this browser',
        'action',
        'Show a pairing QR here and approve it in Phone Relay on your unlocked phone.',
      );
    case 'authorization-required':
      return status(
        'Not your Tailscale login',
        'action',
        'Your receiver refused this Tailscale login. Open the dashboard from a device signed in to your tailnet account.',
      );
    case 'pending':
      return status(
        'Waiting for the phone’s first sync',
        'waiting',
        'Turn on Mirror notifications in Phone Relay’s settings on the phone and allow notification access.',
      );
    case 'stopped':
      return status(
        'Mirroring off on the phone',
        'off',
        'This browser stays paired. Turn mirroring on in Phone Relay to see your notifications again.',
      );
    case 'setup-required':
      return status(
        'Phone setup needed',
        'action',
        'Allow notification access for Phone Relay on the phone. Paired browsers stay paired.',
      );
    case 'synced':
      return status(
        view.acceptedAt === undefined
          ? 'Paired & synced'
          : `Paired & synced · ${clockTime(view.acceptedAt)}`,
        'ok',
        about,
      );
    case 'expired':
      return status(
        'Out of date · no sync in 24 h',
        'failed',
        'No successful phone sync in 24 hours, so the notifications are hidden. Open Phone Relay on the phone and check Tailscale there.',
      );
    case 'unavailable': {
      const { kind, message } = view.failure ?? unreachable;
      const reason =
        kind === 'unreachable' ? 'Check Tailscale on this device.' : message;
      return status(
        failureHeadlines[kind],
        'failed',
        view.acceptedAt
          ? `Showing the notifications from the last sync. ${reason}`
          : reason,
      );
    }
  }
}

/** One step of pairing this browser: show code, approve on the phone, confirmed. */
export type StepState = 'done' | 'current' | 'not-reached';

export function pairingSteps(pairing: PairingView): StepState[] {
  switch (pairing.status) {
    case 'paired':
      return ['done', 'done', 'done'];
    case 'pending':
      return ['done', 'current', 'not-reached'];
    case 'unpaired':
      return ['current', 'not-reached', 'not-reached'];
    default:
      return pairing.code
        ? ['done', 'current', 'not-reached']
        : ['not-reached', 'not-reached', 'not-reached'];
  }
}

/** Whether pairing takes the notifications' place: this browser holds no pairing, and that is known. */
export function pairingCardShown(
  pairing: PairingView,
  notifications: NotificationView,
): boolean {
  return (
    notifications.status === 'unpaired' &&
    pairing.status !== 'loading' &&
    pairing.status !== 'paired'
  );
}

/** What this browser can tell about one part of the relay: a tone, or `unknown` when it cannot see that far. */
export type HopState = Tone | 'unknown';

/** The phone, the receiver and this browser, and the two links between them. */
export interface RelayHops {
  phone: HopState;
  phoneLink: HopState;
  receiver: HopState;
  browserLink: HopState;
  browser: HopState;
}

function hops(
  phone: HopState,
  receiver: HopState,
  browser: HopState,
  phoneLink: HopState = phone,
  browserLink: HopState = browser,
): RelayHops {
  return { phone, phoneLink, receiver, browserLink, browser };
}

/**
 * Where the relay breaks once a check has failed or the phone hasn't synced for too long.
 * The phone's dot reflects its last sync, never whether it is online now.
 */
export function relayHops({
  status,
  failure,
}: Pick<NotificationView, 'status' | 'failure'>): RelayHops {
  if (status === 'expired') return hops('failed', 'ok', 'ok');
  switch (failure?.kind) {
    case 'refused':
      return hops('unknown', 'failed', 'ok');
    case 'unverified':
      return hops('unknown', 'ok', 'failed', 'unknown', 'ok');
    case 'storage':
      return hops('unknown', 'unknown', 'failed', 'unknown', 'unknown');
    default:
      return hops('unknown', 'failed', 'ok', 'unknown', 'failed');
  }
}

const hopWords: Record<HopState, string> = { ...toneNames, unknown: 'unknown' };

/** The relay row in words, for screen readers. */
export function relayLabel(relay: RelayHops): string {
  return `Phone: ${hopWords[relay.phone]}, receiver: ${hopWords[relay.receiver]}, this browser: ${hopWords[relay.browser]}`;
}
