import { base64url, compactDecrypt, CompactEncrypt } from 'jose';
import {
  protocol,
  type DismissalContent,
  type MuteContent,
  type TextToPhone,
  type TextToPhoneContent,
  type WaitingDismissal,
} from '../tailnet/contracts.js';
import type { PairedBrowser } from './mirroringPairing.js';

/** A text from this browser. `delivered` once the phone has it; `text` is missing when this tab can't read it. */
export type TextItem = Readonly<
  TextToPhone & { text?: string; delivered?: boolean }
>;
export type TextsView = Readonly<{
  /** The phone has given this browser a key. */
  canPush: boolean;
  items: readonly TextItem[];
}>;

/**
 * Only the phone and this browser know `key`, so it both hides the text and proves who wrote it. `sentAt` is the
 * receiver's time, as the phone judges a text's age by it and a browser's clock may be wrong.
 */
export function sealText(
  profile: PairedBrowser,
  key: string,
  id: string,
  text: string,
  sentAt: number,
) {
  return seal(profile, key, {
    protocol,
    type: 'text-to-phone',
    origin: profile.origin,
    owner: profile.owner,
    installation: profile.installation,
    browserId: profile.browserId,
    id,
    text,
    sentAt,
  } satisfies TextToPhoneContent);
}

/** Sealed like a text, so only this browser can have asked the phone to dismiss `dismissal`. */
export function sealDismissal(
  profile: PairedBrowser,
  key: string,
  id: string,
  dismissal: WaitingDismissal & { hash: string },
  sentAt: number,
) {
  return seal(profile, key, {
    protocol,
    type: 'dismissal',
    origin: profile.origin,
    owner: profile.owner,
    installation: profile.installation,
    browserId: profile.browserId,
    id,
    ...dismissal,
    sentAt,
  } satisfies DismissalContent);
}

/** Sealed like a text, so the receiver can't tell which app `appId` is. */
export function sealMute(
  profile: PairedBrowser,
  key: string,
  id: string,
  appId: string,
  sentAt: number,
) {
  return seal(profile, key, {
    protocol,
    type: 'mute',
    origin: profile.origin,
    owner: profile.owner,
    installation: profile.installation,
    browserId: profile.browserId,
    id,
    appId,
    sentAt,
  } satisfies MuteContent);
}

function seal(profile: PairedBrowser, key: string, content: object) {
  return new CompactEncrypt(new TextEncoder().encode(JSON.stringify(content)))
    .setProtectedHeader({ alg: 'dir', enc: 'A256GCM', kid: profile.browserId })
    .encrypt(base64url.decode(key));
}

/** Reads back a text this browser sealed. */
export async function openText(key: string, id: string, jwe: string) {
  return (await open<TextToPhoneContent>('text-to-phone', key, id, jwe)).text;
}

/** Reads back a dismissal this browser sealed. */
export const openDismissal = (key: string, id: string, jwe: string) =>
  open<DismissalContent>('dismissal', key, id, jwe);

/** Reads back a mute this browser sealed. */
export const openMute = (key: string, id: string, jwe: string) =>
  open<MuteContent>('mute', key, id, jwe);

async function open<T extends { type: string; id: string }>(
  type: T['type'],
  key: string,
  id: string,
  jwe: string,
) {
  const { plaintext } = await compactDecrypt(jwe, base64url.decode(key), {
    keyManagementAlgorithms: ['dir'],
    contentEncryptionAlgorithms: ['A256GCM'],
  });
  const content = JSON.parse(new TextDecoder().decode(plaintext)) as T;
  if (content.id !== id || content.type !== type)
    throw new Error('Another text was returned.');
  return content;
}
