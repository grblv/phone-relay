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
  sessionWait,
  textToPhoneLimits,
  type DismissalContent,
  type MuteContent,
  type PairingSession,
  type ReceiverBuild,
  type WaitingDismissal,
} from '../tailnet/contracts.js';
import { desktopNotificationsOn } from './desktopNotificationSetting.js';
import type {
  CheckFailure,
  PairingView,
  NotificationView,
} from './mirroringViews.js';
export type { PairingView, NotificationView } from './mirroringViews.js';
import {
  MirroringAuthorizationError,
  ReceiverError,
  type RequestOptions,
} from './mirroringRequest.js';
import { SentTexts, type SentTextStore } from './sentTexts.js';
import { SnapshotReader } from './snapshotReader.js';
import {
  openDismissal,
  openMute,
  openText,
  sealDismissal,
  sealMute,
  sealText,
  type TextItem,
  type TextsView,
} from './textToPhone.js';
import { waitForChanges, type WaitEvent } from './versionWait.js';

type Vault = Pick<
  BrowserPairingVault,
  'load' | 'save' | 'forget' | 'announceRevocation' | 'onChange'
>;
/**
 * A session and when this tab began reading it: `startedAt` is counted together with its accepted requests, and
 * `accepted` holds the texts the receiver had taken by then.
 */
type ReadSession = PairingSession & {
  startedAt: number;
  accepted: ReadonlySet<string>;
};
type SessionReader = (epoch: number, browserId: string) => Promise<ReadSession>;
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
  /** Records this browser asked the phone to dismiss, which it hasn't yet. */
  dismissals: readonly WaitingDismissal[];
  /** Apps this browser asked the phone to mute, which it hasn't yet, by `appId`. */
  mutes: readonly string[];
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
  dismissals: [],
  mutes: [],
};
/** How long session requests must keep failing before the view says so, so that a short drop shows nothing. */
const failureGraceMs = 10_000;
const newestFirst = (a: { sentAt: number }, b: { sentAt: number }) =>
  b.sentAt - a.sentAt;
/** Browser-scoped session path; an empty ID means this browser has no identity yet. */
const sessionPath = (browserId: string, after?: string) =>
  `/session?browserId=${encodeURIComponent(browserId)}${
    after === undefined ? '' : `&after=${encodeURIComponent(after)}`
  }`;

