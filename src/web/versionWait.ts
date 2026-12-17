import { sessionWait } from '../tailnet/contracts.js';

/** Receiver time, sampled with this page's monotonic and wall clocks at receipt. */
export type ReceiverClock = {
  serverNow: number;
  receivedAt: number;
  wallAt: number;
};
export const receiverNow = (clock: ReceiverClock) =>
  clock.serverNow + Math.max(0, performance.now() - clock.receivedAt);
/** Whether the computer slept since the sample: wall and monotonic time moved apart. */
export const slept = (receivedAt: number, wallAt: number) =>
  Math.abs(Date.now() - wallAt - (performance.now() - receivedAt)) > 60_000;

/** Tab and network events, as the browser reports them. */
export type WaitEvent =
  | 'hidden'
  | 'visible'
  | 'pageshow'
  | 'online'
  | 'offline';

/** Resolves after `ms`, or as soon as `signal` aborts. */
function pause(ms: number, signal: AbortSignal) {
  return new Promise<void>((resolve) => {
    if (ms <= 0 || signal.aborted) return resolve();
    const done = () => {
      clearTimeout(timer);
      signal.removeEventListener('abort', done);
      resolve();
    };
    const timer = setTimeout(done, ms);
    signal.addEventListener('abort', done);
  });
}

/**
 * Keeps one receiver view current while the tab is visible: `check` reads it at
 * once on start and on each resume, then `wait` holds one request at a time
 * until the view changes. Waits start at least `sessionWait.minIntervalMs`
 * apart, and a failed wait is retried on that rhythm. A paused tab holds none.
 */
export function waitForChanges(options: {
  check: () => Promise<void>;
  wait: (signal: AbortSignal) => Promise<void>;
  /** Runs every 3 s, even while the tab is hidden. */
  tick?: () => void;
  /** Runs every 3 s and on each resume while visible; true (receiver time was lost) forces a check. */
  lost?: () => boolean;
  /** A failed check or wait; false stops waiting until the next resume. */
  failed?: (error: unknown) => boolean | undefined;
  event?: (event: WaitEvent) => void;
  /** Whether to hold no request now; by default while the tab is hidden. */
  paused?: () => boolean;
}) {
  const paused = options.paused ?? (() => document.hidden);
  let live = true;
  let halted = false;
  let loop: AbortController | undefined;
  const fail = (error: unknown) => {
    if (options.failed?.(error) === false) halted = true;
    return !halted;
  };
  const run = async (signal: AbortSignal) => {
    while (!signal.aborted) {
      const startedAt = performance.now();
      try {
        await options.wait(signal);
      } catch (error) {
        if (signal.aborted || !fail(error)) break;
      }
      // Early unchanged answers, errors and bursts of changes never loop faster than this.
      await pause(
        sessionWait.minIntervalMs - (performance.now() - startedAt),
        signal,
      );
    }
  };
  const start = () => {
    if (!live || halted || loop || paused()) return;
    const controller = new AbortController();
    loop = controller;
    void run(controller.signal).finally(() => {
      if (loop === controller) loop = undefined;
    });
  };
  const refresh = async (resume: boolean) => {
    if (!live) return;
    if (paused()) {
      loop?.abort();
      loop = undefined;
      return;
    }
    const lost = options.lost?.() ?? false;
    if (resume) halted = false;
    if (halted) return;
    if (resume || lost)
      try {
        await options.check();
      } catch (error) {
        // The next 3 s beat starts waiting again.
        if (live) fail(error);
        return;
      }
    start();
  };
  const resume = (event: Event) => {
    options.event?.(
      event.type === 'visibilitychange'
        ? document.hidden
          ? 'hidden'
          : 'visible'
        : (event.type as WaitEvent),
    );
    void refresh(true);
  };
  const offline = () => options.event?.('offline');
  const timer = setInterval(() => {
    options.tick?.();
    void refresh(false);
  }, sessionWait.minIntervalMs);
  window.addEventListener('online', resume);
  window.addEventListener('offline', offline);
  document.addEventListener('visibilitychange', resume);
  window.addEventListener('pageshow', resume);
  void refresh(true);
  return {
    /** Reads the receiver at once, as on resume. */
    refresh: () => refresh(true),
    stop() {
      live = false;
      clearInterval(timer);
      loop?.abort();
      loop = undefined;
      window.removeEventListener('online', resume);
      window.removeEventListener('offline', offline);
      document.removeEventListener('visibilitychange', resume);
      window.removeEventListener('pageshow', resume);
    },
  };
}
