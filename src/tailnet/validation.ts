import { createHash } from 'node:crypto';
import { importJWK } from 'jose';
import type { PublicKey } from './contracts.js';

export class PairingError extends Error {
  constructor(
    readonly status: number,
    message: string,
    /** A machine-readable reason, such as `loginRefusedCode`. */
    readonly code?: string,
  ) {
    super(message);
  }
}

export function requireValue(
  condition: unknown,
  status: number,
  message: string,
): asserts condition {
  if (!condition) throw new PairingError(status, message);
}

export function object(value: unknown): Record<string, unknown> {
  requireValue(
    value !== null && typeof value === 'object' && !Array.isArray(value),
    400,
    'Object required',
  );
  return value as Record<string, unknown>;
}

export function identifier(value: unknown): string {
  requireValue(
    typeof value === 'string' && /^[\w-]{1,100}$/.test(value),
    400,
    'Invalid identity',
  );
  return value;
}

export function digest(value: string): string {
  return createHash('sha256').update(value).digest('hex');
}

export function keyIdentity(key: PublicKey): string {
  return `${key.kid}:${key.x}:${key.y}`;
}

export async function publicKey(value: unknown): Promise<PublicKey> {
  const key = object(value);
  requireValue(
    key.kty === 'EC' &&
      key.crv === 'P-256' &&
      typeof key.x === 'string' &&
      /^[\w-]{43}$/.test(key.x) &&
      typeof key.y === 'string' &&
      /^[\w-]{43}$/.test(key.y) &&
      Object.keys(key).every((field) =>
        ['kty', 'crv', 'x', 'y', 'kid'].includes(field),
      ),
    400,
    'Public P-256 key required',
  );
  const result: PublicKey = {
    kty: 'EC',
    crv: 'P-256',
    x: key.x,
    y: key.y,
    kid: identifier(key.kid),
  };
  try {
    await importJWK(result, 'ES256');
  } catch {
    throw new PairingError(400, 'Invalid public key');
  }
  return result;
}

export function privateOrigin(value: string): string {
  const url = new URL(value);
  requireValue(
    url.origin === value &&
      ((url.protocol === 'https:' && url.hostname.endsWith('.ts.net')) ||
        (url.protocol === 'http:' && url.hostname === '127.0.0.1')),
    400,
    'Private tailnet HTTPS or loopback development origin required',
  );
  return url.origin;
}
