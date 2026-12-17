// Pure browser cryptography for the pairing slice. No notification data or UI globals.
import {
  compactVerify,
  decodeJwt,
  exportJWK,
  generateKeyPair,
  generalDecrypt,
  importJWK,
} from 'jose';
import {
  pairingLifetimeMs,
  protocol,
  type Approval,
  type ApprovalProof,
  type BrowserCode,
  type PairingRequest,
  type PairingResult,
  type PublicKey,
} from '../tailnet/contracts.js';

export type PendingBrowser = {
  createdAt: number;
  owner: string;
  origin: string;
  browserId: string;
  privateKey: CryptoKey;
  publicKey: PublicKey;
  secret: string;
  commitment: string;
  confirmationToken: string;
  confirmationCommitment: string;
};
export type PendingPairing = PendingBrowser & {
  request: PairingRequest;
  localExpiresAt: number;
  confirmationStarted?: boolean;
};
type NotificationReplay = {
  revision: number;
  hash: string;
  acceptedAt: number;
};

// A receiver clock step can lower the time on a new revision, never on a replay.
export function acceptsReplay(
  previous: NotificationReplay,
  next: NotificationReplay,
) {
  return (
    next.revision > previous.revision ||
    (next.revision === previous.revision &&
      next.hash === previous.hash &&
      next.acceptedAt === previous.acceptedAt)
  );
}

export type PairedBrowser = {
  owner: string;
  origin: string;
  browserId: string;
  installation: string;
  privateKey: CryptoKey;
  publicKey: PublicKey;
  phoneKey: PublicKey;
  /** The name the phone gave this browser at approval; absent for browsers paired before names. */
  name?: string;
  approvalEpoch?: number;
  notificationReplay?: NotificationReplay;
};

function check(condition: unknown): asserts condition {
  if (!condition)
    throw new Error('Phone approval did not match this browser. Pair again.');
}

/** A browser name as the phone and this browser accept it: trimmed, 1 to 40 characters, no control or format characters. */
export function browserName(value: unknown): string | undefined {
  if (typeof value !== 'string') return undefined;
  const name = value.trim();
  const length = [...name].length;
  return length >= 1 && length <= 40 && !/[\p{Cc}\p{Cf}]/u.test(name)
    ? name
    : undefined;
}

type BrowserSignals = {
  userAgentData?: { brands?: { brand: string }[]; platform?: string };
  userAgent: string;
};

