import { useEffect, useState } from 'react';
import type { DismissedMarks } from './listedItems.js';

const marksKey = 'phone-relay-dismissed-items';

function loadMarks(): DismissedMarks | null {
  try {
    const stored: unknown = JSON.parse(
      localStorage.getItem(marksKey) ?? 'null',
    );
    if (!stored || typeof stored !== 'object') return null;
    const { installation, marks } = stored as Record<string, unknown>;
    if (
      typeof installation !== 'string' ||
      !Array.isArray(marks) ||
      !marks.every((item) => typeof item === 'string')
    )
      return null;
    return { installation, marks };
  } catch {
    return null;
  }
}

/** Blocked storage still dismisses for the life of the page. */
function saveMarks(marks: DismissedMarks | null) {
  try {
    if (marks) localStorage.setItem(marksKey, JSON.stringify(marks));
    else localStorage.removeItem(marksKey);
  } catch {
    // Nothing to keep: the page holds the marks.
  }
}

/** What was dismissed in this browser only; a browser that is no longer paired forgets it. */
export function useDismissedMarks(unpaired: boolean) {
  const [marks, setMarks] = useState(loadMarks);
  const save = (next: DismissedMarks | null) => {
    saveMarks(next);
    setMarks(next);
  };
  useEffect(() => {
    // Another tab of this browser dismissed or restored something.
    const changed = ({ key }: StorageEvent) => {
      if (key === marksKey || key === null) setMarks(loadMarks());
    };
    window.addEventListener('storage', changed);
    return () => window.removeEventListener('storage', changed);
  }, []);
  useEffect(() => {
    if (!unpaired) return;
    saveMarks(null);
    setMarks(null);
  }, [unpaired]);
  return [marks, save] as const;
}
