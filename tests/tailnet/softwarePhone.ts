import { randomUUID } from 'node:crypto';
import {
  CompactEncrypt,
  CompactSign,
  exportJWK,
  GeneralEncrypt,
  generateKeyPair,
  importJWK,
} from 'jose';
import { digest } from '../../src/tailnet/validation.js';
import {
  protocol,
  type NotificationContent,
  type NotificationContext,
  type PairingRequest,
  type PhoneIdentity,
  type PublicKey,
} from '../../src/tailnet/contracts.js';

/** What the phone reads from the receiver before each command, as Android reads its session. */
export type ReceiverCounters = {
  phone(): Pick<PhoneIdentity, 'sequence' | 'epoch'> | null;
  publicationRevision(): number;
};

const pick = (from: Overrides, ...keys: string[]) =>
  Object.fromEntries(
    keys.filter((key) => key in from).map((key) => [key, from[key]]),
  );

/** Fields to replace or add, typed loosely so tests can build malformed commands. */
type Overrides = Record<string, unknown>;

export type Recipient = { browserId: string; publicKey: PublicKey };
/** `recordId` sets the record's id when a test needs it to differ from the encrypted one. */
export type Notification = Omit<
  NotificationContent,
  keyof NotificationContext
> & {
  recordId?: string;
};

/**
 * A phone installation for the TypeScript tests: it builds the signed bodies
 * the Android app sends. Pass overrides to build a stale or malformed command.
 */
