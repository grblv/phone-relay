import {
  acceptPhoneApproval,
  browserDescription,
  browserPairingCode,
  newBrowserIdentity,
  sameKey,
  type PairedBrowser,
  type PendingBrowser,
  type PendingPairing,
} from './mirroringPairing.js';
import type {
  BrowserPairingProfile,
  ForgetResult,
} from './mirroringPairingVault.js';
import {
  pairingLifetimeMs,
  type PairingResult,
  type PairingSession,
} from '../tailnet/contracts.js';
import type { PairingView } from './mirroringViews.js';

export type PairingRow = {
  generation: number;
  profile: BrowserPairingProfile | null;
};

/**
 * What one pass needs from the mirroring lifetime. Every port is fenced to that
 * pass: once the lifetime ends or its storage changes, they throw.
 */
export type PairingPorts = {
  load(): Promise<PairingRow>;
  /** Re-reads the row; throws if its generation, identity or phase moved on. */
  guard(
    generation: number,
    profile?: BrowserPairingProfile,
  ): Promise<PairingRow>;
  persist(
    profile: BrowserPairingProfile,
    generation: number,
  ): Promise<BrowserPairingProfile>;
  session(
    generation: number,
    profile?: BrowserPairingProfile,
  ): Promise<PairingSession>;
  send<T>(path: string, body?: unknown): Promise<T>;
  /** Deletes an expired pending pairing, if it is still the stored one. */
  forget(profile: PendingBrowser | PendingPairing): Promise<ForgetResult>;
  show(view: PairingView): void;
  /** The receiver no longer recognises this browser's pairing, or has no phone. */
  unpin(phoneEnrolled: boolean): void;
  shown(): PairingView;
};

const expired =
  'QR expired. A completed pairing recovers by itself; otherwise forget and pair again.';
const unavailable =
  'Pairing is unavailable or could not be verified. Check the private receiver, the Tailscale login and browser storage. Phone Relay keeps retrying; you can also forget and pair again.';

/**
 * A browser's pairing with the enrolled phone, from a fresh identity through its
 * pairing request, the phone's approval and the confirmation to a pinned phone.
 */
export class BrowserPairing {
  constructor(
    private readonly owner: string,
    private readonly origin: string,
  ) {}

  /** The local QR lifetime has passed; the receiver's answer is not needed. */
  private lapsed(profile: PendingBrowser | PendingPairing) {
    return 'request' in profile
      ? profile.localExpiresAt <= Date.now()
      : profile.createdAt + pairingLifetimeMs <= Date.now();
  }

