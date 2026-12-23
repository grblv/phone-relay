import { compactVerify, decodeProtectedHeader, importJWK } from 'jose';
import {
  protocol,
  notificationLimits,
  dismissalLimits,
  muteLimits,
  textToPhoneLimits,
  type Approval,
  type Enrollment,
  type PhoneIdentity,
  type PublicKey,
  type NotificationRecord,
  type NotificationManifest,
  type NotificationCleanup,
  type BrowserRevocation,
  type PhoneReset,
  type TextCollection,
} from './contracts.js';
import {
  digest,
  identifier,
  object,
  PairingError,
  publicKey,
  requireValue,
} from './validation.js';

type ReceiverContext = { origin: string; owner: string };
type PhoneContext = Pick<PhoneIdentity, 'installation' | 'publicKey'> | null;
type NotificationCommand =
  | NotificationRecord
  | NotificationManifest
  | NotificationCleanup;

// Signature and shape validation only; authorization remains transactional.
// Preserve validation order and original signed bytes, including exact retries.
export async function validateEnrollment(
  data: Record<string, unknown>,
  context: ReceiverContext,
) {
  requireValue(
    typeof data.token === 'string' &&
      /^[\w-]{43}$/.test(data.token) &&
      typeof data.jws === 'string',
    400,
    'Enrollment code and signature required',
  );
  let untrusted: Record<string, unknown>;
  try {
    decodeProtectedHeader(data.jws);
    untrusted = object(
      JSON.parse(
        Buffer.from(data.jws.split('.')[1] ?? '', 'base64url').toString('utf8'),
      ),
    );
  } catch {
    throw new PairingError(400, 'Signed enrollment required');
  }
  // This embedded key proves a self-signature, not operator enrollment authority.
  const key = await publicKey(untrusted.publicKey);
  const command = await verified(data.jws, key);
  requireValue(
    command.protocol === protocol &&
      command.type === 'enroll-phone' &&
      command.origin === context.origin &&
      command.owner === context.owner &&
      command.tokenHash === digest(data.token),
    409,
    'Wrong enrollment context',
  );
  identifier(command.installation);
  return {
    command: { ...command, publicKey: key } as Enrollment,
    token: data.token,
    jws: data.jws,
  };
}

export async function validateApproval(
  data: Record<string, unknown>,
  context: ReceiverContext,
  phone: PhoneContext,
) {
  requireValue(
    phone && typeof data.jws === 'string',
    401,
    'Enrolled phone required',
  );
  const command = await verified(data.jws, phone.publicKey);
  const key = await publicKey(command.publicKey);
  requireValue(
    command.protocol === protocol &&
      command.type === 'approve-browser' &&
      command.origin === context.origin &&
      command.owner === context.owner &&
      command.installation === phone.installation,
    409,
    'Wrong approval context',
  );
  identifier(command.requestId);
  identifier(command.browserId);
  requireValue(
    Number.isSafeInteger(command.sequence) &&
      Number.isSafeInteger(command.epoch) &&
      typeof command.proof === 'string' &&
      command.proof.length <= 16_384,
    400,
    'Bounded encrypted approval required',
  );
  let proof: Record<string, unknown>;
  try {
    proof = object(JSON.parse(command.proof));
  } catch {
    throw new PairingError(400, 'JWE approval required');
  }
  const recipients = proof.recipients;
  requireValue(
    Array.isArray(recipients) &&
      recipients.length === 1 &&
      typeof proof.protected === 'string' &&
      typeof proof.ciphertext === 'string' &&
      proof.ciphertext.length > 0 &&
      typeof proof.iv === 'string' &&
      typeof proof.tag === 'string',
    400,
    'Single-recipient encrypted approval required',
  );
  let header: Record<string, unknown>;
  try {
    header = object(
      JSON.parse(Buffer.from(proof.protected, 'base64url').toString('utf8')),
    );
  } catch {
    throw new PairingError(400, 'JWE header required');
  }
  const merged = {
    ...header,
    ...object(proof.unprotected ?? {}),
    ...object(object(recipients[0]).header ?? {}),
  };
  requireValue(
    merged.alg === 'ECDH-ES+A128KW' &&
      merged.enc === 'A128GCM' &&
      merged.kid === command.browserId &&
      !merged.zip &&
      !merged.crit,
    400,
    'Unsupported approval encryption',
  );
  return { command: { ...command, publicKey: key } as Approval, jws: data.jws };
}

