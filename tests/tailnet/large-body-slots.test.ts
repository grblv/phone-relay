import { PassThrough } from 'node:stream';
import { once } from 'node:events';
import { expect, test, vi } from 'vitest';
import { largeBodySlots } from '../../src/tailnet/largeBodySlots.js';

test('a stalled write closes after 15 seconds and the next response can finish normally', async () => {
  vi.useFakeTimers();
  try {
    const acquire = largeBodySlots(1);
    const stalled = new PassThrough();
    const done = await acquire(stalled);
    const healthy = new PassThrough({ autoDestroy: false });
    healthy.resume();
    const queued = acquire(healthy);
    // Time spent in the handler does not consume the response-write budget.
    vi.advanceTimersByTime(20_000);
    expect(stalled.destroyed).toBe(false);
    done!();
    vi.advanceTimersByTime(14_999);
    expect(stalled.destroyed).toBe(false);
    vi.advanceTimersByTime(1);
    expect(stalled.destroyed).toBe(true);

    const finish = await queued;
    finish!();
    const flushed = once(healthy, 'finish');
    healthy.end('ok');
    await flushed;
    vi.advanceTimersByTime(15_000);
    expect(healthy.destroyed).toBe(false);
    healthy.destroy();
  } finally {
    vi.useRealTimers();
  }
});

test('disconnecting skips queued work but does not free running work before it finishes', async () => {
  const acquire = largeBodySlots(1);
  const active = new PassThrough();
  const finish = await acquire(active);
  const cancelled = new PassThrough();
  const waiting = acquire(cancelled);
  const next = new PassThrough();
  const admitted = vi.fn();
  const last = acquire(next).then(admitted);

  cancelled.destroy();
  await expect(waiting).resolves.toBeUndefined();
  const closed = once(active, 'close');
  active.destroy();
  await closed;
  expect(admitted).not.toHaveBeenCalled();

  finish!();
  await last;
  expect(admitted).toHaveBeenCalledOnce();
  next.destroy();
});
