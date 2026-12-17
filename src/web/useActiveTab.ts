import { useEffect, useRef, useState } from 'react';

// Also the sessionStorage mark of a tab that was active when it was last open.
const name = 'phone-relay-active-tab';

/** Whether this tab checks the receiver, or another tab of this browser does. */
export type TabRole = 'checking' | 'active' | 'waiting';

/** A reload must not hand the dashboard to a waiting tab. A duplicated tab copies the mark, but is no reload. */
function reloadedWhileActive() {
  const [navigation] = performance.getEntriesByType('navigation');
  try {
    return (
      (navigation as PerformanceNavigationTiming | undefined)?.type ===
        'reload' && sessionStorage.getItem(name) !== null
    );
  } catch {
    return false;
  }
}

function markActive(active: boolean) {
  try {
    if (active) sessionStorage.setItem(name, '');
    else sessionStorage.removeItem(name);
  } catch {
    // Blocked storage: a reload then waits behind another open tab.
  }
}

/**
 * Keeps one tab per browser active, by holding a lock that the browser frees when the tab closes. The longest
 * waiting tab then becomes active; `takeOver` makes this one active at once.
 */
export function useActiveTab(enabled: boolean) {
  const [role, setRole] = useState<TabRole>('checking');
  const takeOver = useRef(() => {});
  useEffect(() => {
    if (!enabled) return;
    const locks = navigator.locks as LockManager | undefined;
    // No way to tell tabs apart, so each stays active.
    if (!locks) return setRole('active');
    const ended = new AbortController();
    let queued = new AbortController();
    const become = (next: TabRole) => {
      if (ended.signal.aborted) return;
      markActive(next === 'active');
      setRole(next);
    };
    const hold = () => {
      become('active');
      return new Promise<void>((release) => {
        if (ended.signal.aborted) release();
        ended.signal.addEventListener('abort', () => release());
      });
    };
    const wait = () => {
      if (ended.signal.aborted) return;
      become('waiting');
      queued = new AbortController();
      const { signal } = queued;
      locks.request(name, { signal }, hold).catch((error: unknown) => {
        if (!signal.aborted) lost(error);
      });
    };
    /** Another tab took the lock; any other failure means locks do not work here. */
    const lost = (error: unknown) =>
      error instanceof DOMException && error.name === 'AbortError'
        ? wait()
        : become('active');
    const steal = () => {
      queued.abort();
      locks.request(name, { steal: true }, hold).catch(lost);
    };
    takeOver.current = steal;
    if (reloadedWhileActive()) steal();
    else
      locks
        .request(name, { ifAvailable: true }, (lock) =>
          lock ? hold() : wait(),
        )
        .catch(lost);
    return () => {
      ended.abort();
      queued.abort();
    };
  }, [enabled]);
  return { role, takeOver: () => takeOver.current() };
}
