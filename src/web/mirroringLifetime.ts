import { BrowserPairing, pinned, type PairingPorts } from './browserPairing.js';
import {
  sameKey,
  type PairedBrowser,
  type PendingBrowser,
  type PendingPairing,
} from './mirroringPairing.js';
import {
  CoordinationError,
  type BrowserPairingProfile,
  type BrowserPairingVault,
  type ForgetResult,
} from './mirroringPairingVault.js';
import {
  protocol,
  notificationLimits,
  sessionWait,
  type PairingSession,
  type ReceiverBuild,
  type SnapshotResponse,
} from '../tailnet/contracts.js';
import { desktopNotificationsOn } from './desktopNotificationSetting.js';
import type { PairingView, NotificationView } from './mirroringViews.js';
export type { PairingView, NotificationView } from './mirroringViews.js';
import {
  MirroringAuthorizationError,
  type RequestOptions,
} from './mirroringRequest.js';
import {
  isServerTime,
  verifySnapshot,
  type VerifiedRecords,
} from './mirroringVerification.js';
import {
  openText,
  sealText,
  type TextItem,
  type TextsView,
} from './textToPhone.js';
import {
  receiverNow,
  slept,
  waitForChanges,
  type ReceiverClock,
  type WaitEvent,
} from './versionWait.js';

type Vault = Pick<BrowserPairingVault, 'load' | 'save' | 'forget' | 'onChange'>;
type SessionReader = (
  epoch: number,
  browserId: string,
) => Promise<PairingSession>;
type Request = <T>(
  path: string,
  body?: unknown,
  current?: () => boolean | Promise<boolean>,
  options?: RequestOptions,
) => Promise<T>;
export type MirroringView = Readonly<{
  pairing: PairingView;
  notifications: NotificationView;
  texts: TextsView;
  /** The dashboard the receiver serves now: null when it names none, undefined before the first answer. */
  dashboard?: string | null;
  /** The receiver's own build, when it names one. */
  build?: ReceiverBuild;
  connectionDebug?: readonly ConnectionEvent[];
}>;
type ConnectionMessage =
  | 'Connection checks enabled'
  | 'Session check started'
  | 'Long-poll wait started'
  | 'Session response received'
  | 'Session request failed'
  | 'Session retry started'
  | 'Session request recovered'
  | 'Session wait cancelled'
  | 'Snapshot verification completed'
  | 'Notification check failed'
  | 'Owner authorization rejected'
  | 'Tab hidden; receiver checks paused'
  | 'Tab hidden; still checking for desktop notifications'
  | 'Another tab is active; receiver checks paused'
  | 'Tab visible; checking receiver'
  | 'Page shown; checking receiver'
  | 'Browser reports online; checking receiver'
  | 'Browser reports offline';
const waitMessages: Record<WaitEvent, ConnectionMessage> = {
  hidden: 'Tab hidden; receiver checks paused',
  visible: 'Tab visible; checking receiver',
  pageshow: 'Page shown; checking receiver',
  online: 'Browser reports online; checking receiver',
  offline: 'Browser reports offline',
};
type ConnectionEvent = Readonly<{
  id: number;
  at: number;
  message: ConnectionMessage;
  durationMs?: number;
  notificationStatus?: NotificationView['status'];
}>;
const empty: MirroringView = {
  pairing: { status: 'unpaired', phoneEnrolled: null },
  notifications: { status: 'unpaired', records: [] },
  texts: { canPush: false, items: [] },
};
/** Browser-scoped session path; an empty ID means this browser has no identity yet. */
const sessionPath = (browserId: string, after?: string) =>
  `/session?browserId=${encodeURIComponent(browserId)}${
    after === undefined ? '' : `&after=${encodeURIComponent(after)}`
  }`;

function immutable<T>(value: T): T {
  if (value && typeof value === 'object' && !Object.isFrozen(value)) {
    for (const child of Object.values(value)) immutable(child);
    Object.freeze(value);
  }
  return value;
}
immutable(empty);

