import { useEffect, useRef } from 'react';
import type { NotificationContent } from '../tailnet/contracts.js';
import type { NotificationView } from './mirroringViews.js';
import {
  askForDesktopNotifications,
  desktopNotificationsOn,
} from './desktopNotificationSetting.js';
import { arrivals, type ListedItem } from './listedItems.js';

function showOnDesktop({ id, icon, desktop }: ListedItem) {
  const shown = new Notification(desktop.title, {
    body: desktop.body,
    ...(icon ? { icon } : {}),
    // A chat's next message replaces its last one.
    tag: id,
  });
  shown.onclick = () => {
    window.focus();
    shown.close();
  };
  return shown;
}

/**
 * Shows what arrives after the first sync on the desktop while the owner is not looking at the dashboard, and
 * takes it away once its item is no longer listed. The first click on a synced dashboard asks the browser for permission.
 */
export function useDesktopNotifications(
  view: NotificationView,
  items: readonly ListedItem[],
  dormant: boolean,
) {
  const known = useRef<readonly NotificationContent[]>(null);
  const shown = useRef(new Map<string, Notification>());
  const dormantView = useRef<NotificationView>(null);
  const asks = !dormant && view.status === 'synced';
  useEffect(() => {
    if (!asks) return;
    const ask = () => void askForDesktopNotifications();
    document.addEventListener('click', ask, { once: true });
    return () => document.removeEventListener('click', ask);
  }, [asks]);
  useEffect(() => {
    if (dormant) {
      // This browser's active tab shows them now.
      dormantView.current = view;
      known.current = null;
      for (const notification of shown.current.values()) notification.close();
      shown.current.clear();
      return;
    }
    // Out of date: the first view read since becoming active sets what is known.
    if (view === dormantView.current) return;
    const synced = view.status === 'synced';
    // An outage keeps the last sync to compare with. Any other break, such as a sleep, makes the next sync the first.
    const outage =
      view.status === 'unavailable' && view.acceptedAt !== undefined;
    if (!synced && !outage) known.current = null;
    for (const [id, notification] of shown.current)
      if (!items.some((item) => item.id === id)) {
        notification.close();
        shown.current.delete(id);
      }
    if (!synced) return;
    const previous = known.current;
    known.current = view.records;
    if (!previous || !desktopNotificationsOn() || document.hasFocus()) return;
    for (const item of arrivals(items, view.records, previous))
      try {
        shown.current.set(item.id, showOnDesktop(item));
      } catch {
        // shortcut: Chrome on Android refuses these without a service worker; add one to support phones.
      }
  }, [view, items, dormant]);
}
