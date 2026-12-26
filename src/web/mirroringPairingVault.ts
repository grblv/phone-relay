import type {
  PairedBrowser,
  PendingBrowser,
  PendingPairing,
} from './mirroringPairing.js';
import { acceptsReplay, browserName, sameKey } from './mirroringPairing.js';

export type BrowserPairingProfile =
  | PendingBrowser
  | PendingPairing
  | PairedBrowser;
export type ForgetResult = { deleted: boolean; notified: boolean };
export type VaultChange = {
  owner: string;
  type: 'changed' | 'forgotten' | 'revoked' | 'unavailable';
  /** The `source` a same-tab save passed; other tabs' changes never carry one. */
  source?: object;
};
export class CoordinationError extends Error {}
type StoredProfile = {
  generation: number;
  profile: BrowserPairingProfile | null;
};

const identifier = (value: unknown) =>
  typeof value === 'string' && /^[\w-]{1,100}$/.test(value);
const commitment = (value: unknown) =>
  typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);
const integer = (value: unknown) =>
  Number.isSafeInteger(value) && Number(value) >= 0;
function key(value: unknown): boolean {
  if (!value || typeof value !== 'object') return false;
  const item = value as Record<string, unknown>;
  return (
    item.kty === 'EC' &&
    item.crv === 'P-256' &&
    identifier(item.kid) &&
    typeof item.x === 'string' &&
    /^[\w-]{43}$/.test(item.x) &&
    typeof item.y === 'string' &&
    /^[\w-]{43}$/.test(item.y) &&
    Object.keys(item).every((field) =>
      ['kty', 'crv', 'kid', 'x', 'y'].includes(field),
    )
  );
}
function validProfile(profile: BrowserPairingProfile, owner: string) {
  if (
    !profile ||
    Array.isArray(profile) ||
    profile.owner !== owner ||
    profile.origin !== location.origin ||
    !identifier(profile.browserId) ||
    !key(profile.publicKey) ||
    profile.publicKey.kid !== profile.browserId ||
    !(profile.privateKey instanceof CryptoKey) ||
    profile.privateKey.type !== 'private' ||
    profile.privateKey.extractable ||
    profile.privateKey.algorithm.name !== 'ECDH' ||
    !('namedCurve' in profile.privateKey.algorithm) ||
    profile.privateKey.algorithm.namedCurve !== 'P-256' ||
    !profile.privateKey.usages.includes('deriveBits')
  )
    return false;
  const base = ['owner', 'origin', 'browserId', 'privateKey', 'publicKey'];
  if ('phoneKey' in profile) {
    const replay = profile.notificationReplay;
    return (
      identifier(profile.installation) &&
      key(profile.phoneKey) &&
      (profile.approvalEpoch === undefined || integer(profile.approvalEpoch)) &&
      (profile.name === undefined ||
        browserName(profile.name) === profile.name) &&
      (replay === undefined ||
        (integer(replay.revision) &&
          replay.revision > 0 &&
          integer(replay.acceptedAt) &&
          replay.acceptedAt > 0 &&
          commitment(replay.hash) &&
          Object.keys(replay).every((field) =>
            ['revision', 'acceptedAt', 'hash'].includes(field),
          ))) &&
      Object.keys(profile).every((field) =>
        [
          ...base,
          'installation',
          'phoneKey',
          'name',
          'approvalEpoch',
          'notificationReplay',
        ].includes(field),
      )
    );
  }
  const fields = [
    ...base,
    'createdAt',
    'secret',
    'commitment',
    'confirmationToken',
    'confirmationCommitment',
  ];
  if (
    !integer(profile.createdAt) ||
    typeof profile.secret !== 'string' ||
    !/^[\w-]{43}$/.test(profile.secret) ||
    typeof profile.confirmationToken !== 'string' ||
    !/^[\w-]{43}$/.test(profile.confirmationToken) ||
    !commitment(profile.commitment) ||
    !commitment(profile.confirmationCommitment)
  )
    return false;
  if ('request' in profile) {
    const request = profile.request;
    fields.push('request', 'localExpiresAt', 'confirmationStarted');
    if (
      request?.protocol !== 'phone-relay-pairing/1' ||
      request.owner !== owner ||
      request.origin !== profile.origin ||
      request.browserId !== profile.browserId ||
      !sameKey(request.publicKey, profile.publicKey) ||
      request.commitment !== profile.commitment ||
      request.confirmationCommitment !== profile.confirmationCommitment ||
      !identifier(request.installation) ||
      !identifier(request.requestId) ||
      !integer(request.expiresAt) ||
      !integer(profile.localExpiresAt) ||
      Object.keys(request).some(
        (field) =>
          ![
            'protocol',
            'owner',
            'origin',
            'installation',
            'requestId',
            'browserId',
            'publicKey',
            'commitment',
            'confirmationCommitment',
            'expiresAt',
          ].includes(field),
      ) ||
      (profile.confirmationStarted !== undefined &&
        typeof profile.confirmationStarted !== 'boolean')
    )
      return false;
  }
  return Object.keys(profile).every((field) => fields.includes(field));
}
function stored(
  value: StoredProfile | undefined,
  owner: string,
  destructionOnly = false,
): StoredProfile {
  const row = value ?? { generation: 0, profile: null };
  if (
    !integer(row.generation) ||
    (!destructionOnly &&
      row.profile !== null &&
      !validProfile(row.profile, owner))
  )
    throw new CoordinationError(
      'Stored pairing is corrupt or belongs to another context. Forget it explicitly; no keys were replaced.',
    );
  return row;
}