/** One authorized tab lifetime owns profiles, views, coordination and scheduling. */
export class MirroringLifetime {
  private view: MirroringView = immutable({
    pairing: { status: 'loading', phoneEnrolled: null },
    notifications: { status: 'loading', records: [] },
    texts: empty.texts,
  });
  private vault?: Vault;
  private stopChange?: () => void;
  private stopSchedule?: () => void;
  private refresh?: () => Promise<void>;
  private dormant = false;
  private epoch = 0;
  private closed = false;
  private blocked = false;
  private pairingBusy = false;
  private notificationBusy = false;
  private generation: number | null = null;
  private profile: BrowserPairingProfile | null = null;
  private forgetting?: Promise<ForgetResult>;
  private explicitForget = false;
  private clock?: ReceiverClock;
  private expiryTimer?: ReturnType<typeof setTimeout>;
  private verifiedRecords?: VerifiedRecords;
  /** The phone's key for this browser, from the last synchronized snapshot this tab verified. */
  private textKey?: string;
  /** The texts to the phone this tab has written or read, by ID. */
  private readonly knownTexts = new Map<string, string>();
  /** Identity of the last snapshot this lifetime verified and displayed. */
  private verifiedSnapshot?: string;
  /** The receiver's last browser-scoped session version, and the browser ID it belongs to. */
  private version?: { browserId: string; value: string };
  private readonly listeners = new Set<() => void>();
  private readonly pairing: BrowserPairing;
  private debugEvent = 0;
  /** Failure state per session-request chain, so concurrent reads never relabel each other. */
  private checkChain = { failed: false };
  private loopChain = { failed: false };

  constructor(
    private readonly owner: string,
    private readonly origin: string,
    private readonly storage: () => Vault,
    private readonly request: Request,
    private readonly authorized: () => boolean,
    private readonly debugConnection = false,
  ) {
    this.pairing = new BrowserPairing(owner, origin);
  }