export async function softwarePhone(
  where: { origin: string; owner: string },
  // Tests without a receiver see an unenrolled one, and pass epoch and revision.
  receiver: () => ReceiverCounters = () => ({
    phone: () => null,
    publicationRevision: () => 0,
  }),
  // An existing identity, such as the Android app's from an interop fixture.
  identity?: { key: PublicKey; installation: string; privateKey: CryptoKey },
) {
  const pair = identity ? null : await generateKeyPair('ES256');
  const privateKey = identity?.privateKey ?? pair!.privateKey;
  const key =
    identity?.key ??
    ({
      ...(await exportJWK(pair!.publicKey)),
      kid: randomUUID(),
    } as PublicKey);
  const installation = identity?.installation ?? randomUUID();
  const scope = { protocol, ...where, installation };
  const next = () => {
    const phone = receiver().phone();
    return {
      sequence: (phone?.sequence ?? 0) + 1,
      epoch: (phone?.epoch ?? 0) + 1,
    };
  };
  // Strings keep malformed JSON and whitespace in signed payload fixtures.
  const sign = (value: unknown, typ: string = protocol) =>
    new CompactSign(
      new TextEncoder().encode(
        typeof value === 'string' ? value : JSON.stringify(value),
      ),
    )
      .setProtectedHeader({ alg: 'ES256', typ })
      .sign(privateKey);

  return {
    key,
    installation,
    sign,

    async enroll(code: { token: string }, overrides: Overrides = {}) {
      return {
        token: code.token,
        jws: await sign({
          ...scope,
          type: 'enroll-phone',
          publicKey: key,
          tokenHash: digest(code.token),
          ...overrides,
        }),
      };
    },

    async approve(
      request: PairingRequest & { secret: string },
      overrides: Overrides = {},
      proofOverrides: Overrides = {},
    ) {
      const proof = {
        ...scope,
        requestId: request.requestId,
        browserId: request.browserId,
        secret: request.secret,
        phoneKey: key,
        ...proofOverrides,
      };
      const encrypted = await new GeneralEncrypt(
        new TextEncoder().encode(JSON.stringify(proof)),
      )
        .setProtectedHeader({ enc: 'A128GCM' })
        .addRecipient(await importJWK(request.publicKey, 'ECDH-ES+A128KW'))
        .setUnprotectedHeader({
          alg: 'ECDH-ES+A128KW',
          kid: request.browserId,
        })
        .encrypt();
      const command = {
        ...scope,
        requestId: request.requestId,
        browserId: request.browserId,
        publicKey: request.publicKey,
        commitment: request.commitment,
        confirmationCommitment: request.confirmationCommitment,
        expiresAt: request.expiresAt,
        ...next(),
        type: 'approve-browser',
        proof: JSON.stringify(encrypted),
        ...overrides,
      };
      return { jws: await sign(command) };
    },

    async revoke(browserId: string, overrides: Overrides = {}) {
      return {
        jws: await sign({
          ...scope,
          type: 'revoke-browser',
          browserId,
          ...next(),
          ...overrides,
        }),
      };
    },

    /** One publication: a record per notification, encrypted to every recipient, and its snapshot. */
    async publish(
      notifications: Notification[],
      recipients: Recipient[],
      overrides: Overrides = {},
      /** Each browser's key for text to the phone, sent in the snapshot's encrypted details. */
      textKeys?: Record<string, string>,
      /** More for those details, such as what this phone supports. */
      details: Overrides = {},
    ) {
      const context = {
        ...scope,
        epoch: receiver().phone()?.epoch ?? 0,
        revision: receiver().publicationRevision() + 1,
        // Epoch and revision overrides reach the records too; the rest only the snapshot.
        ...pick(overrides, 'epoch', 'revision'),
      };
      const records = await Promise.all(
        notifications.map(async (notification) => ({
          jws: await sign({
            ...context,
            type: 'notification-record',
            id: notification.recordId ?? notification.id,
            envelopes: await Promise.all(
              recipients.map(async ({ browserId, publicKey }) => ({
                browserId,
                jwe: await new CompactEncrypt(
                  new TextEncoder().encode(
                    JSON.stringify({
                      ...context,
                      ...notification,
                      recordId: undefined,
                    }),
                  ),
                )
                  .setProtectedHeader({
                    alg: 'ECDH-ES+A128KW',
                    enc: 'A128GCM',
                    kid: browserId,
                  })
                  .encrypt(await importJWK(publicKey, 'ECDH-ES+A128KW')),
              })),
            ),
          }),
        })),
      );
      const snapshot = {
        jws: await sign({
          ...context,
          type: 'notification-snapshot',
          state: 'synced',
          records: notifications.map(({ id, recordId }, index) => ({
            id: recordId ?? id,
            hash: digest(records[index]!.jws),
          })),
          ...(textKeys && {
            details: await Promise.all(
              recipients.map(async ({ browserId, publicKey }) => ({
                browserId,
                jwe: await new CompactEncrypt(
                  new TextEncoder().encode(
                    JSON.stringify({
                      ...context,
                      type: 'notification-details',
                      omitted: 0,
                      textKey: textKeys[browserId],
                      ...details,
                    }),
                  ),
                )
                  .setProtectedHeader({
                    alg: 'ECDH-ES+A128KW',
                    enc: 'A128GCM',
                    kid: browserId,
                  })
                  .encrypt(await importJWK(publicKey, 'ECDH-ES+A128KW')),
              })),
            ),
          }),
          ...overrides,
        }),
      };
      return { records, snapshot };
    },

    async cleanup(before: number, overrides: Overrides = {}) {
      return {
        jws: await sign({
          ...scope,
          type: 'notification-cleanup',
          epoch: receiver().phone()?.epoch ?? 0,
          revision: receiver().publicationRevision(),
          before,
          ...overrides,
        }),
      };
    },

    /** Acknowledges texts from browsers that this phone has saved. */
    async collected(ids: string[], overrides: Overrides = {}) {
      return {
        jws: await sign({
          ...scope,
          type: 'collect-texts',
          ids,
          ...overrides,
        }),
      };
    },

    async reset(overrides: Overrides = {}) {
      return {
        jws: await sign({
          ...scope,
          type: 'reset-phone',
          publicKey: key,
          ...overrides,
        }),
      };
    },
  };
}

export type SoftwarePhone = Awaited<ReturnType<typeof softwarePhone>>;