function mergeProfile(
  previous: BrowserPairingProfile | null,
  proposed: BrowserPairingProfile,
): BrowserPairingProfile | null {
  if (!previous) return proposed;
  if (
    previous.browserId !== proposed.browserId ||
    !sameKey(previous.publicKey, proposed.publicKey)
  )
    return null;
  if ('phoneKey' in previous) {
    if (
      !('phoneKey' in proposed) ||
      previous.installation !== proposed.installation ||
      !sameKey(previous.phoneKey, proposed.phoneKey) ||
      previous.approvalEpoch !== proposed.approvalEpoch
    )
      return null;
    const before = previous.notificationReplay;
    const next = proposed.notificationReplay;
    if (before && next && !acceptsReplay(before, next)) return null;
    const name = previous.name ?? proposed.name;
    return {
      ...proposed,
      ...(name === undefined ? {} : { name }),
      privateKey: previous.privateKey,
      notificationReplay: next ?? before,
    };
  }
  if ('request' in previous) {
    if ('phoneKey' in proposed)
      return previous.request.installation === proposed.installation
        ? proposed
        : null;
    if (
      !('request' in proposed) ||
      JSON.stringify(previous.request) !== JSON.stringify(proposed.request)
    )
      return null;
    return {
      ...proposed,
      confirmationStarted:
        previous.confirmationStarted || proposed.confirmationStarted,
    };
  }
  return proposed;
}

// Owner-scoped origin storage; all writes are fenced against concurrent forget.
// Only non-extractable keys, pairing metadata and short-lived pending QR state.
// No decrypted notification content belongs in this database.
export class BrowserPairingVault {
  private readonly database: Promise<IDBDatabase>;
  private channel?: BroadcastChannel;
  private readonly changes = new Set<(change: VaultChange) => void>();
  private unavailable = false;

  constructor() {
    this.database = new Promise((resolve, reject) => {
      let blocked = false;
      const request = indexedDB.open('phone-relay-pairing', 2);
      request.onupgradeneeded = () => {
        if (!request.result.objectStoreNames.contains('profiles'))
          request.result.createObjectStore('profiles');
      };
      request.onsuccess = () => {
        if (blocked) {
          request.result.close();
          return;
        }
        request.result.onversionchange = () => {
          request.result.close();
          this.fail();
        };
        request.result.onclose = () => this.fail();
        resolve(request.result);
      };
      request.onerror = () =>
        reject(
          new CoordinationError(
            'Browser key storage is unavailable. Use a supported browser and pair again.',
          ),
        );
      request.onblocked = () => {
        blocked = true;
        reject(
          new CoordinationError(
            'Close other Phone Relay tabs before upgrading browser key storage.',
          ),
        );
      };
    });
    void this.database.catch(() => {});
    try {
      this.channel = new BroadcastChannel('phone-relay-pairing');
      this.channel.onmessage = (event) => {
        if (
          ['changed', 'forgotten', 'revoked'].includes(event.data?.type) &&
          typeof event.data.owner === 'string'
        )
          this.emit(event.data);
      };
      this.channel.onmessageerror = () => this.fail();
    } catch {
      this.unavailable = true;
    }
  }