export async function validateRevocation(
  data: Record<string, unknown>,
  context: ReceiverContext,
  phone: PhoneContext,
) {
  requireValue(
    phone && typeof data.jws === 'string',
    401,
    'Enrolled phone required',
  );
  const command = await verified(data.jws, phone.publicKey);
  requireValue(
    command.protocol === protocol &&
      command.type === 'revoke-browser' &&
      command.origin === context.origin &&
      command.owner === context.owner &&
      command.installation === phone.installation,
    409,
    'Wrong revocation context',
  );
  identifier(command.browserId);
  requireValue(
    Object.keys(command).sort().join() ===
      'browserId,epoch,installation,origin,owner,protocol,sequence,type' &&
      Number.isSafeInteger(command.sequence) &&
      Number(command.sequence) > 0 &&
      Number.isSafeInteger(command.epoch) &&
      Number(command.epoch) > 0,
    400,
    'Bounded recipient generation required',
  );
  return { command: command as BrowserRevocation, jws: data.jws };
}

export async function validateCollection(
  data: Record<string, unknown>,
  context: ReceiverContext,
  phone: PhoneContext,
) {
  requireValue(
    phone && typeof data.jws === 'string',
    401,
    'Enrolled phone required',
  );
  const command = await verified(data.jws, phone.publicKey);
  requireValue(
    command.protocol === protocol &&
      command.type === 'collect-texts' &&
      command.origin === context.origin &&
      command.owner === context.owner &&
      command.installation === phone.installation,
    409,
    'Wrong collection context',
  );
  requireValue(
    Object.keys(command).sort().join() ===
      'ids,installation,origin,owner,protocol,type' &&
      Array.isArray(command.ids),
    400,
    'Collected text identities required',
  );
  command.ids.forEach(identifier);
  return command as TextCollection;
}

/** A text only the phone can read; the receiver checks its form, never its content. */
export function validateText(data: Record<string, unknown>) {
  const id = identifier(data.id);
  const browserId = identifier(data.browserId);
  const { jwe } = data;
  requireValue(
    typeof jwe === 'string' && jwe.length <= textToPhoneLimits.jweCharacters,
    400,
    'Bounded encrypted text required',
  );
  let header: ReturnType<typeof decodeProtectedHeader>;
  try {
    header = decodeProtectedHeader(jwe);
  } catch {
    throw new PairingError(400, 'Encrypted text required');
  }
  requireValue(
    /^[\w-]+\.\.[\w-]+\.[\w-]+\.[\w-]+$/.test(jwe) &&
      header.alg === 'dir' &&
      header.enc === 'A256GCM' &&
      header.kid === browserId &&
      !header.zip &&
      !header.crit,
    400,
    'Supported encrypted text required',
  );
  return { id, browserId, jwe };
}

/** A dismissal is sealed like a text; the record and revision it names travel in the clear too. */
export function validateDismissal(data: Record<string, unknown>) {
  const text = validateText(data);
  const { revision } = data;
  requireValue(
    text.jwe.length <= dismissalLimits.jweCharacters &&
      Number.isSafeInteger(revision) &&
      (revision as number) > 0,
    400,
    'Bounded dismissal of one record revision required',
  );
  return {
    ...text,
    record: identifier(data.record),
    revision: revision as number,
  };
}

/** A mute is sealed like a text, and says nothing in the clear about the app it names. */
export function validateMute(data: Record<string, unknown>) {
  const mute = validateText(data);
  requireValue(
    mute.jwe.length <= muteLimits.jweCharacters,
    400,
    'Bounded mute required',
  );
  return mute;
}

export async function validateReset(
  data: Record<string, unknown>,
  context: ReceiverContext,
) {
  requireValue(
    Object.keys(data).join() === 'jws' && typeof data.jws === 'string',
    400,
    'Signed destruction command required',
  );
  let key: PublicKey;
  try {
    const untrusted = object(
      JSON.parse(
        Buffer.from(data.jws.split('.')[1] ?? '', 'base64url').toString('utf8'),
      ),
    );
    key = await publicKey(untrusted.publicKey);
  } catch {
    throw new PairingError(400, 'Reset public key required');
  }
  const command = await verified(data.jws, key);
  requireValue(
    command.protocol === protocol &&
      command.type === 'reset-phone' &&
      command.origin === context.origin &&
      command.owner === context.owner,
    409,
    'Wrong reset context',
  );
  identifier(command.installation);
  requireValue(
    Object.keys(command).every((field) =>
      [
        'protocol',
        'type',
        'origin',
        'owner',
        'installation',
        'publicKey',
        'enrollmentHash',
      ].includes(field),
    ) &&
      (command.enrollmentHash === undefined ||
        (typeof command.enrollmentHash === 'string' &&
          /^[a-f0-9]{64}$/.test(command.enrollmentHash))),
    400,
    'Destruction-only reset required',
  );
  // The self-signature is not authority: the store must compare the pinned key.
  return { ...command, publicKey: key } as PhoneReset;
}