  getSnapshot = (): MirroringView =>
    this.closed || !this.authorized() ? empty : this.view;
  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };
  private show(patch: Partial<MirroringView>) {
    if (this.closed) return;
    if (patch.notifications?.records.length === 0)
      this.verifiedRecords = undefined;
    this.view = immutable({ ...this.view, ...patch });
    for (const listener of this.listeners) listener();
  }
  private connectionEvent(
    message: ConnectionMessage,
    durationMs?: number,
    notificationStatus?: NotificationView['status'],
  ) {
    if (
      !this.debugConnection ||
      this.closed ||
      this.blocked ||
      !this.authorized()
    )
      return;
    this.show({
      connectionDebug: [
        ...(this.view.connectionDebug ?? []),
        {
          id: ++this.debugEvent,
          at: Date.now(),
          message,
          ...(durationMs === undefined
            ? {}
            : { durationMs: Math.max(0, Math.round(durationMs)) }),
          ...(notificationStatus === undefined ? {} : { notificationStatus }),
        },
      ].slice(-100),
    });
  }
  private invalidate() {
    clearTimeout(this.expiryTimer);
    this.clock = undefined;
    this.verifiedSnapshot = undefined;
    // A cleared view must be rebuilt by the next read, not wait for a receiver change.
    this.version = undefined;
    this.epoch++;
    this.profile = null;
    this.textKey = undefined;
    this.knownTexts.clear();
    this.checkChain = { failed: false };
    this.loopChain = { failed: false };
    this.show({
      ...empty,
      ...(this.debugConnection ? { connectionDebug: undefined } : {}),
    });
  }
  private estimatedServerNow() {
    return this.clock ? receiverNow(this.clock) : 0;
  }
  private recheckElapsedFreshness(receivedAt: number, wallAt: number) {
    if (!slept(receivedAt, wallAt)) return true;
    clearTimeout(this.expiryTimer);
    this.clock = undefined;
    this.show({ notifications: { status: 'unavailable', records: [] } });
    return false;
  }
  private expireNotifications() {
    clearTimeout(this.expiryTimer);
    const view = this.view.notifications;
    if (
      !this.clock ||
      view.acceptedAt === undefined ||
      !['synced', 'unavailable'].includes(view.status)
    )
      return;
    const remaining =
      view.acceptedAt +
      notificationLimits.snapshotLifetimeMs -
      this.estimatedServerNow();
    if (!Number.isFinite(remaining) || remaining <= 0)
      this.show({
        notifications: {
          status: 'expired',
          records: [],
          acceptedAt: view.acceptedAt,
        },
      });
    else
      this.expiryTimer = setTimeout(
        () => this.expireNotifications(),
        remaining,
      );
  }
  private current(epoch: number) {
    return (
      !this.closed && !this.blocked && epoch === this.epoch && this.authorized()
    );
  }
  private assert(epoch: number) {
    if (!this.current(epoch))
      throw new Error('Authorized mirroring lifetime ended.');
  }
  private send<T>(
    epoch: number,
    path: string,
    body?: unknown,
    options?: RequestOptions,
  ): Promise<T> {
    this.assert(epoch);
    return this.request<T>(
      path,
      body,
      async () => {
        if (!this.current(epoch)) return false;
        try {
          await this.load(epoch);
          return this.current(epoch);
        } catch {
          return false;
        }
      },
      options,
    );
  }
  private async readSession(
    epoch: number,
    browserId: string,
    after?: string,
    options?: RequestOptions,
    chain = this.checkChain,
  ) {
    if (!this.debugConnection)
      return this.send<PairingSession>(
        epoch,
        sessionPath(browserId, after),
        undefined,
        options,
      );
    const started = performance.now();
    if (this.current(epoch))
      this.connectionEvent(
        chain.failed
          ? 'Session retry started'
          : after === undefined
            ? 'Session check started'
            : 'Long-poll wait started',
      );
    try {
      const session = await this.send<PairingSession>(
        epoch,
        sessionPath(browserId, after),
        undefined,
        options,
      );
      if (this.current(epoch) && !options?.signal?.aborted) {
        this.connectionEvent(
          chain.failed
            ? 'Session request recovered'
            : 'Session response received',
          performance.now() - started,
        );
        chain.failed = false;
      }
      return session;
    } catch (error) {
      if (this.current(epoch)) {
        if (options?.signal?.aborted)
          this.connectionEvent(
            'Session wait cancelled',
            performance.now() - started,
          );
        else {
          chain.failed = true;
          this.connectionEvent(
            error instanceof MirroringAuthorizationError
              ? 'Owner authorization rejected'
              : 'Session request failed',
            performance.now() - started,
          );
        }
      }
      throw error;
    }
  }
  private storageAdapter() {
    if (!this.vault) {
      this.vault = this.storage();
      this.stopChange = this.vault.onChange((change) => {
        if (change.owner !== this.owner && change.owner !== '*') return;
        // This lifetime already acts on its own replay-cache saves.
        if (change.source === this) return;
        if (change.type === 'unavailable') this.failStorage();
        else void this.hint();
      });
    }
    return this.vault;
  }
  private failStorage(error?: unknown) {
    this.blocked = true;
    this.invalidate();
    this.show({
      pairing: {
        status: 'unavailable',
        phoneEnrolled: null,
        error:
          error instanceof CoordinationError
            ? error.message
            : 'Secure browser storage or cross-tab coordination is unavailable. Close/reload other Phone Relay tabs, or explicitly forget this pairing.',
      },
      notifications: { status: 'unavailable', records: [] },
    });
  }
  private async load(epoch: number) {
    this.assert(epoch);
    let row;
    try {
      row = await this.storageAdapter().load(this.owner);
    } catch (error) {
      if (this.current(epoch)) this.failStorage(error);
      throw error;
    }
    this.assert(epoch);
    if (this.generation !== null && this.generation !== row.generation) {
      this.generation = row.generation;
      this.invalidate();
      throw new Error('Durable pairing generation changed.');
    }
    this.generation = row.generation;
    this.profile = row.profile;
    return row;
  }
  private async hint() {
    const epoch = this.epoch;
    if (!this.current(epoch)) return;
    try {
      await this.load(epoch);
    } catch {
      /* Durable revalidation already invalidated unsafe views; a changed generation is rebuilt below. */
    }
    if (this.current(this.epoch) && this.stopSchedule && !this.paused())
      void this.check();
  }
  private async guard(
    epoch: number,
    generation: number,
    profile?: BrowserPairingProfile,
  ) {
    const row = await this.load(epoch);
    if (row.generation !== generation)
      throw new Error('Pairing context changed.');
    if (profile) {
      const actual = row.profile;
      if (
        !actual ||
        actual.browserId !== profile.browserId ||
        !sameKey(actual.publicKey, profile.publicKey)
      )
        throw new Error('Browser identity changed.');
      if ('phoneKey' in profile) {
        if (
          !('phoneKey' in actual) ||
          actual.installation !== profile.installation ||
          !sameKey(actual.phoneKey, profile.phoneKey) ||
          actual.approvalEpoch !== profile.approvalEpoch
        )
          throw new Error('Pinned phone context changed.');
      } else {
        if (
          'phoneKey' in actual ||
          'request' in profile !== 'request' in actual
        )
          throw new Error('Pairing phase advanced.');
        if (
          'request' in profile &&
          'request' in actual &&
          (actual.request.requestId !== profile.request.requestId ||
            actual.request.installation !== profile.request.installation ||
            !!actual.confirmationStarted !== !!profile.confirmationStarted)
        )
          throw new Error('Pending approval context changed.');
      }
    }
    return row;
  }
  private async persist(
    profile: BrowserPairingProfile,
    epoch: number,
    generation: number,
    source?: object,
  ) {
    this.assert(epoch);
    try {
      if (
        !(await this.storageAdapter().save(
          this.owner,
          generation,
          profile,
          () => this.current(epoch),
          source,
        ))
      )
        throw new Error(
          'Concurrent pairing transition superseded this operation.',
        );
    } catch (error) {
      if (error instanceof CoordinationError && this.current(epoch))
        this.failStorage(error);
      throw error;
    }
    return (await this.guard(epoch, generation, profile)).profile!;
  }
  private async session(
    epoch: number,
    generation: number,
    read: SessionReader,
    profile?: BrowserPairingProfile,
  ) {
    await this.guard(epoch, generation, profile);
    const browserId = profile?.browserId ?? '';
    const session = await read(epoch, browserId);
    await this.guard(epoch, generation, profile);
    // Before the context check: a receiver this tab no longer understands is when reloading helps most.
    const dashboard = session.dashboard ?? null;
    if (dashboard !== this.view.dashboard) this.show({ dashboard });
    const { build } = session;
    if (build?.builtAt !== this.view.build?.builtAt) this.show({ build });
    if (
      session.protocol !== protocol ||
      session.owner !== this.owner ||
      session.origin !== this.origin ||
      typeof session.captureAvailable !== 'boolean'
    )
      throw new Error('Wrong receiver context.');
    // A check that consumed this session has observed its version.
    this.version = { browserId, value: session.version };
    return session;
  }
  private rejectAuthorization() {
    this.invalidate();
    this.connectionEvent('Owner authorization rejected');
    this.show({
      pairing: {
        status: 'unavailable',
        phoneEnrolled: null,
        error: 'The receiver refused this Tailscale login.',
      },
      notifications: { status: 'authorization-required', records: [] },
    });
  }
  private rejectPinned(phoneEnrolled: boolean) {
    // The rejected view is built from the session just read, and the pairing context
    // remains until it is forgotten: keep its version and this tab's diagnostics, so an
    // unchanged rejection keeps long-polling instead of clearing both on every pass.
    const { version } = this;
    const { connectionDebug } = this.view;
    this.invalidate();
    this.version = version;
    this.show({
      ...(connectionDebug ? { connectionDebug } : {}),
      pairing: {
        status: 'unpaired',
        phoneEnrolled,
        error: phoneEnrolled
          ? 'Pairing is no longer authorized. Forget this browser and pair again.'
          : undefined,
        mustForget: true,
      },
      notifications: { status: 'unpaired', records: [] },
    });
  }

  private snapshotKey(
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

  /** A full check: always re-reads the active snapshot. */
  check(start = false) {
    return this.run(start, false);
  }
  /** A scheduled check: skips the snapshot read while the receiver reports no new commit. */
  private poll() {
    return this.run(false, true);
  }
  private async run(
    start: boolean,
    poll: boolean,
    seed?: { browserId: string; session: PairingSession },
  ) {
    if (!this.authorized()) {
      this.close();
      return;
    }
    if (this.closed || this.blocked) return;
    // Both checks start in the same epoch and share one receiver session read per browser
    // ID; a long-poll response seeds it so a woken check makes no second read.
    const reads = new Map<string, Promise<PairingSession>>();
    if (seed) reads.set(seed.browserId, Promise.resolve(seed.session));
    const read: SessionReader = (epoch, browserId) => {
      let pending = reads.get(browserId);
      if (!pending) {
        pending = this.readSession(epoch, browserId);
        reads.set(browserId, pending);
      }
      return pending;
    };
    // A notification check skipped as busy never read this pass's session, so the
    // version its pairing check recorded must not hold the wait past an unread commit.
    const skipped = this.notificationBusy;
    await Promise.all([
      this.checkPairing(start, read),
      this.checkNotifications(read, poll),
    ]);
    if (skipped) this.version = undefined;
  }

  private async checkPairing(start: boolean, read: SessionReader) {
    if (this.pairingBusy || this.closed || this.blocked) return;
    this.pairingBusy = true;
    const epoch = this.epoch;
    try {
      await this.pairing.advance(this.pairingPorts(epoch, read), start);
    } catch (error) {
      this.version = undefined;
      if (this.current(epoch)) {
        if (error instanceof MirroringAuthorizationError) {
          this.rejectAuthorization();
          return;
        }
        this.show({
          pairing: this.pairing.failed(
            this.profile,
            this.view.pairing.phoneEnrolled,
          ),
        });
      }
    } finally {
      this.pairingBusy = false;
    }
  }
  /** The pairing's ports for one pass, fenced to `epoch`. */
  private pairingPorts(
    epoch: number,
    read: SessionReader = () =>
      Promise.reject(new Error('No session read on expiry.')),
  ): PairingPorts {
    return {
      load: () => this.load(epoch),
      guard: (generation, profile) => this.guard(epoch, generation, profile),
      persist: (profile, generation) =>
        this.persist(profile, epoch, generation),
      session: (generation, profile) =>
        this.session(epoch, generation, read, profile),
      send: (path, body) => this.send(epoch, path, body),
      forget: (profile) => this.forgetCaptured(profile),
      show: (pairing) => this.show({ pairing }),
      unpin: (phoneEnrolled) => this.rejectPinned(phoneEnrolled),
      shown: () => this.view.pairing,
    };
  }

  private async checkNotifications(read: SessionReader, poll: boolean) {
    if (this.notificationBusy) return;
    this.notificationBusy = true;
    const epoch = this.epoch;
    let observed: { profile: PairedBrowser; generation: number } | undefined;
    try {
      const row = await this.load(epoch);
      if (!row.profile || !('phoneKey' in row.profile)) {
        this.verifiedSnapshot = undefined;
        this.show({ notifications: { status: 'unpaired', records: [] } });
        return;
      }
      const profile = row.profile;
      observed = { profile, generation: row.generation };
      const session = await this.session(epoch, row.generation, read, profile);
      if (!pinned(profile, session)) {
        this.rejectPinned(!!session.phone);
        return;
      }
      // The displayed view is already this committed snapshot; the local deadline timer handles expiry.
      // A lost server-time anchor, failure or invalidation clears the marker and forces a fresh read.
      const known = this.verifiedSnapshot;
      if (
        poll &&
        this.clock &&
        known !== undefined &&
        known === this.snapshotKey(profile, session, session.snapshotRevision)
      ) {
        await this.showTexts(epoch, session.texts);
        return;
      }
      this.verifiedSnapshot = undefined;
      const current = async () => {
        await this.guard(epoch, row.generation, profile);
      };
      await current();
      const startedAt = performance.now();
      const wallAt = Date.now();
      const response = await this.send<SnapshotResponse>(
        epoch,
        `/snapshots?browserId=${encodeURIComponent(profile.browserId)}`,
      );
      await current();
      if (!isServerTime(response.serverNow))
        throw new Error('Authoritative freshness unavailable.');
      const sampledAt = performance.now();
      const sampleWall = Date.now();
      const serverNow = Math.max(
        response.serverNow + Math.max(0, sampledAt - startedAt),
        this.estimatedServerNow(),
      );
      const verified = await verifySnapshot(
        profile,
        response,
        <T>(path: string) =>
          this.send<T>(epoch, path).catch((error: unknown) => {
            // Clear plaintext immediately, even while sibling record reads drain.
            if (
              error instanceof MirroringAuthorizationError &&
              this.current(epoch)
            )
              this.rejectAuthorization();
            throw error;
          }),
        current,
        serverNow,
        this.verifiedRecords,
      );
      if (verified.replay) {
        await this.persist(
          { ...profile, notificationReplay: verified.replay },
          epoch,
          row.generation,
          this,
        );
        const latest = await this.guard(epoch, row.generation, profile);
        if (
          !latest.profile ||
          !('phoneKey' in latest.profile) ||
          JSON.stringify(latest.profile.notificationReplay) !==
            JSON.stringify(verified.replay)
        )
          throw new Error(
            'A newer verified snapshot superseded this observation.',
          );
      } else {
        const latest = await this.guard(epoch, row.generation, profile);
        if (
          !latest.profile ||
          !('phoneKey' in latest.profile) ||
          latest.profile.notificationReplay
        )
          throw new Error(
            'A verified snapshot superseded this pending observation.',
          );
      }
      this.assert(epoch);
      // A suspended monotonic clock cannot establish elapsed freshness; fail closed until a fresh request.
      if (!this.recheckElapsedFreshness(startedAt, wallAt))
        throw new Error('Elapsed freshness unavailable.');
      // serverNow was sampled after HTTP, so decryption/persistence time must also consume the lifetime.
      this.clock = { serverNow, receivedAt: sampledAt, wallAt: sampleWall };
      const view = verified.view;
      this.verifiedRecords = verified.verifiedRecords;
      // The phone names the key only while it synchronizes; what it stopped with stays valid.
      if (view.status === 'synced') this.textKey = verified.textKey;
      this.verifiedSnapshot = this.snapshotKey(
        profile,
        session,
        response.revision,
      );
      this.show({
        notifications:
          view.status === 'synced' &&
          view.acceptedAt! + notificationLimits.snapshotLifetimeMs <=
            this.estimatedServerNow()
            ? { status: 'expired', records: [], acceptedAt: view.acceptedAt }
            : view,
      });
      this.expireNotifications();
      await this.showTexts(epoch, session.texts);
      if (this.current(epoch))
        this.connectionEvent(
          'Snapshot verification completed',
          undefined,
          this.view.notifications.status,
        );
    } catch (error) {
      this.verifiedSnapshot = undefined;
      // A failed check retries on the next loop pass instead of holding.
      this.version = undefined;
      if (this.current(epoch)) {
        this.connectionEvent('Notification check failed');
        if (error instanceof MirroringAuthorizationError)
          this.rejectAuthorization();
        else if (observed) {
          try {
            await this.guard(epoch, observed.generation, observed.profile);
            this.show({
              notifications: {
                ...this.view.notifications,
                status:
                  this.view.notifications.status === 'expired'
                    ? 'expired'
                    : 'unavailable',
              },
            });
          } catch {
            /* Durable validation invalidated this lifetime's unsafe content. */
          }
        }
      }
    } finally {
      this.notificationBusy = false;
    }
  }

  /** Lists this browser's texts that the phone doesn't have yet. */
  private async showTexts(epoch: number, listed: PairingSession['texts']) {
    const key = this.textKey;
    const items = await Promise.all(
      (listed ?? []).map(async (item): Promise<TextItem> => {
        if (!this.knownTexts.has(item.id) && !item.expired && key)
          try {
            const { jwe } = await this.send<{ jwe: string }>(
              epoch,
              `/texts/${item.id}`,
            );
            this.knownTexts.set(item.id, await openText(key, item.id, jwe));
          } catch {
            // Collected meanwhile, or unreadable: the row goes without its text.
          }
        const text = this.knownTexts.get(item.id);
        return text === undefined ? item : { ...item, text };
      }),
    );
    if (!this.current(epoch)) return;
    const texts = { canPush: !!listed && !!key, items };
    if (JSON.stringify(texts) !== JSON.stringify(this.view.texts))
      this.show({ texts });
  }
  /** Leaves `text` for the phone. Pushing the same `id` again never sends it twice. */
  pushText = async (id: string, text: string) => {
    const epoch = this.epoch;
    const { profile } = await this.load(epoch);
    if (!profile || !('phoneKey' in profile) || !this.textKey)
      throw new Error('This browser isn’t synced with the phone.');
    const jwe = await sealText(
      profile,
      this.textKey,
      id,
      text,
      this.estimatedServerNow(),
    );
    this.knownTexts.set(id, text);
    await this.send(epoch, '/texts', { browserId: profile.browserId, id, jwe });
  };
  removeText = async (id: string) => {
    const epoch = this.epoch;
    const { profile } = await this.load(epoch);
    await this.send(epoch, `/texts/${id}/remove`, {
      browserId: profile?.browserId,
    });
    if (!this.current(epoch)) return;
    const { canPush, items } = this.view.texts;
    this.show({
      texts: { canPush, items: items.filter((item) => item.id !== id) },
    });
  };

  private async expire() {
    const epoch = this.epoch;
    if (!this.current(epoch)) return;
    try {
      await this.pairing.expire(this.pairingPorts(epoch));
    } catch {
      /* Storage failure already blocks mirroring; no network is needed for expiry. */
    }
  }
  forget = (): Promise<ForgetResult> => this.forgetCaptured();
  private forgetCaptured(
    expiredProfile?: PendingBrowser | PendingPairing,
  ): Promise<ForgetResult> {
    if (this.forgetting) {
      if (!expiredProfile) this.explicitForget = true;
      return this.forgetting;
    }
    this.explicitForget = !expiredProfile;
    this.blocked = true;
    this.invalidate();
    const epoch = this.epoch;
    const current = () =>
      !this.closed && epoch === this.epoch && this.authorized();
    this.forgetting = (async () => {
      try {
        if (!current()) return { deleted: false, notified: false };
        const vault = this.storageAdapter();
        const row = await vault.load(this.owner, true);
        if (!current()) return { deleted: false, notified: false };
        const generation = this.generation ?? row.generation;
        const result = await vault.forget(
          this.owner,
          generation,
          current,
          expiredProfile,
        );
        if (!current()) return result;
        if (!result.deleted && expiredProfile && !this.explicitForget) {
          // Completion/another forget won the conditional cleanup; this is not a storage failure.
          const latest = await vault.load(this.owner);
          if (!current()) return result;
          if (this.explicitForget)
            throw new Error('Explicit key deletion was not committed.');
          this.generation = latest.generation;
          this.profile = latest.profile;
          this.blocked = false;
          return result;
        }
        if (!result.deleted)
          throw new Error('Pairing was replaced before deletion.');
        this.generation = generation + 1;
        this.blocked = !result.notified;
        if (!result.notified)
          this.failStorage(
            new CoordinationError(
              'Keys were deleted, but cross-tab notification failed. Other tabs have not acknowledged clearing.',
            ),
          );
        return result;
      } catch (error) {
        if (current()) this.failStorage(error);
        return { deleted: false, notified: false };
      } finally {
        this.forgetting = undefined;
      }
    })();
    return this.forgetting;
  }

  setActive(enabled: boolean) {
    if (!enabled) {
      this.stopSchedule?.();
      this.stopSchedule = undefined;
      this.refresh = undefined;
      this.invalidate();
      return;
    }
    if (this.stopSchedule || this.closed || !this.authorized()) return;
    this.connectionEvent('Connection checks enabled');
    if (document.hidden && !desktopNotificationsOn())
      this.connectionEvent('Tab hidden; receiver checks paused');
    // Local deadlines run every 3 s without networking; receiver reads come from session waits.
    void this.expire();
    const waits = waitForChanges({
      check: () => this.poll(),
      wait: (signal) => this.wait(signal),
      tick: () => void this.expire(),
      lost: () => {
        const lost =
          !!this.clock &&
          !this.recheckElapsedFreshness(
            this.clock.receivedAt,
            this.clock.wallAt,
          );
        this.expireNotifications();
        return lost;
      },
      event: (event) =>
        this.connectionEvent(
          event === 'hidden' && desktopNotificationsOn()
            ? 'Tab hidden; still checking for desktop notifications'
            : waitMessages[event],
        ),
      paused: () => this.paused(),
    });
    this.stopSchedule = () => waits.stop();
    this.refresh = waits.refresh;
  }
  /** A dormant tab keeps its view and local deadlines but leaves the receiver to this browser's active tab. */
  setDormant(dormant: boolean) {
    if (this.dormant === dormant) return;
    this.dormant = dormant;
    if (dormant)
      this.connectionEvent('Another tab is active; receiver checks paused');
    // The next check reads the snapshot anew, so its view is a fresh one even if nothing changed.
    else this.verifiedSnapshot = undefined;
    void this.refresh?.();
  }
  private paused() {
    return (
      this.dormant ||
      (typeof document !== 'undefined' &&
        document.hidden &&
        !desktopNotificationsOn())
    );
  }
  /** Holds one session request; only a changed session runs a check. */
  private async wait(signal: AbortSignal) {
    const epoch = this.epoch;
    if (!this.current(epoch)) return;
    try {
      const browserId = (await this.load(epoch)).profile?.browserId ?? '';
      const known =
        this.version?.browserId === browserId ? this.version.value : undefined;
      const session = await this.readSession(
        epoch,
        browserId,
        known,
        { timeoutMs: sessionWait.requestTimeoutMs, signal },
        this.loopChain,
      );
      if (signal.aborted) return;
      if (known === undefined || session.version !== known)
        await this.run(false, true, { browserId, session });
    } catch (error) {
      if (
        !signal.aborted &&
        error instanceof MirroringAuthorizationError &&
        this.current(epoch)
      )
        this.rejectAuthorization();
      throw error;
    }
  }
  close() {
    this.invalidate();
    this.closed = true;
    this.stopChange?.();
    this.stopSchedule?.();
    this.listeners.clear();
  }
}