  /**
   * One pass: reads the session and takes the next step the stored profile
   * allows. `start` creates a pairing when there is none. Throws when a step
   * fails; `failed` gives the view for that.
   */
  async advance(ports: PairingPorts, start: boolean) {
    const row = await ports.load();
    let profile = row.profile;
    // A started confirmation can still complete after the QR expires.
    if (
      profile &&
      !('phoneKey' in profile) &&
      !('request' in profile && profile.confirmationStarted) &&
      this.lapsed(profile)
    ) {
      await this.forgetExpired(ports, profile);
      return;
    }
    const session = await ports.session(row.generation, profile ?? undefined);
    if (!session.phone) {
      ports.unpin(false);
      return;
    }
    if (profile && 'phoneKey' in profile) {
      if (!pinned(profile, session)) ports.unpin(true);
      else ports.show(pairedView(profile));
      return;
    }
    if (!profile && !start) {
      const shown = ports.shown();
      ports.show({
        status: 'unpaired',
        phoneEnrolled: true,
        error: shown.status === 'unpaired' ? shown.error : undefined,
      });
      return;
    }
    if (!profile) {
      const draft = await newBrowserIdentity(
        this.owner,
        this.origin,
        async () => {
          const latest = await ports.guard(row.generation);
          if (latest.profile)
            throw new Error('Another pairing already started.');
        },
      );
      await ports.guard(row.generation);
      profile = await ports.persist(draft, row.generation);
    }
    if ('phoneKey' in profile) return;
    if (!('request' in profile)) {
      const result = await ports.send<PairingResult>('/pairings', {
        browserId: profile.browserId,
        publicKey: profile.publicKey,
        commitment: profile.commitment,
        confirmationCommitment: profile.confirmationCommitment,
      });
      await ports.guard(row.generation, profile);
      profile = await ports.persist(
        browserPairingCode(profile, result).profile,
        row.generation,
      );
    }
    if (!('request' in profile)) return;
    if (profile.request.installation !== session.phone.installation)
      throw new Error('Phone replaced.');
    const request = profile;
    const result = await ports.send<PairingResult>(
      `/pairings/${request.request.requestId}`,
    );
    await ports.guard(row.generation, request);
    if (result.status === 'approved' || result.status === 'paired') {
      const paired = await acceptPhoneApproval(request, result, async () => {
        await ports.guard(row.generation, request);
      });
      await ports.guard(row.generation, request);
      const pending = { ...request, confirmationStarted: true };
      await ports.persist(pending, row.generation);
      const confirmed = await ports.send<PairingResult>('/confirmations', {
        requestId: request.request.requestId,
        token: request.confirmationToken,
      });
      await ports.guard(row.generation, pending);
      if (confirmed.status !== 'paired')
        throw new Error('Confirmation missing.');
      await acceptPhoneApproval(pending, confirmed, async () => {
        await ports.guard(row.generation, pending);
      });
      await ports.guard(row.generation, pending);
      await ports.persist(paired, row.generation);
      ports.show(pairedView(paired));
    } else if (
      result.status === 'cancelled' ||
      result.expiresAt <= result.serverNow ||
      this.lapsed(request)
    ) {
      if (request.confirmationStarted)
        ports.show({
          status: 'unavailable',
          phoneEnrolled: true,
          error: expired,
        });
      else await this.forgetExpired(ports, request);
    } else
      ports.show({
        status: 'pending',
        phoneEnrolled: true,
        code: {
          ...request.request,
          type: 'pair-browser',
          secret: request.secret,
          description: browserDescription(),
        },
      });
  }

  /** A timer tick: hides an expired QR and forgets it, with no receiver read. */
  async expire(ports: PairingPorts) {
    const profile = (await ports.load()).profile;
    if (!profile || 'phoneKey' in profile || !this.lapsed(profile)) return;
    if ('request' in profile) {
      ports.show({
        status: 'unavailable',
        phoneEnrolled: true,
        error: expired,
      });
      if (profile.confirmationStarted) return;
    }
    await this.forgetExpired(ports, profile);
  }

  /** The view after `advance` threw for a reason other than authorization. */
  failed(
    profile: BrowserPairingProfile | null,
    phoneEnrolled: boolean | null,
  ): PairingView {
    return {
      status: 'unavailable',
      phoneEnrolled,
      error:
        profile &&
        'request' in profile &&
        profile.confirmationStarted &&
        this.lapsed(profile)
          ? expired
          : unavailable,
    };
  }

  private async forgetExpired(
    ports: PairingPorts,
    profile: PendingBrowser | PendingPairing,
  ) {
    const result = await ports.forget(profile);
    if (result.deleted && result.notified)
      ports.show({
        status: 'unpaired',
        phoneEnrolled: true,
        error: 'Pairing expired or was cancelled. Create a fresh QR.',
      });
  }
}

/** A paired browser's view, naming it as the phone did and by the start of its ID. */
function pairedView(profile: PairedBrowser): PairingView {
  return {
    status: 'paired',
    phoneEnrolled: true,
    browser: {
      ...(profile.name === undefined ? {} : { name: profile.name }),
      shortId: profile.browserId.slice(0, 8),
    },
  };
}

/** The receiver still lists this browser for the phone it pinned. */
export function pinned(profile: PairedBrowser, session: PairingSession) {
  return (
    session.phone?.installation === profile.installation &&
    sameKey(session.phone.publicKey, profile.phoneKey) &&
    session.recipients.some(
      (entry) =>
        entry.browserId === profile.browserId &&
        sameKey(entry.publicKey, profile.publicKey),
    )
  );
}
