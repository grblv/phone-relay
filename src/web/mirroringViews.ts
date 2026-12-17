import type { BrowserCode, NotificationContent } from '../tailnet/contracts.js';

export type PairingView = {
  readonly status:
    | 'loading'
    | 'unpaired'
    | 'pending'
    | 'paired'
    | 'unavailable';
  readonly phoneEnrolled: boolean | null;
  readonly code?: Readonly<BrowserCode>;
  readonly error?: string;
  /** A paired profile the receiver no longer pins: only forgetting it lets this browser pair again. */
  readonly mustForget?: boolean;
  /** How the paired browser is named: the phone's name for it, when given, and the start of its ID. */
  readonly browser?: { readonly name?: string; readonly shortId: string };
};
export type NotificationView = {
  readonly status:
    | 'loading'
    | 'unpaired'
    | 'authorization-required'
    | 'pending'
    | 'stopped'
    | 'setup-required'
    | 'synced'
    | 'expired'
    | 'unavailable';
  readonly records: readonly Readonly<NotificationContent>[];
  readonly acceptedAt?: number;
  readonly omitted?: number;
};
