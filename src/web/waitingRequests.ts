import { textToPhoneLimits } from '../tailnet/contracts.js';

/** What opening the requests of one session takes: this browser's key, if known, and the receiver's time. */
type Reading = {
  key: string | undefined;
  now: number;
  /** False once the pairing the session was read for has ended, so that nothing of it is kept or shown. */
  current: () => boolean;
};
type Listed = readonly { id: string; jwe: string }[] | undefined;

/**
 * One kind of request from this browser that the phone hasn't dealt with yet, such as its dismissals. What a request
 * names is hidden from the moment the owner asks until a session read after the receiver took it no longer lists it.
 */
export class WaitingRequests<T> {
  /** Sent from this tab and listed by no session yet, by identity, and when the receiver took them. */
  private readonly sent = new Map<string, { item: T; takenAt?: number }>();
  /** What the last session's requests name. */
  private listed: readonly T[] = [];
  /** The listed requests this tab has opened, by ID. */
  private readonly known = new Map<string, { item: T; sentAt: number }>();
  private hidden: readonly T[] = [];

  /** `nextOrder` is the counter that also numbers session reads, so that a request and a session can be put in order. */
  constructor(
    private readonly identity: (item: T) => string,
    private readonly open: (
      key: string,
      id: string,
      jwe: string,
    ) => Promise<{ item: T; sentAt: number }>,
    private readonly nextOrder: () => number,
    private readonly changed: (hidden: readonly T[]) => void,
  ) {}

  /** The receiver took a request that no session has settled. */
  get unsettled() {
    return [...this.sent.values()].some(({ takenAt }) => takenAt !== undefined);
  }

  /** Hides `item` at once and sends its request with `post`. If that fails, the item returns. */
  async leave(item: T, post: () => Promise<void>) {
    const identity = this.identity(item);
    const request: { item: T; takenAt?: number } = { item };
    this.sent.set(identity, request);
    this.publish();
    try {
      await post();
      request.takenAt = this.nextOrder();
    } catch (error) {
      if (this.sent.get(identity) === request) this.sent.delete(identity);
      this.publish();
      // Only the answer was lost: the receiver has it.
      if (this.listed.some((listed) => this.identity(listed) === identity))
        return;
      throw error;
    }
  }

  /** Before a session's records are shown: also hides what it lists, and brings nothing back yet. */
  async preview(listed: Listed, reading: Reading) {
    const items = await this.opened(listed, reading);
    if (!reading.current()) return;
    this.listed = [...this.listed, ...items];
    this.publish();
  }

  /** Once a session's records are shown: hides only what still waits. `startedAt` is the session's place in the order. */
  async settle(listed: Listed, startedAt: number, reading: Reading) {
    const items = await this.opened(listed, reading);
    if (!reading.current()) return;
    this.listed = items;
    const waiting = new Set(items.map(this.identity));
    for (const [identity, { takenAt = startedAt }] of this.sent)
      if (waiting.has(identity) || takenAt < startedAt)
        this.sent.delete(identity);
    this.publish();
  }

  /** The pairing ended: forgets every request. */
  clear() {
    this.sent.clear();
    this.listed = [];
    this.known.clear();
    this.publish();
  }

  private publish() {
    const items = new Map<string, T>();
    for (const item of this.listed) items.set(this.identity(item), item);
    for (const [identity, { item }] of this.sent) items.set(identity, item);
    const hidden = [...items.values()];
    if (JSON.stringify(hidden) === JSON.stringify(this.hidden)) return;
    this.hidden = hidden;
    this.changed(hidden);
  }

  /**
   * Any device with the owner's login can leave a request, and the receiver can list an old one again, so only those
   * this browser sealed within a day may hide anything.
   */
  private async opened(listed: Listed = [], { key, now, current }: Reading) {
    await Promise.all(
      listed.map(async ({ id, jwe }) => {
        if (this.known.has(id) || !key) return;
        try {
          const content = await this.open(key, id, jwe);
          if (current()) this.known.set(id, content);
        } catch {}
      }),
    );
    return listed
      .flatMap(({ id }) => this.known.get(id) ?? [])
      .filter(
        ({ sentAt }) => Math.abs(now - sentAt) < textToPhoneLimits.lifetimeMs,
      )
      .map(({ item }) => item);
  }
}