export async function validateNotification(
  data: Record<string, unknown>,
  context: ReceiverContext,
  phone: PhoneContext,
  expectedType: NotificationCommand['type'],
) {
  requireValue(
    phone && typeof data.jws === 'string',
    401,
    'Enrolled phone required',
  );
  const command = notificationCommand(
    await verified(data.jws, phone.publicKey),
    expectedType,
    context,
    phone.installation,
  );
  return { command, jws: data.jws };
}

async function verified(jws: string, key: PublicKey) {
  try {
    const result = await compactVerify(jws, await importJWK(key, 'ES256'), {
      algorithms: ['ES256'],
    });
    requireValue(
      result.protectedHeader.typ === protocol,
      401,
      'Wrong signature context',
    );
    return object(JSON.parse(new TextDecoder().decode(result.payload)));
  } catch {
    throw new PairingError(401, 'Valid phone signature required');
  }
}

// No plaintext is parsed by the receiver; reject extra signed metadata as well.
function notificationCommand(
  value: Record<string, unknown>,
  expectedType: NotificationCommand['type'],
  context: ReceiverContext,
  installation: string,
): NotificationCommand {
  const record = expectedType === 'notification-record';
  const cleanup = expectedType === 'notification-cleanup';
  requireValue(
    value.protocol === protocol &&
      value.origin === context.origin &&
      value.owner === context.owner &&
      value.installation === installation &&
      value.type === expectedType,
    409,
    'Wrong notification context',
  );
  const allowed = [
    'protocol',
    'origin',
    'owner',
    'installation',
    'epoch',
    'revision',
    'type',
    ...(record
      ? ['id', 'envelopes']
      : cleanup
        ? ['before']
        : ['state', 'records', 'details']),
  ];
  requireValue(
    Object.keys(value).every((key) => allowed.includes(key)) &&
      Number.isSafeInteger(value.epoch) &&
      Number(value.epoch) >= 0 &&
      Number.isSafeInteger(value.revision) &&
      Number(value.revision) > 0,
    400,
    'Bounded notification context required',
  );
  if (cleanup) {
    requireValue(
      Number.isSafeInteger(value.before) && Number(value.before) >= 0,
      400,
      'Server-time cleanup cutoff required',
    );
    return value as NotificationCleanup;
  }
  if (record) {
    identifier(value.id);
    encryptedEnvelopes(value.envelopes);
    return value as NotificationRecord;
  }
  requireValue(
    ['synced', 'stopped', 'setup-required'].includes(String(value.state)) &&
      Array.isArray(value.records) &&
      value.records.length <= notificationLimits.records &&
      (value.state === 'synced' || value.records.length === 0),
    400,
    'Bounded current manifest required',
  );
  if (value.details !== undefined) {
    requireValue(
      value.state === 'synced',
      400,
      'Only synchronized snapshots carry encrypted details',
    );
    encryptedEnvelopes(value.details);
  }
  const identities = new Set<string>();
  for (const item of value.records as unknown[]) {
    const reference = object(item);
    const id = identifier(reference.id);
    requireValue(
      !identities.has(id) &&
        Object.keys(reference).every((key) =>
          ['hash', 'id', 'revision'].includes(key),
        ) &&
        (reference.revision === undefined ||
          (Number.isSafeInteger(reference.revision) &&
            Number(reference.revision) > 0 &&
            Number(reference.revision) <= Number(value.revision))) &&
        typeof reference.hash === 'string' &&
        /^[a-f0-9]{64}$/.test(reference.hash),
      400,
      'Unique encrypted record reference required',
    );
    identities.add(id);
  }
  return value as NotificationManifest;
}

function encryptedEnvelopes(value: unknown) {
  requireValue(
    Array.isArray(value) && value.length > 0,
    400,
    'Encrypted recipients required',
  );
  const identities = new Set<string>();
  for (const item of value as unknown[]) {
    const envelope = object(item);
    const browserId = identifier(envelope.browserId);
    requireValue(
      !identities.has(browserId) &&
        Object.keys(envelope).sort().join() === 'browserId,jwe' &&
        typeof envelope.jwe === 'string' &&
        envelope.jwe.length <= notificationLimits.requestBytes,
      400,
      'Bounded unique recipient envelope required',
    );
    identities.add(browserId);
    try {
      const parts = (envelope.jwe as string).split('.');
      const header = decodeProtectedHeader(envelope.jwe as string);
      requireValue(
        parts.length === 5 &&
          parts.every((part) => /^[\w-]+$/.test(part)) &&
          header.alg === 'ECDH-ES+A128KW' &&
          header.enc === 'A128GCM' &&
          header.kid === browserId &&
          !header.zip &&
          !header.crit,
        400,
        'Supported encrypted record required',
      );
    } catch {
      requireValue(false, 400, 'Supported encrypted record required');
    }
  }
}
