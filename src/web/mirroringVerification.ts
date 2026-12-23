import { compactVerify, compactDecrypt, importJWK } from 'jose';
import {
  protocol,
  notificationLimits,
  type NotificationContent,
  type NotificationManifest,
  type NotificationRecord,
  type NotificationDetails,
  type SnapshotResponse,
} from '../tailnet/contracts.js';
import {
  acceptsReplay,
  bindingCommitment,
  sameKey,
  type PairedBrowser,
} from './mirroringPairing.js';
import type { NotificationView } from './mirroringViews.js';

/** The latest instant a JavaScript Date can represent; later times cannot be displayed. */
const latestDateMs = 8_640_000_000_000_000;

/** A receiver-reported time the dashboard can use and display. */
export function isServerTime(value: number) {
  return Number.isSafeInteger(value) && value > 0 && value <= latestDateMs;
}

/** When a notification snapshot synced at `acceptedAt` expires, in receiver time. */
export const expiresAt = (acceptedAt: number) =>
  acceptedAt + notificationLimits.snapshotLifetimeMs;

/** Uncached records fetched, verified and decrypted at once. */
const recordConcurrency = 8;

export type VerifiedRecords = {
  profile: Pick<
    PairedBrowser,
    | 'owner'
    | 'origin'
    | 'installation'
    | 'browserId'
    | 'publicKey'
    | 'phoneKey'
    | 'approvalEpoch'
  >;
  records: ReadonlyMap<string, { hash: string; content: NotificationContent }>;
};

function check(value: unknown): asserts value {
  if (!value) throw new Error('Notification verification failed.');
}