  private fail() {
    this.unavailable = true;
    this.emit({ owner: '*', type: 'unavailable' });
  }
  private emit(change: VaultChange) {
    for (const listener of this.changes) {
      try {
        listener(change);
      } catch {
        this.unavailable = true;
      }
    }
  }
  private notify(
    owner: string,
    type: 'changed' | 'forgotten' | 'revoked',
    source?: object,
  ): boolean {
    try {
      this.emit({ owner, type, ...(source ? { source } : {}) });
      if (this.unavailable || !this.channel) return false;
      this.channel.postMessage({ owner, type });
      return true;
    } catch {
      this.fail();
      return false;
    }
  }
  /** Tells every tab of this browser that the receiver no longer lists it, as a waiting tab doesn't ask. */
  announceRevocation(owner: string, source: object) {
    this.notify(owner, 'revoked', source);
  }
  onChange(listener: (change: VaultChange) => void) {
    this.changes.add(listener);
    return () => {
      this.changes.delete(listener);
    };
  }

  async load(owner: string, destructionOnly = false): Promise<StoredProfile> {
    if (!destructionOnly && this.unavailable)
      throw new CoordinationError(
        'Cross-tab coordination is unavailable. Close/reload Phone Relay tabs.',
      );
    const database = await this.database;
    return new Promise((resolve, reject) => {
      const transaction = database.transaction('profiles', 'readonly');
      const request = transaction.objectStore('profiles').get(owner);
      transaction.oncomplete = () => {
        try {
          resolve(stored(request.result, owner, destructionOnly));
        } catch (error) {
          reject(error);
        }
      };
      transaction.onerror = () =>
        reject(new Error('Could not read browser pairing.'));
    });
  }

  async save(
    owner: string,
    generation: number,
    profile: BrowserPairingProfile,
    current: () => boolean = () => true,
    source?: object,
  ): Promise<boolean> {
    if (!validProfile(profile, owner))
      throw new Error('Owner-bound non-extractable browser key required.');
    if (this.unavailable)
      throw new CoordinationError(
        'Cross-tab coordination is unavailable. Close/reload Phone Relay tabs.',
      );
    const database = await this.database;
    return new Promise((resolve, reject) => {
      let saved = false;
      let changed = false;
      const transaction = database.transaction('profiles', 'readwrite');
      const store = transaction.objectStore('profiles');
      const request = store.get(owner);
      request.onsuccess = () => {
        try {
          const row = stored(request.result, owner);
          if (this.unavailable) {
            transaction.abort();
            return;
          }
          if (!current() || row.generation !== generation) return;
          const merged = mergeProfile(row.profile, profile);
          if (!merged) return;
          changed = JSON.stringify(row.profile) !== JSON.stringify(merged);
          if (changed) store.put({ generation, profile: merged }, owner);
        } catch {
          transaction.abort();
          return;
        }
        saved = true;
      };
      transaction.oncomplete = () => {
        if (changed && !this.notify(owner, 'changed', source))
          reject(
            new CoordinationError(
              'Pairing update committed, but cross-tab notification failed. Mirroring is blocked.',
            ),
          );
        else resolve(saved);
      };
      transaction.onerror = () =>
        reject(
          new Error('Could not persist browser keys. Pairing is not complete.'),
        );
      transaction.onabort = () =>
        reject(new Error('Browser key storage was interrupted. Pair again.'));
    });
  }

  async forget(
    owner: string,
    generation: number,
    current: () => boolean = () => true,
    expectedPending?: PendingPairing | PendingBrowser,
  ): Promise<ForgetResult> {
    const database = await this.database;
    const deleted = await new Promise<boolean>((resolve, reject) => {
      let deleted = false;
      const transaction = database.transaction('profiles', 'readwrite');
      const store = transaction.objectStore('profiles');
      const request = store.get(owner);
      request.onsuccess = () => {
        try {
          const row = stored(request.result, owner, true);
          if (
            !current() ||
            row.generation !== generation ||
            (expectedPending &&
              (!row.profile ||
                'phoneKey' in row.profile ||
                row.profile.browserId !== expectedPending.browserId ||
                ('request' in row.profile && row.profile.confirmationStarted)))
          )
            return;
          if (!Number.isSafeInteger(generation + 1))
            throw new Error('Pairing generation exhausted');
          store.put({ generation: generation + 1, profile: null }, owner);
          deleted = true;
        } catch {
          transaction.abort();
        }
      };
      transaction.oncomplete = () => resolve(deleted);
      transaction.onerror = () =>
        reject(
          new Error(
            'Could not forget browser keys. Keep this browser closed until storage is cleared.',
          ),
        );
      transaction.onabort = () =>
        reject(
          new Error(
            'Could not forget browser keys. Storage deletion was not committed.',
          ),
        );
    });
    if (!deleted) return { deleted: false, notified: false };
    return { deleted: true, notified: this.notify(owner, 'forgotten') };
  }

  async close() {
    try {
      (await this.database).close();
    } finally {
      this.channel?.close();
      this.changes.clear();
    }
  }
}