const brandNames: [string, string][] = [
  ['Microsoft Edge', 'Edge'],
  ['Opera', 'Opera'],
  ['Brave', 'Brave'],
  ['Google Chrome', 'Chrome'],
  ['Chromium', 'Chromium'],
];
const agentBrowsers: [RegExp, string][] = [
  [/\bEdg\//, 'Edge'],
  [/\bOPR\//, 'Opera'],
  [/\bFirefox\//, 'Firefox'],
  [/\bChrome\//, 'Chrome'],
  [/\bVersion\/[\d.]+.*\bSafari\//, 'Safari'],
];
const agentSystems: [RegExp, string][] = [
  [/Windows/, 'Windows'],
  [/Android/, 'Android'],
  [/iPhone|iPad/, 'iOS'],
  [/Mac OS X/, 'macOS'],
  [/CrOS/, 'ChromeOS'],
  [/Linux/, 'Linux'],
];

/** The name this browser suggests for itself in the pairing QR, such as "Chrome on Linux". */
export function browserDescription(
  signals: BrowserSignals = globalThis.navigator as unknown as BrowserSignals,
): string {
  const agent = signals?.userAgent ?? '';
  const brands = signals?.userAgentData?.brands?.map((entry) => entry.brand);
  const browser = brands?.length
    ? brandNames.find(([brand]) => brands.includes(brand))?.[1]
    : agentBrowsers.find(([pattern]) => pattern.test(agent))?.[1];
  if (!browser) return 'Browser';
  const platform = signals.userAgentData?.platform;
  const system =
    platform === 'Chrome OS'
      ? 'ChromeOS'
      : platform || agentSystems.find(([pattern]) => pattern.test(agent))?.[1];
  return system ? `${browser} on ${system}` : browser;
}

export async function bindingCommitment(secret: string): Promise<string> {
  const hash = await crypto.subtle.digest(
    'SHA-256',
    new TextEncoder().encode(secret),
  );
  return Array.from(new Uint8Array(hash), (byte) =>
    byte.toString(16).padStart(2, '0'),
  ).join('');
}

export async function newBrowserIdentity(
  owner: string,
  origin: string,
  current: () => void | Promise<void> = () => {},
): Promise<PendingBrowser> {
  await current();
  const keys = await generateKeyPair('ECDH-ES+A128KW', {
    crv: 'P-256',
    extractable: false,
  });
  await current();
  const browserId = crypto.randomUUID();
  const exported = await exportJWK(keys.publicKey);
  await current();
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  const secret = btoa(String.fromCharCode(...bytes))
    .replaceAll('+', '-')
    .replaceAll('/', '_')
    .replaceAll('=', '');
  const confirmationToken = btoa(
    String.fromCharCode(...crypto.getRandomValues(new Uint8Array(32))),
  )
    .replaceAll('+', '-')
    .replaceAll('/', '_')
    .replaceAll('=', '');
  const createdAt = Date.now();
  const commitment = await bindingCommitment(secret);
  await current();
  const confirmationCommitment = await bindingCommitment(confirmationToken);
  await current();
  return {
    createdAt,
    owner,
    origin,
    browserId,
    privateKey: keys.privateKey,
    publicKey: {
      kty: 'EC',
      crv: 'P-256',
      x: exported.x!,
      y: exported.y!,
      kid: browserId,
    },
    secret,
    commitment,
    confirmationToken,
    confirmationCommitment,
  };
}

export function sameKey(left: PublicKey, right: PublicKey) {
  return (
    left?.kty === 'EC' &&
    right?.kty === 'EC' &&
    left.crv === 'P-256' &&
    right.crv === 'P-256' &&
    left.kid === right.kid &&
    left.x === right.x &&
    left.y === right.y
  );
}

export function browserPairingCode(
  browser: PendingBrowser,
  response: PairingResult,
  description = browserDescription(),
): { profile: PendingPairing; code: BrowserCode } {
  check(
    response.protocol === protocol &&
      response.owner === browser.owner &&
      response.origin === browser.origin &&
      response.browserId === browser.browserId &&
      sameKey(response.publicKey, browser.publicKey) &&
      response.commitment === browser.commitment &&
      response.confirmationCommitment === browser.confirmationCommitment &&
      response.status === 'pending' &&
      typeof response.installation === 'string' &&
      typeof response.requestId === 'string' &&
      response.expiresAt > response.serverNow &&
      response.expiresAt - response.serverNow <= pairingLifetimeMs,
  );
  const {
    protocol: version,
    origin,
    owner,
    installation,
    requestId,
    browserId,
    publicKey,
    commitment,
    confirmationCommitment,
    expiresAt,
  } = response;
  const request: PairingRequest = {
    protocol: version,
    origin,
    owner,
    installation,
    requestId,
    browserId,
    publicKey,
    commitment,
    confirmationCommitment,
    expiresAt,
  };
  return {
    profile: {
      ...browser,
      request,
      localExpiresAt: Date.now() + response.expiresAt - response.serverNow,
    },
    code: {
      ...request,
      type: 'pair-browser',
      secret: browser.secret,
      description,
    },
  };
}

async function verifyPhoneApproval(
  profile: PendingPairing,
  result: PairingResult,
  current: () => void | Promise<void>,
): Promise<PairedBrowser> {
  await current();
  const request = profile.request;
  check(
    ['approved', 'paired'].includes(result.status) &&
      typeof result.approvalJws === 'string' &&
      result.protocol === protocol &&
      result.owner === profile.owner &&
      result.origin === profile.origin &&
      result.requestId === request.requestId &&
      result.installation === request.installation &&
      result.browserId === profile.browserId &&
      sameKey(result.publicKey, profile.publicKey) &&
      result.commitment === profile.commitment &&
      result.confirmationCommitment === profile.confirmationCommitment &&
      result.expiresAt === request.expiresAt,
  );
  // Unverified data is used ONLY to find the encrypted proof. No trust is granted yet.
  const untrusted = decodeJwt(result.approvalJws);
  check(typeof untrusted.proof === 'string');
  const decrypted = await generalDecrypt(
    JSON.parse(untrusted.proof),
    profile.privateKey,
    {
      keyManagementAlgorithms: ['ECDH-ES+A128KW'],
      contentEncryptionAlgorithms: ['A128GCM'],
    },
  );
  await current();
  const proof = JSON.parse(
    new TextDecoder().decode(decrypted.plaintext),
  ) as ApprovalProof;
  check(
    proof.protocol === protocol &&
      proof.origin === profile.origin &&
      proof.owner === profile.owner &&
      proof.installation === request.installation &&
      proof.requestId === request.requestId &&
      proof.browserId === profile.browserId &&
      proof.secret === profile.secret &&
      proof.phoneKey?.kty === 'EC' &&
      proof.phoneKey.crv === 'P-256' &&
      !('d' in proof.phoneKey),
  );
  const commitment = await bindingCommitment(proof.secret);
  await current();
  check(commitment === profile.commitment);
  const key = await importJWK(proof.phoneKey, 'ES256');
  await current();
  const verified = await compactVerify(result.approvalJws, key, {
    algorithms: ['ES256'],
  });
  await current();
  const approval = JSON.parse(
    new TextDecoder().decode(verified.payload),
  ) as Approval;
  check(
    verified.protectedHeader.typ === protocol &&
      approval.protocol === protocol &&
      approval.type === 'approve-browser' &&
      approval.owner === profile.owner &&
      approval.origin === profile.origin &&
      approval.installation === request.installation &&
      approval.requestId === request.requestId &&
      approval.browserId === profile.browserId &&
      approval.commitment === profile.commitment &&
      approval.confirmationCommitment === profile.confirmationCommitment &&
      approval.expiresAt === request.expiresAt &&
      sameKey(approval.publicKey, profile.publicKey) &&
      Number.isSafeInteger(approval.sequence) &&
      approval.sequence > 0 &&
      Number.isSafeInteger(approval.epoch) &&
      approval.epoch > 0,
  );
  const name = browserName(proof.name);
  // Deliberately omit the short-lived QR secret and encrypted proof from the paired profile.
  return {
    ...(name === undefined ? {} : { name }),
    owner: profile.owner,
    origin: profile.origin,
    browserId: profile.browserId,
    installation: request.installation,
    privateKey: profile.privateKey,
    publicKey: profile.publicKey,
    phoneKey: proof.phoneKey,
    approvalEpoch: approval.epoch,
  };
}

// Do not surface library/JSON errors that could contain decrypted proof fragments.
export async function acceptPhoneApproval(
  profile: PendingPairing,
  result: PairingResult,
  current: () => void | Promise<void> = () => {},
): Promise<PairedBrowser> {
  try {
    return await verifyPhoneApproval(profile, result, current);
  } catch {
    throw new Error('Phone approval could not be verified. Pair again.');
  }
}