/** Crypto/format verification only, for the snapshot reader, which supplies durable guards and owns persistence and the view. */
export async function verifySnapshot(
  profile: PairedBrowser,
  response: SnapshotResponse,
  request: <T>(path: string) => Promise<T>,
  current: () => Promise<void>,
  estimatedServerNow = response.serverNow,
  previousRecords?: VerifiedRecords,
): Promise<{
  view: NotificationView;
  replay?: PairedBrowser['notificationReplay'];
  verifiedRecords?: VerifiedRecords;
  /** This browser's key for text to the phone. */
  textKey?: string;
}> {
  async function signed<T>(jws: string): Promise<T> {
    check(
      typeof jws === 'string' && jws.length <= notificationLimits.requestBytes,
    );
    await current();
    const key = await importJWK(profile.phoneKey, 'ES256');
    await current();
    const verified = await compactVerify(jws, key, { algorithms: ['ES256'] });
    await current();
    check(verified.protectedHeader.typ === protocol);
    return JSON.parse(new TextDecoder().decode(verified.payload)) as T;
  }
  function context(
    value:
      | NotificationManifest
      | NotificationRecord
      | NotificationContent
      | NotificationDetails,
    manifest?: NotificationManifest,
  ) {
    check(
      value.protocol === protocol &&
        value.owner === profile.owner &&
        value.origin === profile.origin &&
        value.installation === profile.installation &&
        Number.isSafeInteger(value.revision) &&
        value.revision > 0 &&
        Number.isSafeInteger(value.epoch) &&
        value.epoch >= 0,
    );
    if (manifest)
      check(
        value.revision === manifest.revision && value.epoch === manifest.epoch,
      );
  }
  async function decrypt(envelopes: NotificationRecord['envelopes']) {
    check(Array.isArray(envelopes));
    const own = envelopes.filter(
      (entry) => entry.browserId === profile.browserId,
    );
    check(own.length === 1);
    await current();
    const decrypted = await compactDecrypt(own[0]!.jwe, profile.privateKey, {
      keyManagementAlgorithms: ['ECDH-ES+A128KW'],
      contentEncryptionAlgorithms: ['A128GCM'],
    });
    await current();
    check(
      decrypted.protectedHeader.kid === profile.browserId &&
        !decrypted.protectedHeader.zip &&
        !decrypted.protectedHeader.crit &&
        decrypted.plaintext.length <= 200_000,
    );
    return JSON.parse(
      new TextDecoder('utf-8', { fatal: true }).decode(decrypted.plaintext),
    );
  }
  await current();
  check(isServerTime(response.serverNow));
  if (!response.snapshot) {
    check(!profile.notificationReplay && response.revision === 0);
    return { view: { status: 'pending', records: [] } };
  }
  const { jws, acceptedAt } = response.snapshot;
  const manifest = await signed<NotificationManifest>(jws);
  context(manifest);
  check(
    manifest.type === 'notification-snapshot' &&
      ['synced', 'stopped', 'setup-required'].includes(manifest.state) &&
      Array.isArray(manifest.records) &&
      manifest.records.length <= notificationLimits.records &&
      (manifest.state === 'synced' || manifest.records.length === 0) &&
      manifest.revision === response.revision &&
      isServerTime(acceptedAt) &&
      acceptedAt <= response.serverNow,
  );
  await current();
  // A new recipient waits for its generation without accepting old content or freshness.
  if (manifest.epoch < (profile.approvalEpoch ?? 0)) {
    check(!profile.notificationReplay);
    return { view: { status: 'pending', records: [] } };
  }
  const hash = await bindingCommitment(jws);
  await current();
  const previous = profile.notificationReplay;
  const replay = { revision: manifest.revision, hash, acceptedAt };
  if (previous) check(acceptsReplay(previous, replay));
  if (
    manifest.state === 'synced' &&
    estimatedServerNow >= expiresAt(acceptedAt)
  )
    return { replay, view: { status: 'expired', records: [], acceptedAt } };
  const records: NotificationContent[] = [];
  const reusable = new Map<
    string,
    { hash: string; content: NotificationContent }
  >();
  const previousProfile = previousRecords?.profile;
  const cachedRecords =
    previousProfile &&
    previousProfile.owner === profile.owner &&
    previousProfile.origin === profile.origin &&
    previousProfile.installation === profile.installation &&
    previousProfile.browserId === profile.browserId &&
    previousProfile.approvalEpoch === profile.approvalEpoch &&
    sameKey(previousProfile.publicKey, profile.publicKey) &&
    sameKey(previousProfile.phoneKey, profile.phoneKey)
      ? previousRecords.records
      : undefined;
  let omitted = 0;
  let textKey: string | undefined;
  let canMute = false;
  if (manifest.details !== undefined) {
    const details = (await decrypt(manifest.details)) as NotificationDetails;
    context(details, manifest);
    check(
      details.type === 'notification-details' &&
        Number.isSafeInteger(details.omitted) &&
        details.omitted >= 0 &&
        (details.textKey === undefined ||
          (typeof details.textKey === 'string' &&
            /^[\w-]{43}$/.test(details.textKey))) &&
        (details.mutes === undefined || typeof details.mutes === 'boolean'),
    );
    omitted = details.omitted;
    textKey = details.textKey;
    canMute = details.mutes ?? false;
  }
  // Every reference is validated before any record is fetched.
  const identities = new Set<string>();
  const references = manifest.records.map((reference) => {
    check(
      typeof reference.id === 'string' &&
        /^[\w-]{1,100}$/.test(reference.id) &&
        !identities.has(reference.id) &&
        typeof reference.hash === 'string' &&
        /^[a-f0-9]{64}$/.test(reference.hash),
    );
    const { revision = manifest.revision } = reference;
    const recordContext = { ...manifest, revision };
    check(
      Number.isSafeInteger(recordContext.revision) &&
        recordContext.revision > 0 &&
        recordContext.revision <= manifest.revision,
    );
    identities.add(reference.id);
    return { reference, recordContext };
  });
  async function verifyRecord({
    reference,
    recordContext,
  }: (typeof references)[number]) {
    await current();
    const cached = cachedRecords?.get(reference.id);
    if (
      cached?.hash === reference.hash &&
      cached.content.revision === recordContext.revision &&
      cached.content.epoch === manifest.epoch
    )
      return cached;
    const encrypted = await request<{ jws: string }>(
      `/records/${reference.id}?browserId=${encodeURIComponent(profile.browserId)}`,
    );
    await current();
    const recordHash = await bindingCommitment(encrypted.jws);
    await current();
    check(recordHash === reference.hash);
    const record = await signed<NotificationRecord>(encrypted.jws);
    context(record, recordContext);
    check(
      record.type === 'notification-record' &&
        record.id === reference.id &&
        Array.isArray(record.envelopes),
    );
    const content = (await decrypt(record.envelopes)) as NotificationContent;
    context(content, recordContext);
    const text = [
      content.appName,
      content.title,
      content.body,
      content.expandedText ?? '',
      content.expandedTitle ?? '',
      content.summaryText ?? '',
      content.sender ?? '',
      content.conversation ?? '',
    ];
    check(
      content.lines === undefined ||
        (Array.isArray(content.lines) &&
          content.lines.length <= notificationLimits.text),
    );
    text.push(...(content.lines ?? []));
    const identity = (value: unknown) =>
      typeof value === 'string' && /^[\w-]{1,100}$/.test(value);
    check(
      (content.appId === undefined ||
        content.appId === '' ||
        identity(content.appId)) &&
        (content.groupId === undefined ||
          content.groupId === null ||
          identity(content.groupId)) &&
        (content.groupSummary === undefined ||
          typeof content.groupSummary === 'boolean') &&
        (!content.groupSummary ||
          (identity(content.appId) && identity(content.groupId))),
    );
    check(content.appIcon === undefined || appIcon(content.appIcon));
    check(
      content.redacted === undefined || typeof content.redacted === 'boolean',
    );
    check(
      content.pushedText === undefined ||
        typeof content.pushedText === 'boolean',
    );
    // A pushed text for another browser says so and nothing else.
    check(
      content.otherBrowser === undefined ||
        (content.otherBrowser === true &&
          content.pushedText === true &&
          content.appIcon === undefined &&
          text.every((part) => part === '')),
    );
    check(
      content.id === reference.id &&
        text.every((text) => typeof text === 'string') &&
        text.reduce((sum, text) => sum + Array.from(text).length, 0) <=
          notificationLimits.text &&
        Number.isSafeInteger(content.notificationTime) &&
        content.notificationTime >= 0 &&
        content.notificationTime <= 8_640_000_000_000_000 &&
        typeof content.truncated === 'boolean',
    );
    return { hash: reference.hash, content };
  }
  // Bounded concurrency hides per-record latency on a cold cache. The first failure
  // stops workers from starting more records; results keep manifest order.
  const verified = new Array<{ hash: string; content: NotificationContent }>(
    references.length,
  );
  let next = 0;
  let failure: { error: unknown } | undefined;
  const worker = async () => {
    while (!failure && next < references.length) {
      const index = next++;
      try {
        verified[index] = await verifyRecord(references[index]!);
      } catch (error) {
        failure ??= { error };
      }
    }
  };
  await Promise.all(
    Array.from(
      { length: Math.min(recordConcurrency, references.length) },
      worker,
    ),
  );
  if (failure) throw failure.error;
  for (const [index, { reference }] of references.entries()) {
    const entry = verified[index]!;
    records.push(entry.content);
    reusable.set(reference.id, entry);
  }
  await current();
  return {
    replay,
    textKey,
    verifiedRecords: {
      profile: {
        owner: profile.owner,
        origin: profile.origin,
        installation: profile.installation,
        browserId: profile.browserId,
        publicKey: { ...profile.publicKey },
        phoneKey: { ...profile.phoneKey },
        approvalEpoch: profile.approvalEpoch,
      },
      records: reusable,
    },
    view: {
      status: manifest.state,
      records,
      acceptedAt: manifest.state === 'synced' ? acceptedAt : undefined,
      omitted,
      canMute,
    },
  };
}

const pngSignature = [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a];

/**
 * A base64 PNG within the byte cap whose header declares at most 96 × 96 pixels.
 * Any other type, SVG and WebP included, is refused.
 */
function appIcon(value: unknown): boolean {
  if (
    typeof value !== 'string' ||
    value.length > Math.ceil(notificationLimits.appIconBytes / 3) * 4 ||
    !/^(?:[A-Za-z0-9+/]{4})+(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(
      value,
    )
  )
    return false;
  const bytes = Uint8Array.from(atob(value), (char) => char.charCodeAt(0));
  if (
    bytes.length < 33 ||
    bytes.length > notificationLimits.appIconBytes ||
    pngSignature.some((byte, index) => bytes[index] !== byte)
  )
    return false;
  const header = new DataView(bytes.buffer);
  const size = [header.getUint32(16), header.getUint32(20)];
  return (
    header.getUint32(8) === 13 &&
    String.fromCharCode(...bytes.subarray(12, 16)) === 'IHDR' &&
    size.every(
      (pixels) => pixels >= 1 && pixels <= notificationLimits.appIconPixels,
    )
  );
}
