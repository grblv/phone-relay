import type { PairingSession, SnapshotResponse } from '../tailnet/contracts.js';
import type { PairedBrowser } from './mirroringPairing.js';
import {
  expiresAt,
  isServerTime,
  verifySnapshot,
  type VerifiedRecords,
} from './mirroringVerification.js';
import type { CheckFailure, NotificationView } from './mirroringViews.js';
import { receiverNow, slept, type ReceiverClock } from './versionWait.js';

type NotificationReplay = NonNullable<PairedBrowser['notificationReplay']>;

/** Built by the lifetime for one read, fenced to its epoch and generation. */
export type SnapshotReadPorts = {
  /** Throws once the read's epoch, generation or profile is no longer current. */
  fence(): Promise<void>;
  /** A receiver request. */
  request<T>(path: string): Promise<T>;
  /** Saves the replay record if there is one, then confirms the stored one still matches (none if none). */
  commitReplay(replay?: NotificationReplay): Promise<void>;
  /** Last chance to settle what the new records depend on, with the key and the receiver time they came with. */
  beforeShow(textKey: string | undefined, serverNow: number): Promise<void>;
};

/** Identity of a committed snapshot as this browser sees it; none without a revision or phone. */
function snapshotKey(
  profile: PairedBrowser,
  session: PairingSession,
  revision: unknown,
) {
  return Number.isSafeInteger(revision) && session.phone
    ? JSON.stringify([
        profile.browserId,
        session.phone.installation,
        session.phone.epoch ?? null,
        revision,
      ])
    : undefined;
}

/** Reads this browser's notification snapshot, keeps it verified and fresh, and hides it once expired. */
export class SnapshotReader {
  private view: NotificationView = { status: 'loading', records: [] };
  /** Receiver time, anchored when the shown snapshot was read. */
  private clock?: ReceiverClock;
  private expiryTimer?: ReturnType<typeof setTimeout>;
  private verifiedRecords?: VerifiedRecords;
  /** Identity of the snapshot last verified and shown. */
  private shown?: string;
  private key?: string;

  constructor(private readonly show: (view: NotificationView) => void) {}

  /** This browser's key for text to the phone, from the last synced snapshot. */
  get textKey() {
    return this.key;
  }

  /** The hash of the signed record shown under this ID and revision; none once another took its place. */
  recordHash(id: string, revision: number) {
    const record = this.verifiedRecords?.records.get(id);
    return record?.content.revision === revision ? record.hash : undefined;
  }

  /** Whether `serverNow` is the receiver's time: not before a snapshot is read, nor after a sleep. */
  hasClock() {
    this.clockLost();
    return !!this.clock;
  }

  /** Receiver time now, for sealing what goes to the phone; 0 without a clock. */
  serverNow() {
    return this.clock ? receiverNow(this.clock) : 0;
  }

  /**
   * Reads the snapshot the session names. On a poll, it skips a snapshot that is already shown.
   * A failure leaves the view as it was: the lifetime calls `fail` once its fence holds.
   */
  async read({
    profile,
    session,
    poll,
    ports: { fence, request, commitReplay, beforeShow },
  }: {
    profile: PairedBrowser;
    session: PairingSession;
    poll: boolean;
    ports: SnapshotReadPorts;
  }): Promise<'read' | 'unchanged'> {
    // The view already shows this committed snapshot; the expiry timer handles its expiry.
    // A lost receiver clock, a failure or a clear drops the marker and forces a fresh read.
    if (
      poll &&
      this.clock &&
      this.shown !== undefined &&
      this.shown === snapshotKey(profile, session, session.snapshotRevision)
    )
      return 'unchanged';
    this.shown = undefined;
    await fence();
    const startedAt = performance.now();
    const wallAt = Date.now();
    const response = await request<SnapshotResponse>(
      `/snapshots?browserId=${encodeURIComponent(profile.browserId)}`,
    );
    await fence();
    if (!isServerTime(response.serverNow))
      throw new Error('Authoritative freshness unavailable.');
    const sampledAt = performance.now();
    const sampleWall = Date.now();
    const serverNow = Math.max(
      response.serverNow + Math.max(0, sampledAt - startedAt),
      this.serverNow(),
    );
    const verified = await verifySnapshot(
      profile,
      response,
      request,
      fence,
      serverNow,
      this.verifiedRecords,
    );
    await commitReplay(verified.replay);
    await beforeShow(verified.textKey ?? this.key, serverNow);
    // A suspended monotonic clock cannot establish elapsed freshness; fail closed until a fresh request.
    if (this.sleptSince(startedAt, wallAt))
      throw new Error('Elapsed freshness unavailable.');
    // serverNow was sampled after HTTP, so decryption and saving time count toward expiry too.
    this.clock = { serverNow, receivedAt: sampledAt, wallAt: sampleWall };
    const { view } = verified;
    this.verifiedRecords = verified.verifiedRecords;
    // The phone names the key only while it synchronizes; what it stopped with stays valid.
    if (view.status === 'synced') this.key = verified.textKey;
    this.shown = snapshotKey(profile, session, response.revision);
    this.display(
      view.status === 'synced' &&
        expiresAt(view.acceptedAt!) <= this.serverNow()
        ? { status: 'expired', records: [], acceptedAt: view.acceptedAt }
        : view,
    );
    this.expire();
    return 'read';
  }

  /** A check failed: the last records stay, marked unavailable, until they expire. */
  fail(failure?: CheckFailure) {
    this.display(
      this.view.status === 'expired'
        ? this.view
        : { ...this.view, status: 'unavailable', failure },
    );
  }

  /** The tab's pairing ended: show `status` and forget everything read. */
  clear(
    status: 'unpaired' | 'unavailable' | 'authorization-required',
    failure?: CheckFailure,
  ) {
    clearTimeout(this.expiryTimer);
    this.clock = undefined;
    this.shown = undefined;
    this.key = undefined;
    this.display({ status, records: [], ...(failure && { failure }) });
  }

  /** Read the snapshot anew next time, keeping the view until then. */
  readAnew() {
    this.shown = undefined;
  }

  /** For the scheduler: whether the receiver time was lost to sleep. Hides content if so, and re-checks expiry. */
  clockLost() {
    const lost =
      !!this.clock && this.sleptSince(this.clock.receivedAt, this.clock.wallAt);
    this.expire();
    return lost;
  }

  private display(view: NotificationView) {
    this.view = view;
    // Records leave the view only when they can no longer be shown, so none are worth reusing.
    if (view.records.length === 0) this.verifiedRecords = undefined;
    this.show(view);
  }

  private sleptSince(receivedAt: number, wallAt: number) {
    if (!slept(receivedAt, wallAt)) return false;
    clearTimeout(this.expiryTimer);
    this.clock = undefined;
    // The scheduler checks again at once.
    this.display({ status: 'loading', records: [] });
    return true;
  }

  /** Hides a synced view once it expires, or waits for that moment. */
  private expire() {
    clearTimeout(this.expiryTimer);
    const { acceptedAt, status } = this.view;
    if (
      !this.clock ||
      acceptedAt === undefined ||
      !['synced', 'unavailable'].includes(status)
    )
      return;
    const remaining = expiresAt(acceptedAt) - this.serverNow();
    if (!Number.isFinite(remaining) || remaining <= 0)
      this.display({ status: 'expired', records: [], acceptedAt });
    else this.expiryTimer = setTimeout(() => this.expire(), remaining);
  }
}
