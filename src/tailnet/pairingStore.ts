import { DatabaseSync } from 'node:sqlite';
import { chmodSync, lstatSync, mkdirSync } from 'node:fs';
import { dirname } from 'node:path';
import { randomBytes, randomUUID } from 'node:crypto';
import {
  enrollmentLifetimeMs,
  pairingLifetimeMs,
  protocol,
  notificationLimits,
  textToPhoneLimits,
  dismissalLimits,
  muteLimits,
  type Approval,
  type Enrollment,
  type EnrollmentCode,
  type PairingResult,
  type PhoneIdentity,
  type PublicKey,
  type NotificationRecord,
  type NotificationManifest,
  type AcceptedSnapshot,
  type NotificationCleanup,
  type BrowserRevocation,
  type PhoneReset,
  type TextCollection,
  type TextToPhone,
  type WaitingDismissal,
  type WaitingMute,
  type WaitingTexts,
} from './contracts.js';
import { digest, keyIdentity, requireValue } from './validation.js';

type PhoneRow = {
  id: string;
  key: string;
  sequence: number;
  epoch: number;
  last_jws: string | null;
};
type RequestRow = {
  id: string;
  installation: string;
  browser_id: string;
  key: string;
  commitment: string;
  confirmation_commitment: string;
  expires: number;
  status: PairingResult['status'];
  approval: string | null;
};

// All mutation validation and acknowledgement state commit in one SQLite transaction.
// No readable notification data, account tokens, QR secrets or private keys enter this store.
export class PairingStore {
  private readonly db: DatabaseSync;
  constructor(
    file: string,
    private readonly origin: string,
    private readonly owner: string,
    private readonly now: () => number = Date.now,
  ) {
    mkdirSync(dirname(file), { recursive: true, mode: 0o700 });
    requireValue(
      (lstatSync(dirname(file)).mode & 0o077) === 0,
      400,
      'Private receiver data directory required',
    );
    try {
      requireValue(
        lstatSync(file).isFile(),
        400,
        'Regular database file required',
      );
    } catch (error) {
      if (
        !(error instanceof Error && 'code' in error && error.code === 'ENOENT')
      )
        throw error;
    }
    this.db = new DatabaseSync(file);
    chmodSync(file, 0o600);
    this.db.exec(`
      PRAGMA journal_mode=WAL;
      PRAGMA synchronous=FULL;
      PRAGMA foreign_keys=ON;
      PRAGMA busy_timeout=5000;
      PRAGMA max_page_count=65536;
      PRAGMA wal_autocheckpoint=64;
      PRAGMA journal_size_limit=1048576;
      CREATE TABLE IF NOT EXISTS configuration (id INTEGER PRIMARY KEY CHECK(id=1), origin TEXT NOT NULL, owner TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS phones (
        id TEXT PRIMARY KEY, key TEXT NOT NULL, active INTEGER NOT NULL,
        sequence INTEGER NOT NULL DEFAULT 0, epoch INTEGER NOT NULL DEFAULT 0, last_jws TEXT
      );
      CREATE UNIQUE INDEX IF NOT EXISTS single_active_phone ON phones(active) WHERE active=1;
      CREATE TABLE IF NOT EXISTS enrollment (
        hash TEXT PRIMARY KEY, expires INTEGER NOT NULL, expected TEXT,
        used_installation TEXT, receipt_hash TEXT
      );
      CREATE TABLE IF NOT EXISTS pairings (
        id TEXT PRIMARY KEY, installation TEXT NOT NULL REFERENCES phones(id),
        browser_id TEXT NOT NULL, key TEXT NOT NULL, commitment TEXT NOT NULL, confirmation_commitment TEXT NOT NULL,
        expires INTEGER NOT NULL, status TEXT NOT NULL, approval TEXT
      );
      CREATE TABLE IF NOT EXISTS recipients (
        installation TEXT NOT NULL REFERENCES phones(id), browser_id TEXT NOT NULL,
        key TEXT NOT NULL, approval TEXT NOT NULL, paired_at INTEGER, last_seen_at INTEGER,
        PRIMARY KEY(installation, browser_id)
      );
      CREATE TABLE IF NOT EXISTS revocations (
        installation TEXT NOT NULL REFERENCES phones(id), browser_id TEXT NOT NULL,
        jws TEXT NOT NULL, sequence INTEGER NOT NULL, epoch INTEGER NOT NULL,
        PRIMARY KEY(installation, browser_id)
      );
      CREATE TABLE IF NOT EXISTS notification_snapshot (
        id INTEGER PRIMARY KEY CHECK(id=1), revision INTEGER NOT NULL,
        epoch INTEGER NOT NULL, jws TEXT NOT NULL, accepted_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS notification_records (
        revision INTEGER NOT NULL, epoch INTEGER NOT NULL, id TEXT NOT NULL,
        hash TEXT NOT NULL, jws TEXT NOT NULL, PRIMARY KEY(revision, id)
      );
      CREATE TABLE IF NOT EXISTS notification_publication (
        id INTEGER PRIMARY KEY CHECK(id=1), revision INTEGER NOT NULL,
        epoch INTEGER NOT NULL, open INTEGER NOT NULL, started_at INTEGER NOT NULL
      );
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
      DROP TABLE IF EXISTS battery_registration;
      DROP TABLE IF EXISTS battery_requests;
      DROP TABLE IF EXISTS battery_latest;
    `);
    // Recipients stored before pairing times were recorded lack both columns.
    const recipientColumns = new Set(
      this.db
        .prepare('PRAGMA table_info(recipients)')
        .all()
        .map((column) => String(column.name)),
    );
    for (const column of ['paired_at', 'last_seen_at'])
      if (!recipientColumns.has(column))
        this.db.exec(`ALTER TABLE recipients ADD COLUMN ${column} INTEGER`);
    try {
      this.transaction(() => {
        const previous = this.db
          .prepare('SELECT origin, owner FROM configuration WHERE id=1')
          .get();
        requireValue(
          !previous || (previous.origin === origin && previous.owner === owner),
          409,
          'Storage belongs to another origin or owner',
        );
        this.db
          .prepare('INSERT OR IGNORE INTO configuration VALUES(1, ?, ?)')
          .run(origin, owner);
        const staged = this.db
          .prepare('SELECT max(revision) AS revision FROM notification_records')
          .get();
        const revision = Math.max(
          this.snapshotRevision(),
          Number(staged?.revision ?? 0),
        );
        this.db
          .prepare(
            'INSERT OR IGNORE INTO notification_publication VALUES(1, ?, ?, ?, ?)',
          )
          .run(
            revision,
            this.phone()?.epoch ?? 0,
            revision > this.snapshotRevision() ? 1 : 0,
            this.now(),
          );
      });
    } catch (error) {
      this.db.close();
      throw error;
    }
  }