function checkFailure(error: unknown): CheckFailure {
  const message = error instanceof Error ? error.message : String(error);
  if (!(error instanceof ReceiverError)) return { kind: 'unverified', message };
  return { kind: error.reached ? 'refused' : 'unreachable', message };
}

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
    dismissals: empty.dismissals,
    mutes: empty.mutes,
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
  private notificationCheck?: Promise<void>;
  private generation: number | null = null;
  private profile: BrowserPairingProfile | null = null;
  private forgetting?: Promise<ForgetResult>;
  private explicitForget = false;
  /** Owns the notification view. */
  private readonly snapshots = new SnapshotReader((notifications) =>
    this.show({ notifications }),
  );
  /** The texts to the phone this tab has written or read, by ID. */
  private readonly knownTexts = new Map<string, string>();
  /** Dismissals sent from this tab that no session has listed yet, by `record:revision`, and when the receiver took them. */
  private readonly sentDismissals = new Map<
    string,
    { dismissal: WaitingDismissal; takenAt?: number }
  >();
  /** The dismissals the last session listed. */
  private listedDismissals: readonly WaitingDismissal[] = [];
  /** Mutes sent from this tab that no session has listed yet, by `appId`, and when the receiver took them. */
  private readonly sentMutes = new Map<string, { takenAt?: number }>();
  /** The apps whose mutes the last session listed, by `appId`. */
  private listedMutes: readonly string[] = [];
  /** The listed dismissals and mutes this tab has opened, by ID. */
  private readonly knownDismissals = new Map<string, DismissalContent>();
  private readonly knownMutes = new Map<string, MuteContent>();
  private readonly sentTexts: SentTexts;
  /** Texts this tab is pushing, until the receiver has answered or the owner withdraws them. */
  private readonly pushing = new Set<string>();
  /** Texts the receiver took from this tab, until a session read since then has been listed. */
  private readonly unsettledTexts = new Set<string>();
  /** Orders session reads and accepted dismissals and mutes. */
  private order = 0;
  /** The receiver's last browser-scoped session version, and the browser ID it belongs to. */
  private version?: { browserId: string; value: string };
  private readonly listeners = new Set<() => void>();
  private readonly pairing: BrowserPairing;
  private debugEvent = 0;
  /** Failure state per session-request chain, so concurrent reads never relabel each other. */
  private checkChain = { failed: false };
  private loopChain = { failed: false };
  /** When the waiting loop's requests began to fail, until the receiver answers any session read. */
  private failingSince?: number;

  constructor(
    private readonly owner: string,
    private readonly origin: string,
    private readonly storage: () => Vault,
    private readonly request: Request,
    private readonly authorized: () => boolean,
    private readonly debugConnection = false,
    sentTexts?: SentTextStore,
  ) {
    this.pairing = new BrowserPairing(owner, origin);
    this.sentTexts = new SentTexts(owner, sentTexts);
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
    // A cleared view must be rebuilt by the next read, not wait for a receiver change.
    this.version = undefined;
    this.epoch++;
    this.profile = null;
    this.knownTexts.clear();
    this.pushing.clear();
    this.unsettledTexts.clear();
    this.sentDismissals.clear();
    this.listedDismissals = [];
    this.knownDismissals.clear();
    this.sentMutes.clear();
    this.listedMutes = [];
    this.knownMutes.clear();
    this.checkChain = { failed: false };
    this.loopChain = { failed: false };
    this.snapshots.clear('unpaired');
    this.show({
      pairing: empty.pairing,
      texts: empty.texts,
      dismissals: empty.dismissals,
      mutes: empty.mutes,
      ...(this.debugConnection ? { connectionDebug: undefined } : {}),
    });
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
  ): Promise<ReadSession> {
    const startedAt = ++this.order;
    const read = async () => {
      const accepted = await this.sentTexts.accepted();
      const session = await this.send<PairingSession>(
        epoch,
        sessionPath(browserId, after),
        undefined,
        options,
      );
      this.failingSince = undefined;
      return { ...session, startedAt, accepted };
    };
    if (!this.debugConnection) return read();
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
      const session = await read();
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
        else {
          // Pairing again may have overtaken this message, so it erases nothing stored and an active tab checks.
          if (change.type === 'revoked' && this.current(this.epoch))
            this.dropPairing(true);
          void this.hint();
        }
      });
    }
    return this.vault;
  }
  private failStorage(error?: unknown) {
    this.blocked = true;
    this.invalidate();
    const message =
      error instanceof CoordinationError
        ? error.message
        : 'Secure browser storage or cross-tab coordination is unavailable. Close/reload other Phone Relay tabs, or explicitly forget this pairing.';
    this.snapshots.clear('unavailable', { kind: 'storage', message });
    this.show({
      pairing: { status: 'unavailable', phoneEnrolled: null, error: message },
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
      session.origin !== this.origin
    )
      throw new Error('Wrong receiver context.');
    // A check that consumed this session has observed its version.
    this.version = { browserId, value: session.version };
    return session;
  }
  private rejectAuthorization() {
    this.invalidate();
    this.connectionEvent('Owner authorization rejected');
    this.snapshots.clear('authorization-required');
    this.show({
      pairing: {
        status: 'unavailable',
        phoneEnrolled: null,
        error: 'The receiver refused this Tailscale login.',
      },
    });
  }
  private rejectPinned(phoneEnrolled: boolean) {
    // Every pass comes here until the owner forgets this browser; the other tabs need to hear it once.
    if (
      !this.view.pairing.mustForget &&
      this.profile &&
      'phoneKey' in this.profile
    )
      this.storageAdapter().announceRevocation(this.owner, this);
    // The rejected view is built from the session just read, and the pairing context
    // remains until it is forgotten: keep its version, and this tab's diagnostics below, so
    // an unchanged rejection keeps long-polling instead of clearing both on every pass.
    const { version } = this;
    this.dropPairing(phoneEnrolled);
    void this.sentTexts.clear();
    this.version = version;
  }
  private dropPairing(phoneEnrolled: boolean) {
    const { connectionDebug } = this.view;
    this.invalidate();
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
    });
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
    seed?: { browserId: string; read: () => Promise<ReadSession> },
  ) {
    if (!this.authorized()) {
      this.close();
      return;
    }
    if (this.closed || this.blocked) return;
    // Both checks start in the same epoch and share one receiver session read per browser
    // ID; a long-poll's response or failure seeds it so the check makes no second read.
    const reads = new Map<string, Promise<ReadSession>>();
    const read: SessionReader = (epoch, browserId) => {
      let pending = reads.get(browserId);
      if (!pending) {
        pending =
          seed?.browserId === browserId
            ? seed.read()
            : this.readSession(epoch, browserId);
        reads.set(browserId, pending);
      }
      return pending;
    };
    // A notification check skipped as busy never read this pass's session, so the
    // version its pairing check recorded must not hold the wait past an unread commit.
    const skipped = !!this.notificationCheck;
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
      if (this.current(epoch)) {
        this.version = undefined;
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

  /** Reads this browser's notifications, unless a check already does. */
  private async checkNotifications(read: SessionReader, poll: boolean) {
    if (this.notificationCheck) return;
    this.notificationCheck = this.readNotifications(read, poll);
    try {
      await this.notificationCheck;
    } finally {
      this.notificationCheck = undefined;
    }
  }
  private async readNotifications(read: SessionReader, poll: boolean) {
    const epoch = this.epoch;
    let observed: { profile: PairedBrowser; generation: number } | undefined;
    try {
      const row = await this.load(epoch);
      if (!row.profile || !('phoneKey' in row.profile)) {
        this.snapshots.clear('unpaired');
        await this.sentTexts.clear();
        return;
      }
      const profile = row.profile;
      const { generation } = row;
      observed = { profile, generation };
      const session = await this.session(epoch, generation, read, profile);
      if (!pinned(profile, session)) {
        this.rejectPinned(!!session.phone);
        return;
      }
      const result = await this.snapshots.read({
        profile,
        session,
        poll,
        ports: {
          fence: async () => {
            await this.guard(epoch, generation, profile);
          },
          request: <T>(path: string) =>
            this.send<T>(epoch, path).catch((error: unknown) => {
              // Clear plaintext immediately, even while sibling record reads drain.
              if (
                error instanceof MirroringAuthorizationError &&
                this.current(epoch)
              )
                this.rejectAuthorization();
              throw error;
            }),
          commitReplay: async (replay) => {
            if (replay) {
              await this.persist(
                { ...profile, notificationReplay: replay },
                epoch,
                generation,
                this,
              );
              const latest = await this.guard(epoch, generation, profile);
              if (
                !latest.profile ||
                !('phoneKey' in latest.profile) ||
                JSON.stringify(latest.profile.notificationReplay) !==
                  JSON.stringify(replay)
              )
                throw new Error(
                  'A newer verified snapshot superseded this observation.',
                );
            } else {
              const latest = await this.guard(epoch, generation, profile);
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
          },
          // Hidden first, or a reload would flash their cards. The rest return once the new records are shown.
          beforeShow: async (key, now) => {
            const [dismissals, mutes] = await Promise.all([
              this.waitingDismissals(epoch, session, key, now),
              this.waitingMutes(epoch, session, key, now),
            ]);
            this.assert(epoch);
            this.listedDismissals = dismissals;
            this.showWaitingDismissals();
            this.showMutes([...this.view.mutes, ...mutes]);
          },
        },
      });
      await this.settleMutes(epoch, session);
      await this.showTexts(epoch, profile, session);
      await this.showDismissals(epoch, session);
      if (result === 'read' && this.current(epoch))
        this.connectionEvent(
          'Snapshot verification completed',
          undefined,
          this.view.notifications.status,
        );
    } catch (error) {
      this.snapshots.readAnew();
      if (this.current(epoch)) {
        // A failed check retries on the next loop pass instead of holding. A superseded one leaves its successor's version.
        this.version = undefined;
        this.connectionEvent('Notification check failed');
        if (error instanceof MirroringAuthorizationError)
          this.rejectAuthorization();
        else if (observed) {
          try {
            await this.guard(epoch, observed.generation, observed.profile);
            this.snapshots.fail(checkFailure(error));
          } catch {
            /* Durable validation invalidated this lifetime's unsafe content. */
          }
        }
      }
    }
  }

  /**
   * Lists this browser's texts: those the phone doesn't have yet, then those it has collected. One the receiver had
   * taken before this session was read, and no longer lists, is with the phone.
   */
  private async showTexts(
    epoch: number,
    profile: PairedBrowser,
    { texts: listed, accepted }: ReadSession,
  ) {
    const key = this.snapshots.textKey;
    const waiting = await Promise.all(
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
    await this.sentTexts.inTurn(async () => {
      const copies = await this.sentTexts.list(profile);
      if (!this.current(epoch)) return;
      const ids = new Set(waiting.map(({ id }) => id));
      const stopped = this.view.notifications.status === 'stopped';
      const items = [...waiting];
      const gone: string[] = [];
      let kept = 0;
      for (const { id, sentAt, jwe } of copies.sort(newestFirst)) {
        const delivered = accepted.has(id) && !ids.has(id);
        if (
          this.outlived(sentAt) ||
          (delivered && (stopped || kept >= textToPhoneLimits.waiting))
        ) {
          gone.push(id);
          continue;
        }
        if (ids.has(id)) continue;
        if (!this.knownTexts.has(id)) {
          if (!key) continue;
          try {
            this.knownTexts.set(id, await openText(key, id, jwe));
          } catch {
            gone.push(id);
            continue;
          }
        }
        if (delivered) kept++;
        items.push({
          id,
          sentAt,
          expired: false,
          text: this.knownTexts.get(id),
          ...(delivered && { delivered }),
        });
      }
      if (gone.length > 0) await this.sentTexts.erase(gone);
      if (!this.current(epoch)) return;
      for (const id of [...accepted, ...ids]) this.unsettledTexts.delete(id);
      const texts = {
        canPush: !!listed && !!key,
        items: items.sort(newestFirst),
      };
      if (JSON.stringify(texts) !== JSON.stringify(this.view.texts))
        this.show({ texts });
    });
  }
  /** Whether a text sent at `sentAt` is too old to keep. None is while the receiver's time is unknown. */
  private outlived(sentAt: number) {
    return sentAt + textToPhoneLimits.lifetimeMs <= this.snapshots.serverNow();
  }
  private showTextItems(items: readonly TextItem[]) {
    this.show({ texts: { ...this.view.texts, items } });
  }
  /**
   * Lists what the receiver holds for the phone, and what this tab sent that it hasn't listed yet. A session read
   * after the receiver took a dismissal and without it means the phone has dealt with it, so its record shows again.
   */
  private async showDismissals(epoch: number, session: ReadSession) {
    const { startedAt } = session;
    const listed = await this.waitingDismissals(epoch, session);
    if (!this.current(epoch)) return;
    const mark = ({ record, revision }: WaitingDismissal) =>
      `${record}:${revision}`;
    const marks = new Set(listed.map(mark));
    const current = new Set(
      this.view.notifications.records.map(({ id, revision }) =>
        mark({ record: id, revision }),
      ),
    );
    for (const [sent, { takenAt = startedAt }] of this.sentDismissals)
      if (marks.has(sent) || !current.has(sent) || takenAt < startedAt)
        this.sentDismissals.delete(sent);
    this.listedDismissals = listed;
    this.showWaitingDismissals();
  }
  private showWaitingDismissals() {
    const dismissals = [
      ...this.listedDismissals,
      ...[...this.sentDismissals.values()].map(({ dismissal }) => dismissal),
    ];
    if (JSON.stringify(dismissals) !== JSON.stringify(this.view.dismissals))
      this.show({ dismissals });
  }
  /**
   * Opens the dismissals or mutes a session lists for this browser. Any device with the owner's login can leave one, and
   * the receiver can list an old one again, so only those this browser sealed within a day may hide anything.
   */
  private async opened<T extends { sentAt: number }>(
    epoch: number,
    listed: readonly { id: string; jwe: string }[] = [],
    open: (key: string, id: string, jwe: string) => Promise<T>,
    known: Map<string, T>,
    key = this.snapshots.textKey,
    now = this.snapshots.serverNow(),
  ): Promise<T[]> {
    await Promise.all(
      listed.map(async ({ id, jwe }) => {
        if (known.has(id) || !key) return;
        try {
          const content = await open(key, id, jwe);
          if (this.current(epoch)) known.set(id, content);
        } catch {}
      }),
    );
    return listed
      .flatMap(({ id }) => known.get(id) ?? [])
      .filter(
        ({ sentAt }) => Math.abs(now - sentAt) < textToPhoneLimits.lifetimeMs,
      );
  }
  /** The records named by the dismissals the receiver holds for the phone. */
  private async waitingDismissals(
    epoch: number,
    { dismissals }: ReadSession,
    key?: string,
    now?: number,
  ): Promise<WaitingDismissal[]> {
    return (
      await this.opened(
        epoch,
        dismissals,
        openDismissal,
        this.knownDismissals,
        key,
        now,
      )
    ).map(({ record, revision }) => ({ record, revision }));
  }
  /** The apps named by the mutes the receiver holds for the phone. */
  private async waitingMutes(
    epoch: number,
    { mutes }: ReadSession,
    key?: string,
    now?: number,
  ) {
    return (
      await this.opened(epoch, mutes, openMute, this.knownMutes, key, now)
    ).map(({ appId }) => appId);
  }
  /** Hides the apps whose mutes still wait, by the same ordering as dismissals; the others are listed again. */
  private async settleMutes(epoch: number, session: ReadSession) {
    const waiting = await this.waitingMutes(epoch, session);
    if (!this.current(epoch)) return;
    const { startedAt } = session;
    for (const [appId, { takenAt = startedAt }] of this.sentMutes)
      if (waiting.includes(appId) || takenAt < startedAt)
        this.sentMutes.delete(appId);
    this.listedMutes = waiting;
    this.showMutes([...waiting, ...this.sentMutes.keys()]);
  }
  private showMutes(appIds: readonly string[]) {
    const mutes = [...new Set(appIds)];
    if (JSON.stringify(mutes) !== JSON.stringify(this.view.mutes))
      this.show({ mutes });
  }
  /** What sealing for the phone needs. After a sleep, that includes reading the receiver's time again. */
  private async sealing(epoch: number) {
    if (!this.snapshots.hasClock()) {
      // Waking may already have started a check.
      await this.notificationCheck;
      if (!this.snapshots.hasClock()) await this.check();
      // The check may have ended this pairing, for the reason it shows.
      if (!this.current(epoch)) throw new Error(this.view.pairing.error);
    }
    const { profile } = await this.load(epoch);
    const key = this.snapshots.textKey;
    if (
      !profile ||
      !('phoneKey' in profile) ||
      !key ||
      !this.snapshots.hasClock()
    )
      throw new Error(
        this.view.notifications.failure?.message ??
          'This browser isn’t synced with the phone.',
      );
    return { profile, key, now: this.snapshots.serverNow() };
  }
  /** Asks the phone to dismiss the record at the revision the owner saw. Its row goes at once. */
  dismiss = async ({
    id: record,
    revision,
  }: {
    id: string;
    revision: number;
  }) => {
    const epoch = this.epoch;
    const dismissal = { record, revision };
    const hash = this.snapshots.recordHash(record, revision);
    const mark = `${record}:${revision}`;
    const sent: { dismissal: WaitingDismissal; takenAt?: number } = {
      dismissal,
    };
    this.sentDismissals.set(mark, sent);
    this.show({ dismissals: [...this.view.dismissals, dismissal] });
    try {
      const { profile, key, now } = await this.sealing(epoch);
      if (!hash) throw new Error('It has changed or was removed.');
      const id = crypto.randomUUID();
      const jwe = await sealDismissal(
        profile,
        key,
        id,
        { ...dismissal, hash },
        now,
      );
      await this.send(epoch, '/dismissals', {
        browserId: profile.browserId,
        id,
        ...dismissal,
        jwe,
      });
      sent.takenAt = ++this.order;
    } catch (error) {
      if (this.current(epoch)) {
        // Only the answer was lost: the receiver has it.
        if (
          this.listedDismissals.some(
            (item) => item.record === record && item.revision === revision,
          )
        )
          return;
        this.sentDismissals.delete(mark);
        this.showWaitingDismissals();
      }
      throw error;
    }
  };
  /** Asks the phone to mute the app. All of its cards go at once. */
  mute = async (appId: string) => {
    const epoch = this.epoch;
    const sent: { takenAt?: number } = {};
    this.sentMutes.set(appId, sent);
    this.showMutes([...this.view.mutes, appId]);
    try {
      const { profile, key, now } = await this.sealing(epoch);
      const id = crypto.randomUUID();
      const jwe = await sealMute(profile, key, id, appId, now);
      const { browserId } = profile;
      await this.send(epoch, '/mutes', { browserId, id, jwe });
      sent.takenAt = ++this.order;
    } catch (error) {
      if (this.current(epoch)) {
        // Only the answer was lost: the receiver has it.
        if (this.listedMutes.includes(appId)) return;
        this.sentMutes.delete(appId);
        this.showMutes([...this.listedMutes, ...this.sentMutes.keys()]);
      }
      throw error;
    }
  };
  /** Leaves `text` for the phone. Pushing the same `id` again never sends it twice. */
  pushText = async (id: string, text: string) => {
    const epoch = this.epoch;
    const { profile, key, now: sentAt } = await this.sealing(epoch);
    const jwe = await sealText(profile, key, id, text, sentAt);
    const { owner, installation, browserId } = profile;
    this.knownTexts.set(id, text);
    this.pushing.add(id);
    try {
      await this.send(epoch, '/texts', { browserId, id, jwe });
    } catch (error) {
      this.pushing.delete(id);
      throw error;
    }
    const current = () => this.current(epoch);
    if (!current() || !this.pushing.has(id)) return;
    this.unsettledTexts.add(id);
    await this.sentTexts.inTurn(async () => {
      // Withdrawn meanwhile: a copy saved now would read as delivered.
      if (!this.pushing.delete(id)) return;
      await this.sentTexts.add(
        { id, owner, installation, browserId, sentAt, jwe },
        current,
      );
      const { items } = this.view.texts;
      if (current() && !items.some((item) => item.id === id))
        this.showTextItems([{ id, sentAt, expired: false, text }, ...items]);
    });
  };
  /** Withdraws a text from the phone, or deletes this browser's copy of a delivered one. */
  removeText = async (id: string) => {
    const epoch = this.epoch;
    const { profile } = await this.load(epoch);
    const hide = () => {
      if (this.current(epoch))
        this.showTextItems(
          this.view.texts.items.filter((item) => item.id !== id),
        );
    };
    const delivered = await this.sentTexts.inTurn(async () => {
      // Before the receiver forgets it: a copy left behind would read as delivered.
      await this.sentTexts.remove(id);
      this.pushing.delete(id);
      this.unsettledTexts.delete(id);
      const item = this.view.texts.items.find((item) => item.id === id);
      if (item?.delivered) hide();
      return item?.delivered;
    });
    if (delivered) return;
    await this.send(epoch, `/texts/${id}/remove`, {
      browserId: profile?.browserId,
    });
    hide();
  };

  private async expire() {
    const epoch = this.epoch;
    if (!this.current(epoch)) return;
    const { items } = this.view.texts;
    // Without the receiver's time a delivered text may be too old, so it is hidden, but its copy stays.
    const timed = this.snapshots.serverNow() > 0;
    const fresh = items.filter(
      ({ delivered, sentAt }) =>
        !delivered || (timed && !this.outlived(sentAt)),
    );
    if (fresh.length < items.length) this.showTextItems(fresh);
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
        if (result.deleted) await this.sentTexts.clear();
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
      lost: () => this.snapshots.clockLost(),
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
  /**
   * A dormant tab keeps its view and local deadlines but leaves the receiver to this browser's active tab, which
   * announces a revocation.
   */
  setDormant(dormant: boolean) {
    if (this.dormant === dormant) return;
    this.dormant = dormant;
    if (dormant)
      this.connectionEvent('Another tab is active; receiver checks paused');
    // The next check reads the snapshot anew, so its view is a fresh one even if nothing changed.
    else this.snapshots.readAnew();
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
  /** Holds one session request; only a changed session, or one that keeps failing, runs a check. */
  private async wait(signal: AbortSignal) {
    const epoch = this.epoch;
    if (!this.current(epoch)) return;
    const browserId = (await this.load(epoch)).profile?.browserId ?? '';
    // The phone may have dealt with a text, a dismissal or a mute already, which leaves no change to wait for.
    const unsettled =
      this.unsettledTexts.size > 0 ||
      [...this.sentDismissals.values(), ...this.sentMutes.values()].some(
        ({ takenAt }) => takenAt !== undefined,
      );
    const known =
      !unsettled && this.version?.browserId === browserId
        ? this.version.value
        : undefined;
    try {
      const session = await this.readSession(
        epoch,
        browserId,
        known,
        // Without a known version the receiver answers at once, so the usual timeout applies.
        known === undefined
          ? { signal }
          : { timeoutMs: sessionWait.requestTimeoutMs, signal },
        this.loopChain,
      );
      if (signal.aborted) return;
      if (known === undefined || session.version !== known)
        await this.run(false, true, { browserId, read: async () => session });
    } catch (error) {
      if (!signal.aborted && this.current(epoch)) {
        if (error instanceof MirroringAuthorizationError)
          this.rejectAuthorization();
        else {
          // The retry is answered at once instead of held, so a recovery shows at once too.
          this.version = undefined;
          this.failingSince ??= performance.now();
          if (performance.now() - this.failingSince >= failureGraceMs)
            await this.run(false, true, {
              browserId,
              read: () => Promise.reject(error),
            });
        }
      }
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
