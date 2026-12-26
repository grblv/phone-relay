// @vitest-environment happy-dom
import { afterEach, expect, test, vi } from 'vitest';
import {
  MirroringAuthorizationError,
  mirroringRequest,
  ReceiverError,
} from '../../src/web/mirroringRequest';

afterEach(() => {
  vi.unstubAllGlobals();
});

/** A JSON response streamed in many small chunks, with a hook before each one. */
function streamedResponse(value: unknown, beforeChunk: () => void = () => {}) {
  const bytes = new TextEncoder().encode(JSON.stringify(value));
  const chunks = Array.from({ length: Math.ceil(bytes.length / 16) }, (_, i) =>
    bytes.slice(i * 16, (i + 1) * 16),
  );
  let index = 0;
  return {
    chunks: chunks.length,
    response: new Response(
      new ReadableStream<Uint8Array>({
        pull(controller) {
          if (index === chunks.length) return controller.close();
          beforeChunk();
          controller.enqueue(chunks[index++]!);
        },
      }),
    ),
  };
}

const payload = { records: Array.from({ length: 40 }, (_, i) => `r${i}`) };

test('durable current checks do not grow with the number of response chunks', async () => {
  const streamed = streamedResponse(payload);
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => streamed.response),
  );
  const current = vi.fn(async () => true);
  const request = mirroringRequest(() => true);
  expect(await request('/snapshots', undefined, current)).toEqual(payload);
  expect(streamed.chunks).toBeGreaterThan(10);
  // Before HTTP, after headers and after the complete body.
  expect(current).toHaveBeenCalledTimes(3);
});

test('sign-out while a response streams stops reading it', async () => {
  let authorized = true;
  let read = 0;
  const streamed = streamedResponse(payload, () => {
    if (++read === 3) authorized = false;
  });
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => streamed.response),
  );
  const request = mirroringRequest(() => authorized);
  await expect(request('/snapshots')).rejects.toThrow(
    'Receiver response rejected.',
  );
  expect(read).toBeLessThan(streamed.chunks);
});

test('a lifetime superseded while its response streams gets no result', async () => {
  let live = true;
  let chunks = 0;
  const streamed = streamedResponse(payload, () => {
    // The stream can prefetch one chunk. By the third pull the reader is active.
    if (++chunks === 3) live = false;
  });
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => streamed.response),
  );
  const request = mirroringRequest(() => true);
  await expect(
    request('/snapshots', undefined, async () => live),
  ).rejects.toBeInstanceOf(MirroringAuthorizationError);
  expect(chunks).toBe(streamed.chunks);
});

test('only a refused Tailscale login reads as one, not a revoked browser or an unknown phone', async () => {
  const request = mirroringRequest(() => true);
  const answer = (status: number, body: unknown) =>
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => new Response(JSON.stringify(body), { status })),
    );
  for (const status of [401, 403]) {
    answer(status, { error: 'Refused', code: 'tailscale-login' });
    const refused = await request('/session').catch((error: unknown) => error);
    expect(refused).toBeInstanceOf(MirroringAuthorizationError);
    expect(refused).toHaveProperty(
      'message',
      'The receiver refused this Tailscale login.',
    );
  }
  answer(403, { error: 'Active paired browser required' });
  const revoked = await request('/snapshots').catch((error: unknown) => error);
  expect(revoked).toBeInstanceOf(Error);
  expect(revoked).not.toBeInstanceOf(MirroringAuthorizationError);
});

test('a refused request carries the receiver’s reason', async () => {
  const request = mirroringRequest(() => true);
  vi.stubGlobal(
    'fetch',
    vi.fn(
      async () =>
        new Response(
          JSON.stringify({ error: '20 texts already wait for the phone.' }),
          { status: 409 },
        ),
    ),
  );
  await expect(request('/texts', {})).rejects.toThrow(
    '20 texts already wait for the phone.',
  );
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => new Response('Bad gateway', { status: 502 })),
  );
  // Tailscale Serve's own answer while the receiver behind it is down.
  await expect(request('/texts', {})).rejects.toEqual(
    new ReceiverError('Receiver unavailable (HTTP 502).', true),
  );
});

test('a receiver that can’t be reached, also halfway through its answer, says so', async () => {
  const request = mirroringRequest(() => true);
  const unreachable = new ReceiverError('Can’t reach the receiver.', false);
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => {
      throw new TypeError('Failed to fetch');
    }),
  );
  await expect(request('/session')).rejects.toEqual(unreachable);
  const streamed = streamedResponse(payload, () => {
    throw new TypeError('network error');
  });
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => streamed.response),
  );
  await expect(request('/session')).rejects.toEqual(unreachable);
});
