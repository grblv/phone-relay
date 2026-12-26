import { loginRefusedCode, notificationLimits } from '../tailnet/contracts.js';

export class MirroringAuthorizationError extends Error {}

/** The receiver couldn't be reached, or refused with the reason in `message`. */
export class ReceiverError extends Error {
  constructor(
    message: string,
    readonly reached: boolean,
  ) {
    super(message);
  }
}
const unreachable = () => new ReceiverError('Can’t reach the receiver.', false);

/** Held long-polls need a longer timeout and cancellation when the tab hides. */
export type RequestOptions = { timeoutMs?: number; signal?: AbortSignal };

// Shared transport adapter. Tailscale Serve attaches the owner's login, so requests
// carry no credentials of their own. Only the receiver's own refusal reason reaches the UI.
export function mirroringRequest(authorized: () => boolean) {
  return async <T>(
    path: string,
    body?: unknown,
    current: () => boolean | Promise<boolean> = () => true,
    options: RequestOptions = {},
  ): Promise<T> => {
    const live = async () => authorized() && (await current());
    if (!(await live())) throw new MirroringAuthorizationError();
    const response = await fetch(`/api/mirroring${path}`, {
      method: body === undefined ? 'GET' : 'POST',
      headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
      cache: 'no-store',
      redirect: 'error',
      signal: options.signal
        ? AbortSignal.any([
            AbortSignal.timeout(options.timeoutMs ?? 15_000),
            options.signal,
          ])
        : AbortSignal.timeout(options.timeoutMs ?? 15_000),
    }).catch(() => {
      throw unreachable();
    });
    if (!response.ok) {
      const refusal = (await response.json().catch(() => undefined)) as
        | { error?: unknown; code?: unknown }
        | undefined;
      // An unknown phone or a revoked browser also gets 401 or 403; only the receiver's code marks a refused login.
      if (
        (response.status === 401 || response.status === 403) &&
        refusal?.code === loginRefusedCode
      )
        throw new MirroringAuthorizationError(
          'The receiver refused this Tailscale login.',
        );
      throw new ReceiverError(
        typeof refusal?.error === 'string'
          ? refusal.error
          : `Receiver unavailable (HTTP ${response.status}).`,
        true,
      );
    }
    if (!(await live())) throw new Error('Receiver unavailable.');
    const reader = response.body?.getReader();
    if (!reader) throw new Error('Receiver response unavailable.');
    const chunks: Uint8Array[] = [];
    let size = 0;
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        size += value.byteLength;
        // Per chunk, only the cheap authorization check: the end of the owner session stops the
        // read at once, and the durable `current` check runs once the body is complete.
        if (size > notificationLimits.requestBytes || !authorized())
          throw new ReceiverError('Receiver response rejected.', true);
        chunks.push(value);
      }
    } catch (error) {
      await reader.cancel().catch(() => {});
      throw error instanceof ReceiverError ? error : unreachable();
    } finally {
      reader.releaseLock();
    }
    if (!(await live())) throw new MirroringAuthorizationError();
    const bytes = new Uint8Array(size);
    let offset = 0;
    for (const chunk of chunks) {
      bytes.set(chunk, offset);
      offset += chunk.byteLength;
    }
    return JSON.parse(new TextDecoder().decode(bytes)) as T;
  };
}
