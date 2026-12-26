import type { DatabaseSync } from 'node:sqlite';
import {
  dismissalLimits,
  muteLimits,
  phoneWait,
  textToPhoneLimits,
  type TextToPhone,
  type WaitingDismissal,
  type WaitingMute,
  type WaitingTexts,
} from './contracts.js';
import { requireValue } from './validation.js';

type Sealed = { id: string; browserId: string; jwe: string };
export type LeftForPhone = {
  texts: Sealed;
  dismissals: Sealed & WaitingDismissal;
  mutes: Sealed;
};
type Kind = keyof LeftForPhone;

/** Each kind has its own table, `phone_<kind>`. `listed` is what the phone's listing says of one. */
const kinds = {
  texts: {
    limit: textToPhoneLimits.waiting,
    keptMs: textToPhoneLimits.markerMs,
    insert:
      '(id, browser_id, sent_at, jwe) VALUES($id, $browserId, $sentAt, $jwe)',
    // Texts are long, so the phone reads each on its own.
    listed: 'id, browser_id AS browserId',
  },
  dismissals: {
    limit: dismissalLimits.waiting,
    keptMs: textToPhoneLimits.lifetimeMs,
    insert:
      '(id, browser_id, record, revision, sent_at, jwe) VALUES($id, $browserId, $record, $revision, $sentAt, $jwe)',
    listed: 'id, browser_id AS browserId, record, revision, jwe',
  },
  mutes: {
    limit: muteLimits.waiting,
    keptMs: textToPhoneLimits.lifetimeMs,
    insert:
      '(id, browser_id, sent_at, jwe) VALUES($id, $browserId, $sentAt, $jwe)',
    listed: 'id, browser_id AS browserId, jwe',
  },
} as const satisfies Record<Kind, object>;
const allKinds = Object.keys(kinds) as Kind[];

/** Leaves out what no longer fits into one answer, counted over all its calls. */
function withinOneAnswer() {
  let room: number = phoneWait.listedCharacters;
  return <T>(entries: T[]) =>
    entries.filter((entry) => {
      room -= JSON.stringify(entry).length + 1;
      return room >= 0;
    });
}

/**
 * The texts, dismissals and mutes that browsers left for the phone, until it collects them or a day has passed.
 * The store checks who may leave or collect them, and does both in its transactions. Expiry before a read has none.
 */
export class WaitingForPhone {
  constructor(
    private readonly db: DatabaseSync,
    private readonly now: () => number,
  ) {
    db.exec(`
      CREATE TABLE IF NOT EXISTS phone_texts (
        id TEXT PRIMARY KEY, browser_id TEXT NOT NULL, sent_at INTEGER NOT NULL, jwe TEXT
      );
      CREATE TABLE IF NOT EXISTS phone_dismissals (
        id TEXT PRIMARY KEY, browser_id TEXT NOT NULL, record TEXT NOT NULL,
        revision INTEGER NOT NULL, sent_at INTEGER NOT NULL, jwe TEXT NOT NULL
      );
      CREATE TABLE IF NOT EXISTS phone_mutes (
        id TEXT PRIMARY KEY, browser_id TEXT NOT NULL, sent_at INTEGER NOT NULL, jwe TEXT NOT NULL
      );
    `);
  }

  /** Keeps what a browser left, once per ID and only so many at a time. */
  leave<K extends Kind>(kind: K, left: LeftForPhone[K]) {
    this.expire();
    const known = this.db
      .prepare(`SELECT browser_id FROM phone_${kind} WHERE id=?`)
      .get(left.id);
    requireValue(
      !known || known.browser_id === left.browserId,
      409,
      'Identity already used',
    );
    if (known) return;
    const { count } = this.db
      .prepare(
        `SELECT count(*) AS count FROM phone_${kind} WHERE browser_id=? AND jwe IS NOT NULL`,
      )
      .get(left.browserId)!;
    const { limit, insert } = kinds[kind];
    requireValue(
      Number(count) < limit,
      409,
      `${limit} ${kind} already wait for the phone.`,
    );
    this.db
      .prepare(`INSERT INTO phone_${kind}${insert}`)
      .run({ ...left, sentAt: this.now() });
  }