  private transaction<T>(operation: () => T): T {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const result = operation();
      this.db.exec('COMMIT');
      return result;
    } catch (error) {
      this.db.exec('ROLLBACK');
      throw error;
    }
  }

  private phoneRow(): PhoneRow | undefined {
    return this.db.prepare('SELECT * FROM phones WHERE active=1').get() as
      | PhoneRow
      | undefined;
  }

  phone(): PhoneIdentity | null {
    const row = this.phoneRow();
    return row
      ? {
          installation: row.id,
          publicKey: JSON.parse(row.key),
          sequence: row.sequence,
          epoch: row.epoch,
        }
      : null;
  }

  reset(command: PhoneReset) {
    return this.transaction(() => {
      const phone = this.db
        .prepare('SELECT * FROM phones WHERE id=?')
        .get(command.installation);
      if (!phone) {
        // A lost enrollment acknowledgement may still be in flight. Never acknowledge
        // an absent installation while its enrollment code can still create it.
        requireValue(
          command.enrollmentHash,
          409,
          'Enrollment outcome unavailable',
        );
        const enrollment = this.db
          .prepare('SELECT expires FROM enrollment WHERE hash=?')
          .get(command.enrollmentHash);
        requireValue(
          !enrollment || Number(enrollment.expires) <= this.now(),
          409,
          'Enrollment may still complete',
        );
      } else {
        requireValue(
          keyIdentity(JSON.parse(String(phone.key))) ===
            keyIdentity(command.publicKey),
          403,
          'Pinned reset key required',
        );
        if (phone.active === 1) {
          this.db
            .prepare('UPDATE phones SET active=0, last_jws=NULL WHERE id=?')
            .run(command.installation);
          this.db.exec(
            'DELETE FROM recipients; DELETE FROM pairings; DELETE FROM revocations; DELETE FROM notification_records; DELETE FROM notification_snapshot; DELETE FROM notification_publication; DELETE FROM phone_texts; DELETE FROM phone_dismissals; DELETE FROM phone_mutes;',
          );
          this.db
            .prepare('DELETE FROM enrollment WHERE expected=?')
            .run(command.installation);
        }
      }
      return { installation: command.installation, reset: true };
    });
  }

  // Operator-only operation: deliberately not reachable from the HTTP interface.
  issueEnrollment(replaceInstallation?: string): EnrollmentCode {
    return this.transaction(() => {
      const current = this.phoneRow();
      requireValue(
        (current?.id ?? null) === (replaceInstallation ?? null),
        409,
        'Explicit current installation required for replacement',
      );
      const token = randomBytes(32).toString('base64url');
      const expiresAt = this.now() + enrollmentLifetimeMs;
      this.db.exec('DELETE FROM enrollment');
      this.db
        .prepare(
          'INSERT INTO enrollment(hash, expires, expected) VALUES(?, ?, ?)',
        )
        .run(digest(token), expiresAt, current?.id ?? null);
      return {
        protocol,
        type: 'enroll-phone',
        origin: this.origin,
        owner: this.owner,
        token,
        expiresAt,
      };
    });
  }

  enroll(command: Enrollment, token: string, jws: string): PhoneIdentity {
    return this.transaction(() => {
      const row = this.db
        .prepare('SELECT * FROM enrollment WHERE hash=?')
        .get(digest(token));
      requireValue(row, 403, 'Operator enrollment code required');
      if (row.used_installation) {
        requireValue(
          row.used_installation === command.installation &&
            row.receipt_hash === digest(jws) &&
            this.phoneRow()?.id === command.installation,
          409,
          'Enrollment code already consumed',
        );
        return this.phone()!;
      }
      requireValue(
        Number(row.expires) > this.now(),
        410,
        'Enrollment code expired',
      );
      requireValue(
        (this.phoneRow()?.id ?? null) === row.expected,
        409,
        'Enrollment target changed',
      );
      requireValue(
        !this.db
          .prepare('SELECT id FROM phones WHERE id=?')
          .get(command.installation),
        409,
        'Installation identity already used',
      );
      this.db.exec(
        'UPDATE phones SET active=0, last_jws=NULL; DELETE FROM recipients; DELETE FROM pairings; DELETE FROM revocations; DELETE FROM notification_records; DELETE FROM notification_snapshot; DELETE FROM notification_publication; DELETE FROM phone_texts; DELETE FROM phone_dismissals; DELETE FROM phone_mutes;',
      );
      this.db
        .prepare('INSERT INTO phones(id, key, active) VALUES(?, ?, 1)')
        .run(command.installation, JSON.stringify(command.publicKey));
      this.db
        .prepare(
          'UPDATE enrollment SET used_installation=?, receipt_hash=? WHERE hash=?',
        )
        .run(command.installation, digest(jws), digest(token));
      return this.phone()!;
    });
  }

  private result(row: RequestRow): PairingResult {
    return {
      protocol,
      origin: this.origin,
      owner: this.owner,
      installation: row.installation,
      requestId: row.id,
      browserId: row.browser_id,
      publicKey: JSON.parse(row.key),
      commitment: row.commitment,
      confirmationCommitment: row.confirmation_commitment,
      expiresAt: row.expires,
      status: row.status,
      approvalJws: row.approval,
      serverNow: this.now(),
    };
  }

  private requestRow(id: string): RequestRow | undefined {
    return this.db.prepare('SELECT * FROM pairings WHERE id=?').get(id) as
      | RequestRow
      | undefined;
  }

  request(
    browserId: string,
    key: PublicKey,
    commitment: string,
    confirmationCommitment: string,
  ): PairingResult {
    return this.transaction(() => {
      const phone = this.phoneRow();
      requireValue(phone, 409, 'Enroll the phone first');
      this.db
        .prepare("DELETE FROM pairings WHERE status!='paired' AND expires<=?")
        .run(this.now());
      requireValue(
        !this.db
          .prepare(
            'SELECT browser_id FROM recipients WHERE installation=? AND browser_id=?',
          )
          .get(phone.id, browserId),
        409,
        'Browser identity already paired',
      );
      requireValue(
        !this.db
          .prepare(
            'SELECT browser_id FROM revocations WHERE installation=? AND browser_id=?',
          )
          .get(phone.id, browserId),
        409,
        'Revoked browser requires a fresh identity',
      );
      const prior = this.db
        .prepare(
          "SELECT * FROM pairings WHERE installation=? AND browser_id=? AND status IN ('pending', 'approved')",
        )
        .get(phone.id, browserId) as RequestRow | undefined;
      if (prior) {
        requireValue(
          keyIdentity(JSON.parse(prior.key)) === keyIdentity(key) &&
            prior.commitment === commitment &&
            prior.confirmation_commitment === confirmationCommitment,
          409,
          'Pending browser identity changed',
        );
        return this.result(prior);
      }
      const count = this.db
        .prepare(
          "SELECT count(*) AS count FROM pairings WHERE status IN ('pending', 'approved')",
        )
        .get()!;
      requireValue(
        Number(count.count) < 8,
        429,
        'Wait for pending pairing requests to finish or expire',
      );
      const id = randomUUID();
      this.db
        .prepare('INSERT INTO pairings VALUES(?, ?, ?, ?, ?, ?, ?, ?, NULL)')
        .run(
          id,
          phone.id,
          browserId,
          JSON.stringify(key),
          commitment,
          confirmationCommitment,
          this.now() + pairingLifetimeMs,
          'pending',
        );
      return this.result(this.requestRow(id)!);
    });
  }

  read(id: string): PairingResult {
    const row = this.requestRow(id);
    requireValue(
      row && row.installation === this.phoneRow()?.id,
      404,
      'Pairing request not found',
    );
    requireValue(
      row.status === 'paired' || row.expires > this.now(),
      410,
      'Pairing request expired',
    );
    return this.result(row);
  }

  cancel(id: string): PairingResult {
    return this.transaction(() => {
      const current = this.read(id);
      requireValue(
        current.status !== 'paired',
        409,
        'An active pairing requires phone revocation',
      );
      this.db
        .prepare("UPDATE pairings SET status='cancelled' WHERE id=?")
        .run(id);
      return this.read(id);
    });
  }

  approve(command: Approval, jws: string): PairingResult {
    return this.transaction(() => {
      const phone = this.phoneRow();
      requireValue(
        phone && phone.id === command.installation,
        409,
        'Wrong phone installation',
      );
      const row = this.requestRow(command.requestId);
      requireValue(
        row && row.installation === phone.id,
        404,
        'Pairing request not found',
      );
      if (['approved', 'paired'].includes(row.status) && row.approval === jws)
        return this.result(row);
      requireValue(
        row.status === 'pending' && row.expires > this.now(),
        409,
        'Pairing cancelled, consumed or expired',
      );
      requireValue(
        !this.db
          .prepare(
            "SELECT id FROM pairings WHERE status='approved' AND expires>?",
          )
          .get(this.now()),
        409,
        'Finish or cancel the previous browser approval first',
      );
      requireValue(
        command.sequence === phone.sequence + 1 &&
          command.epoch === phone.epoch + 1 &&
          command.browserId === row.browser_id &&
          command.commitment === row.commitment &&
          command.confirmationCommitment === row.confirmation_commitment &&
          command.expiresAt === row.expires &&
          keyIdentity(command.publicKey) === keyIdentity(JSON.parse(row.key)),
        409,
        'Pairing context or phone generation changed',
      );
      requireValue(
        !this.db
          .prepare(
            'SELECT browser_id FROM recipients WHERE installation=? AND browser_id=?',
          )
          .get(phone.id, row.browser_id),
        409,
        'Browser already approved',
      );
      this.db
        .prepare("UPDATE pairings SET status='approved', approval=? WHERE id=?")
        .run(jws, row.id);
      this.db
        .prepare('UPDATE phones SET sequence=?, epoch=?, last_jws=? WHERE id=?')
        .run(command.sequence, command.epoch, jws, phone.id);
      return this.result(this.requestRow(row.id)!);
    });
  }

  confirm(id: string, token: string): PairingResult {
    return this.transaction(() => {
      const row = this.requestRow(id);
      requireValue(
        row &&
          row.installation === this.phoneRow()?.id &&
          digest(token) === row.confirmation_commitment,
        403,
        'Browser confirmation required',
      );
      if (row.status === 'paired') return this.result(row);
      requireValue(
        row.status === 'approved' && row.expires > this.now(),
        409,
        'Live phone approval required',
      );
      this.db
        .prepare(
          'INSERT INTO recipients(installation, browser_id, key, approval, paired_at) VALUES(?, ?, ?, ?, ?)',
        )
        .run(
          row.installation,
          row.browser_id,
          row.key,
          row.approval!,
          this.now(),
        );
      this.db.prepare("UPDATE pairings SET status='paired' WHERE id=?").run(id);
      return this.result(this.requestRow(id)!);
    });
  }

  revoke(command: BrowserRevocation, jws: string) {
    return this.transaction(() => {
      const phone = this.phoneRow();
      requireValue(
        phone?.id === command.installation,
        409,
        'Wrong phone installation',
      );
      const receipt = this.db
        .prepare(
          'SELECT jws FROM revocations WHERE installation=? AND browser_id=?',
        )
        .get(phone.id, command.browserId);
      if (receipt?.jws === jws)
        return {
          jws,
          browserId: command.browserId,
          sequence: command.sequence,
          epoch: command.epoch,
        };
      requireValue(
        command.sequence === phone.sequence + 1 &&
          command.epoch === phone.epoch + 1,
        409,
        'Recipient generation changed',
      );
      requireValue(
        this.recipients().some(
          (entry) => entry.browserId === command.browserId,
        ),
        409,
        'Active paired browser required',
      );
      this.db
        .prepare('DELETE FROM recipients WHERE installation=? AND browser_id=?')
        .run(phone.id, command.browserId);
      this.db
        .prepare('DELETE FROM phone_texts WHERE browser_id=?')
        .run(command.browserId);
      this.db
        .prepare('DELETE FROM phone_dismissals WHERE browser_id=?')
        .run(command.browserId);
      this.db
        .prepare('DELETE FROM phone_mutes WHERE browser_id=?')
        .run(command.browserId);
      // An unconfirmed proof reserves an older generation; it cannot activate after this cutover.
      this.db
        .prepare(
          "UPDATE pairings SET status='cancelled' WHERE installation=? AND (browser_id=? OR status='approved')",
        )
        .run(phone.id, command.browserId);
      this.db
        .prepare('INSERT INTO revocations VALUES(?, ?, ?, ?, ?)')
        .run(phone.id, command.browserId, jws, command.sequence, command.epoch);
      this.db
        .prepare('UPDATE phones SET sequence=?, epoch=?, last_jws=? WHERE id=?')
        .run(command.sequence, command.epoch, jws, phone.id);
      this.db
        .prepare('UPDATE notification_publication SET open=0 WHERE id=1')
        .run();
      if (this.recipients().length === 0)
        this.db.exec(
          'DELETE FROM notification_snapshot; DELETE FROM notification_records;',
        );
      else this.deleteUnreferenced();
      return {
        jws,
        browserId: command.browserId,
        sequence: command.sequence,
        epoch: command.epoch,
      };
    });
  }

  recipients(): { browserId: string; publicKey: PublicKey }[] {
    const phone = this.phoneRow();
    if (!phone) return [];
    return this.db
      .prepare(
        'SELECT browser_id, key FROM recipients WHERE installation=? ORDER BY browser_id',
      )
      .all(phone.id)
      .map((row) => ({
        browserId: String(row.browser_id),
        publicKey: JSON.parse(String(row.key)),
      }));
  }

  /** When each recipient was paired and last seen, where known; kept apart from the recipient list the phone hashes. */
  recipientTimes(): Record<string, { pairedAt?: number; lastSeenAt?: number }> {
    const phone = this.phoneRow();
    if (!phone) return {};
    return Object.fromEntries(
      this.db
        .prepare(
          'SELECT browser_id, paired_at, last_seen_at FROM recipients WHERE installation=? ORDER BY browser_id',
        )
        .all(phone.id)
        .map((row) => [
          String(row.browser_id),
          {
            ...(row.paired_at === null
              ? {}
              : { pairedAt: Number(row.paired_at) }),
            ...(row.last_seen_at === null
              ? {}
              : { lastSeenAt: Number(row.last_seen_at) }),
          },
        ]),
    );
  }

  /** Marks a recipient seen, at most once a minute so a waiting dashboard rarely writes. */
  seen(browserId: string) {
    const phone = this.phoneRow();
    if (!phone) return;
    const now = this.now();
    this.db
      .prepare(
        'UPDATE recipients SET last_seen_at=? WHERE installation=? AND browser_id=? AND (last_seen_at IS NULL OR last_seen_at < ?)',
      )
      .run(now, phone.id, browserId, now - 60_000);
  }

  /** One browser's share of the session: its own recipient entry and latest pairing request. */
  browserView(browserId: string | null): {
    recipients: { browserId: string; publicKey: PublicKey }[];
    pairing: { requestId: string; status: string } | null;
    texts: TextToPhone[];
    dismissals: WaitingDismissal[];
    mutes: WaitingMute[];
  } {
    const phone = this.phoneRow();
    if (!browserId || !phone)
      return {
        recipients: [],
        pairing: null,
        texts: [],
        dismissals: [],
        mutes: [],
      };
    const recipient = this.db
      .prepare(
        'SELECT key FROM recipients WHERE installation=? AND browser_id=?',
      )
      .get(phone.id, browserId);
    const pairing = this.db
      .prepare(
        'SELECT id, status FROM pairings WHERE installation=? AND browser_id=? ORDER BY rowid DESC LIMIT 1',
      )
      .get(phone.id, browserId);
    return {
      recipients: recipient
        ? [{ browserId, publicKey: JSON.parse(String(recipient.key)) }]
        : [],
      pairing: pairing
        ? { requestId: String(pairing.id), status: String(pairing.status) }
        : null,
      texts: this.db
        .prepare(
          'SELECT id, sent_at FROM phone_texts WHERE browser_id=? ORDER BY sent_at DESC, rowid DESC',
        )
        .all(browserId)
        .map((row) => ({
          id: String(row.id),
          sentAt: Number(row.sent_at),
          expired: Number(row.sent_at) <= this.textsExpiredBefore(),
        })),
      dismissals: this.db
        .prepare(
          'SELECT record, revision FROM phone_dismissals WHERE browser_id=? AND sent_at>? ORDER BY sent_at, rowid',
        )
        .all(browserId, this.textsExpiredBefore())
        .map((row) => ({
          record: String(row.record),
          revision: Number(row.revision),
        })),
      mutes: this.waitingMutes()
        .filter((mute) => mute.browserId === browserId)
        .map(({ id, jwe }) => ({ id, jwe })),
    };
  }

  private textsExpiredBefore() {
    return this.now() - textToPhoneLimits.lifetimeMs;
  }

  /** Deletes the content of texts the phone never collected, and later their markers. */
  expireTexts() {
    this.db
      .prepare(
        'UPDATE phone_texts SET jwe=NULL WHERE jwe IS NOT NULL AND sent_at<=?',
      )
      .run(this.textsExpiredBefore());
    this.db
      .prepare('DELETE FROM phone_texts WHERE sent_at<=?')
      .run(this.now() - textToPhoneLimits.markerMs);
    this.db
      .prepare('DELETE FROM phone_dismissals WHERE sent_at<=?')
      .run(this.textsExpiredBefore());
    this.db
      .prepare('DELETE FROM phone_mutes WHERE sent_at<=?')
      .run(this.textsExpiredBefore());
  }

  leaveText(text: { id: string; browserId: string; jwe: string }) {
    return this.transaction(() => {
      this.requireRecipient(text.browserId);
      this.expireTexts();
      const known = this.db
        .prepare('SELECT browser_id FROM phone_texts WHERE id=?')
        .get(text.id);
      requireValue(
        !known || known.browser_id === text.browserId,
        409,
        'Text identity already used',
      );
      if (known) return { waiting: true };
      const { count } = this.db
        .prepare(
          'SELECT count(*) AS count FROM phone_texts WHERE browser_id=? AND jwe IS NOT NULL',
        )
        .get(text.browserId)!;
      requireValue(
        Number(count) < textToPhoneLimits.waiting,
        409,
        'Too many texts wait for the phone',
      );
      this.db
        .prepare('INSERT INTO phone_texts VALUES(?, ?, ?, ?)')
        .run(text.id, text.browserId, this.now(), text.jwe);
      return { waiting: true };
    });
  }

  leaveDismissal(dismissal: {
    id: string;
    browserId: string;
    record: string;
    revision: number;
    jwe: string;
  }) {
    return this.leave('dismissals', dismissalLimits.waiting, dismissal, () =>
      this.db
        .prepare('INSERT INTO phone_dismissals VALUES(?, ?, ?, ?, ?, ?)')
        .run(
          dismissal.id,
          dismissal.browserId,
          dismissal.record,
          dismissal.revision,
          this.now(),
          dismissal.jwe,
        ),
    );
  }

  leaveMute(mute: WaitingMute & { browserId: string }) {
    return this.leave('mutes', muteLimits.waiting, mute, () =>
      this.db
        .prepare('INSERT INTO phone_mutes VALUES(?, ?, ?, ?)')
        .run(mute.id, mute.browserId, this.now(), mute.jwe),
    );
  }

  /** Inserts what a paired browser leaves for the phone, once per ID and at most `limit` at a time. */
  private leave(
    kind: 'dismissals' | 'mutes',
    limit: number,
    { id, browserId }: { id: string; browserId: string },
    insert: () => void,
  ) {
    return this.transaction(() => {
      this.requireRecipient(browserId);
      this.expireTexts();
      const known = this.db
        .prepare(`SELECT browser_id FROM phone_${kind} WHERE id=?`)
        .get(id);
      requireValue(
        !known || known.browser_id === browserId,
        409,
        'Identity already used',
      );
      if (known) return { waiting: true };
      const { count } = this.db
        .prepare(
          `SELECT count(*) AS count FROM phone_${kind} WHERE browser_id=?`,
        )
        .get(browserId)!;
      requireValue(
        Number(count) < limit,
        409,
        `${limit} ${kind} already wait for the phone.`,
      );
      insert();
      return { waiting: true };
    });
  }

  removeText(browserId: string, id: string) {
    this.requireRecipient(browserId);
    this.db
      .prepare('DELETE FROM phone_texts WHERE id=? AND browser_id=?')
      .run(id, browserId);
    return { removed: true };
  }

  /** Every browser's waiting texts, dismissals and mutes, oldest first. */
  waitingForPhone(): Omit<WaitingTexts, 'version'> {
    return {
      texts: this.waitingTexts(),
      dismissals: this.db
        .prepare(
          'SELECT id, browser_id, record, revision, jwe FROM phone_dismissals WHERE sent_at>? ORDER BY sent_at, rowid',
        )
        .all(this.textsExpiredBefore())
        .map((row) => ({
          id: String(row.id),
          browserId: String(row.browser_id),
          record: String(row.record),
          revision: Number(row.revision),
          jwe: String(row.jwe),
        })),
      mutes: this.waitingMutes(),
    };
  }

  private waitingMutes(): WaitingTexts['mutes'] {
    return this.db
      .prepare(
        'SELECT id, browser_id, jwe FROM phone_mutes WHERE sent_at>? ORDER BY sent_at, rowid',
      )
      .all(this.textsExpiredBefore())
      .map((row) => ({
        id: String(row.id),
        browserId: String(row.browser_id),
        jwe: String(row.jwe),
      }));
  }

  private waitingTexts(): { id: string; browserId: string }[] {
    return this.db
      .prepare(
        'SELECT id, browser_id FROM phone_texts WHERE sent_at>? ORDER BY sent_at, rowid',
      )
      .all(this.textsExpiredBefore())
      .map((row) => ({
        id: String(row.id),
        browserId: String(row.browser_id),
      }));
  }

  readText(id: string) {
    const row = this.db
      .prepare('SELECT jwe FROM phone_texts WHERE id=? AND sent_at>?')
      .get(id, this.textsExpiredBefore());
    requireValue(row, 404, 'Waiting text not found');
    return { jwe: String(row.jwe) };
  }

  collectTexts(command: TextCollection) {
    return this.transaction(() => {
      requireValue(
        this.phoneRow()?.id === command.installation,
        409,
        'Wrong phone installation',
      );
      // Texts, dismissals and mutes share one acknowledgement; their IDs are random UUIDs.
      const collect = [
        this.db.prepare('DELETE FROM phone_texts WHERE id=?'),
        this.db.prepare('DELETE FROM phone_dismissals WHERE id=?'),
        this.db.prepare('DELETE FROM phone_mutes WHERE id=?'),
      ];
      for (const id of command.ids) for (const table of collect) table.run(id);
      return { collected: true };
    });
  }

  snapshotRevision(): number {
    return Number(
      this.db
        .prepare('SELECT revision FROM notification_snapshot WHERE id=1')
        .get()?.revision ?? 0,
    );
  }

  publicationRevision(): number {
    return Math.max(
      this.snapshotRevision(),
      Number(
        this.db
          .prepare('SELECT revision FROM notification_publication WHERE id=1')
          .get()?.revision ?? 0,
      ),
    );
  }

  private activeManifest(): NotificationManifest | undefined {
    const row = this.db
      .prepare('SELECT jws FROM notification_snapshot WHERE id=1')
      .get();
    return row
      ? (JSON.parse(
          Buffer.from(String(row.jws).split('.')[1]!, 'base64url').toString(
            'utf8',
          ),
        ) as NotificationManifest)
      : undefined;
  }

  private deleteUnreferenced(manifest = this.activeManifest()) {
    const retained = new Set(
      manifest?.records.map(
        (record) => `${record.revision ?? manifest.revision}:${record.id}`,
      ),
    );
    let deleted = 0;
    for (const row of this.db
      .prepare('SELECT revision, id FROM notification_records')
      .all()) {
      if (!retained.has(`${row.revision}:${row.id}`))
        deleted += Number(
          this.db
            .prepare(
              'DELETE FROM notification_records WHERE revision=? AND id=?',
            )
            .run(Number(row.revision), String(row.id)).changes,
        );
    }
    return deleted;
  }

  private beginPublication(command: NotificationRecord | NotificationManifest) {
    const control = this.db
      .prepare('SELECT * FROM notification_publication WHERE id=1')
      .get();
    const revision = this.publicationRevision();
    requireValue(
      command.revision === revision + 1 ||
        (command.revision === revision &&
          control?.open === 1 &&
          control.epoch === command.epoch),
      409,
      'Next open notification publication required',
    );
    if (command.revision === revision + 1) {
      this.deleteUnreferenced();
      this.db
        .prepare(
          'INSERT OR REPLACE INTO notification_publication VALUES(1, ?, ?, 1, ?)',
        )
        .run(command.revision, command.epoch, this.now());
    }
  }

  private publicationContext(
    command: NotificationRecord | NotificationManifest | NotificationCleanup,
  ) {
    const phone = this.phoneRow();
    requireValue(
      phone &&
        phone.id === command.installation &&
        phone.epoch === command.epoch,
      409,
      'Phone or recipient generation changed',
    );
    const stopping =
      command.type === 'notification-cleanup' ||
      (command.type === 'notification-snapshot' &&
        command.state !== 'synced' &&
        command.records.length === 0);
    requireValue(
      stopping ||
        !this.db
          .prepare(
            "SELECT id FROM pairings WHERE status='approved' AND expires>?",
          )
          .get(this.now()),
      409,
      'Browser approval awaits confirmation',
    );
  }

  private requireActiveRecipients(envelopes: NotificationRecord['envelopes']) {
    const recipients = this.recipients()
      .map((entry) => entry.browserId)
      .sort();
    requireValue(
      recipients.length > 0 &&
        JSON.stringify(envelopes.map((entry) => entry.browserId).sort()) ===
          JSON.stringify(recipients),
      409,
      'Exact active recipients required',
    );
  }

  stageRecord(command: NotificationRecord, jws: string) {
    return this.transaction(() => {
      this.publicationContext(command);
      this.requireActiveRecipients(command.envelopes);
      const previous = this.db
        .prepare(
          'SELECT hash FROM notification_records WHERE revision=? AND id=?',
        )
        .get(command.revision, command.id);
      if (previous) {
        requireValue(
          previous.hash === digest(jws),
          409,
          'Conflicting notification record',
        );
        return { staged: true };
      }
      this.beginPublication(command);
      const count = Number(
        this.db
          .prepare(
            'SELECT count(*) AS count FROM notification_records WHERE revision=?',
          )
          .get(command.revision)!.count,
      );
      requireValue(
        count < notificationLimits.records,
        413,
        'Notification record limit exceeded',
      );
      this.db
        .prepare('INSERT INTO notification_records VALUES(?, ?, ?, ?, ?)')
        .run(command.revision, command.epoch, command.id, digest(jws), jws);
      return { staged: true };
    });
  }

  commitSnapshot(command: NotificationManifest, jws: string): AcceptedSnapshot {
    return this.transaction(() => {
      this.publicationContext(command);
      const previous = this.db
        .prepare('SELECT * FROM notification_snapshot WHERE id=1')
        .get();
      if (previous?.jws === jws)
        return { jws, acceptedAt: Number(previous.accepted_at) };
      this.beginPublication(command);
      requireValue(
        command.state !== 'synced' || this.recipients().length > 0,
        409,
        'Pair a browser first',
      );
      if (command.details) {
        this.requireActiveRecipients(command.details);
      }
      for (const record of command.records) {
        const staged = this.db
          .prepare(
            'SELECT hash, epoch FROM notification_records WHERE revision=? AND id=?',
          )
          .get(record.revision ?? command.revision, record.id);
        requireValue(
          staged?.hash === record.hash && staged.epoch === command.epoch,
          409,
          'Complete matching encrypted records required',
        );
      }
      const acceptedAt = this.now();
      this.db
        .prepare(
          'INSERT OR REPLACE INTO notification_snapshot VALUES(1, ?, ?, ?, ?)',
        )
        .run(command.revision, command.epoch, jws, acceptedAt);
      this.deleteUnreferenced(command);
      this.db
        .prepare('UPDATE notification_publication SET open=0 WHERE id=1')
        .run();
      return { jws, acceptedAt };
    });
  }

  cleanupNotifications(command: NotificationCleanup) {
    return this.transaction(() => {
      this.publicationContext(command);
      requireValue(
        command.revision === this.publicationRevision(),
        409,
        'Cleanup publication generation changed',
      );
      requireValue(
        command.before <= this.now() - notificationLimits.stagingLifetimeMs,
        400,
        'Staging retention interval required',
      );
      const control = this.db
        .prepare('SELECT * FROM notification_publication WHERE id=1')
        .get();
      if (!control?.open || Number(control.started_at) > command.before)
        return { deleted: 0 };
      const deleted = this.deleteUnreferenced();
      // Closing, not rewinding, prevents delayed retries from resurrecting swept work.
      this.db
        .prepare('UPDATE notification_publication SET open=0 WHERE id=1')
        .run();
      return { deleted };
    });
  }

  private requireRecipient(browserId: string) {
    requireValue(
      this.recipients().some((entry) => entry.browserId === browserId),
      403,
      'Active paired browser required',
    );
  }

  /** Operator/runtime maintenance, never dependent on an authenticated browser or phone request. */
  maintainNotifications() {
    return this.transaction(() => {
      this.expireTexts();
      let deleted = 0;
      const snapshot = this.db
        .prepare('SELECT accepted_at FROM notification_snapshot WHERE id=1')
        .get();
      if (
        snapshot &&
        Number(snapshot.accepted_at) <=
          this.now() - notificationLimits.snapshotLifetimeMs
      ) {
        const manifest = this.activeManifest()!;
        for (const record of manifest.records) {
          deleted += Number(
            this.db
              .prepare(
                'DELETE FROM notification_records WHERE revision=? AND id=?',
              )
              .run(record.revision ?? manifest.revision, record.id).changes,
          );
        }
        // Retain the bounded signed control proof and revision fence, not notification bodies.
      }
      const control = this.db
        .prepare('SELECT * FROM notification_publication WHERE id=1')
        .get();
      if (
        control?.open &&
        Number(control.started_at) <=
          this.now() - notificationLimits.stagingLifetimeMs
      ) {
        deleted += this.deleteUnreferenced();
        this.db
          .prepare('UPDATE notification_publication SET open=0 WHERE id=1')
          .run();
      }
      return { deleted };
    });
  }

  readSnapshot(browserId: string) {
    this.requireRecipient(browserId);
    const row = this.db
      .prepare('SELECT * FROM notification_snapshot WHERE id=1')
      .get();
    return {
      snapshot: row
        ? { jws: String(row.jws), acceptedAt: Number(row.accepted_at) }
        : null,
      revision: this.snapshotRevision(),
      serverNow: this.now(),
    };
  }

  readRecord(browserId: string, id: string) {
    this.requireRecipient(browserId);
    const snapshot = this.db
      .prepare('SELECT accepted_at FROM notification_snapshot WHERE id=1')
      .get();
    requireValue(
      !snapshot ||
        Number(snapshot.accepted_at) >
          this.now() - notificationLimits.snapshotLifetimeMs,
      410,
      'Notification snapshot expired',
    );
    const manifest = this.activeManifest();
    const reference = manifest?.records.find((record) => record.id === id);
    requireValue(reference, 404, 'Current encrypted record not found');
    const row = this.db
      .prepare('SELECT jws FROM notification_records WHERE revision=? AND id=?')
      .get(reference.revision ?? manifest!.revision, id);
    requireValue(row, 404, 'Current encrypted record not found');
    return { jws: String(row.jws) };
  }

  close() {
    this.db.close();
  }
}