  removeText(browserId: string, id: string) {
    this.db
      .prepare('DELETE FROM phone_texts WHERE id=? AND browser_id=?')
      .run(id, browserId);
  }

  /**
   * Every browser's waiting texts, then dismissals, then mutes, each oldest first. What doesn't fit follows once the
   * phone has these.
   */
  forPhone(): Omit<WaitingTexts, 'version'> {
    const fitting = withinOneAnswer();
    const waiting = (kind: Kind) =>
      fitting(
        this.db
          .prepare(
            `SELECT ${kinds[kind].listed} FROM phone_${kind} WHERE sent_at>? ORDER BY sent_at, rowid`,
          )
          .all(this.expiredBefore()),
      );
    return {
      texts: waiting('texts') as WaitingTexts['texts'],
      dismissals: waiting('dismissals') as WaitingTexts['dismissals'],
      mutes: waiting('mutes') as WaitingTexts['mutes'],
    };
  }

  /** What `browserId` left: its texts, newest first and also expired ones, then its dismissals and mutes. */
  forBrowser(browserId: string): {
    texts: TextToPhone[];
    dismissals: { id: string; jwe: string }[];
    mutes: WaitingMute[];
  } {
    const fitting = withinOneAnswer();
    const sealed = (kind: 'dismissals' | 'mutes') =>
      fitting(
        this.db
          .prepare(
            `SELECT id, jwe FROM phone_${kind} WHERE browser_id=? AND sent_at>? ORDER BY sent_at, rowid`,
          )
          .all(browserId, this.expiredBefore()),
      ) as { id: string; jwe: string }[];
    return {
      texts: fitting(
        this.db
          .prepare(
            'SELECT id, sent_at FROM phone_texts WHERE browser_id=? ORDER BY sent_at DESC, rowid DESC',
          )
          .all(browserId)
          .map((row) => ({
            id: String(row.id),
            sentAt: Number(row.sent_at),
            expired: Number(row.sent_at) <= this.expiredBefore(),
          })),
      ),
      dismissals: sealed('dismissals'),
      mutes: sealed('mutes'),
    };
  }

  readText(id: string) {
    const row = this.db
      .prepare('SELECT jwe FROM phone_texts WHERE id=? AND sent_at>?')
      .get(id, this.expiredBefore());
    requireValue(row, 404, 'Waiting text not found');
    return { jwe: String(row.jwe) };
  }

  /** The phone has these. All kinds share one acknowledgement, as their IDs are random UUIDs. */
  collect(ids: readonly string[]) {
    const collect = allKinds.map((kind) =>
      this.db.prepare(`DELETE FROM phone_${kind} WHERE id=?`),
    );
    for (const id of ids) for (const table of collect) table.run(id);
  }

  /** Deletes what the phone never collected. A text's content goes first, and its marker later. */
  expire() {
    this.db
      .prepare(
        'UPDATE phone_texts SET jwe=NULL WHERE jwe IS NOT NULL AND sent_at<=?',
      )
      .run(this.expiredBefore());
    for (const kind of allKinds)
      this.db
        .prepare(`DELETE FROM phone_${kind} WHERE sent_at<=?`)
        .run(this.now() - kinds[kind].keptMs);
  }

  forget(browserId: string) {
    for (const kind of allKinds)
      this.db
        .prepare(`DELETE FROM phone_${kind} WHERE browser_id=?`)
        .run(browserId);
  }

  clear() {
    for (const kind of allKinds) this.db.exec(`DELETE FROM phone_${kind}`);
  }

  private expiredBefore() {
    return this.now() - textToPhoneLimits.lifetimeMs;
  }
}
