// @vitest-environment happy-dom
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from '@testing-library/react';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { DesktopNotificationControl } from '../../src/web/DesktopNotificationControl';
import { Dashboard } from '../../src/web/Dashboard';
import type {
  MirroringLifetime,
  MirroringView,
} from '../../src/web/mirroringLifetime';
import type { NotificationView } from '../../src/web/mirroringViews';
import type { NotificationContent } from '../../src/tailnet/contracts';

/** The browser's notifications, as the desktop would hold them. */
class Desktop {
  static permission = 'granted';
  static shown: Desktop[] = [];
  /** The browser's permission prompt, answered with `answer`. */
  static answer = 'granted';
  static requestPermission = vi.fn(
    async () => (Desktop.permission = Desktop.answer),
  );
  onclick?: () => void;
  open = true;
  constructor(
    readonly title: string,
    readonly options: { body: string; icon?: string; tag: string },
  ) {
    Desktop.shown.push(this);
  }
  close() {
    this.open = false;
  }
}
const texts = () =>
  Desktop.shown.map(({ title, options }) => [title, options.body]);

let focused: boolean;
beforeEach(() => {
  Desktop.shown = [];
  Desktop.permission = 'granted';
  focused = false;
  vi.stubGlobal('Notification', Desktop);
  vi.spyOn(document, 'hasFocus').mockImplementation(() => focused);
  Desktop.requestPermission.mockClear();
});
afterEach(() => {
  cleanup();
  localStorage.clear();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

const item = (
  id: string,
  changes: Partial<NotificationContent> = {},
): NotificationContent => ({
  protocol: 'phone-relay-pairing/1',
  owner: 'owner',
  origin: 'https://test.example.ts.net',
  installation: 'phone',
  epoch: 1,
  revision: 1,
  id,
  appName: 'Chat',
  title: `Title ${id}`,
  body: `Body ${id}`,
  notificationTime: 1_000,
  truncated: false,
  dismissable: true,
  ...changes,
});
const synced = (...records: NotificationContent[]): NotificationView => ({
  status: 'synced',
  records,
  acceptedAt: 1_000,
});

/** The dashboard, with `show` as its next view from the receiver. */
function dashboard(first: NotificationView) {
  let view: MirroringView;
  let dismissals: MirroringView['dismissals'] = [];
  let mutes: MirroringView['mutes'] = [];
  const set = (notifications: NotificationView) => {
    view = {
      pairing: { status: 'paired', phoneEnrolled: true },
      notifications,
      texts: { canPush: false, items: [] },
      dismissals,
      mutes,
    };
  };
  set(first);
  const listeners = new Set<() => void>();
  const owner = {
    subscribe: (listener: () => void) => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    getSnapshot: () => view,
    // The receiver lists the dismissal at once, as for the tab that sent it.
    dismiss: async ({ id, revision }: { id: string; revision: number }) => {
      dismissals = [...dismissals, { record: id, revision }];
      set(view.notifications);
      for (const listener of listeners) listener();
    },
    mute: async (appId: string) => {
      mutes = [...mutes, appId];
      set(view.notifications);
      for (const listener of listeners) listener();
    },
  } as unknown as MirroringLifetime;
  const { rerender } = render(<Dashboard owner={owner} />);
  return Object.assign(
    (next: NotificationView) =>
      act(() => {
        set(next);
        for (const listener of listeners) listener();
      }),
    {
      setDormant: (dormant: boolean) =>
        rerender(<Dashboard owner={owner} dormant={dormant} />),
    },
  );
}

test('a notification that arrives is shown on the desktop with its app icon; those already there are not', () => {
  const show = dashboard({ status: 'loading', records: [] });
  show(synced(item('a')));
  expect(texts()).toEqual([]);
  show(synced(item('a'), item('b', { appIcon: 'aWNvbg==' })));
  expect(texts()).toEqual([['Title b', 'Body b']]);
  expect(Desktop.shown[0]!.options.icon).toBe('data:image/png;base64,aWNvbg==');
});

test('nothing is shown while the owner looks at the dashboard, or with the setting or permission off', () => {
  const show = dashboard(synced());
  focused = true;
  show(synced(item('a')));
  focused = false;
  localStorage.setItem('phone-relay-desktop-notifications', 'off');
  show(synced(item('a'), item('b')));
  localStorage.clear();
  Desktop.permission = 'denied';
  show(synced(item('a'), item('b'), item('c')));
  expect(texts()).toEqual([]);
  // Turning it on does not bring back what was missed.
  Desktop.permission = 'granted';
  show(synced(item('a'), item('b'), item('c'), item('d')));
  expect(texts()).toEqual([['Title d', 'Body d']]);
});

test('arrivals during a receiver outage are shown after it; those from before a sleep or a new pairing are not', () => {
  const show = dashboard(synced(item('a')));
  show({ status: 'unavailable', records: [item('a')], acceptedAt: 1_000 });
  show(synced(item('a'), item('b')));
  expect(texts()).toEqual([['Title b', 'Body b']]);
  show({ status: 'unavailable', records: [] });
  show(synced(item('a'), item('b'), item('c')));
  show({ status: 'unpaired', records: [] });
  show(synced(item('d')));
  expect(texts()).toHaveLength(1);
});

test('a desktop notification goes when the phone’s does, and when the list is cleared', () => {
  const show = dashboard(synced());
  show(synced(item('a'), item('b')));
  const [a, b] = Desktop.shown;
  show(synced(item('b')));
  expect([a!.open, b!.open]).toEqual([false, true]);
  show({ status: 'unpaired', records: [] });
  expect(b!.open).toBe(false);
});

test('muting an app closes its desktop notifications and shows no new ones', () => {
  const show = dashboard(synced());
  const records = [
    item('a', { appId: 'chat' }),
    item('b', { appId: 'chat' }),
    item('c', { appId: 'mail', appName: 'Mail' }),
  ];
  show({ ...synced(...records), canMute: true });
  fireEvent.click(screen.getAllByRole('button', { name: 'Mute Chat' })[0]!);
  fireEvent.click(screen.getByRole('button', { name: 'Mute' }));
  expect(Desktop.shown.map(({ open }) => open)).toEqual([false, false, true]);
  show({
    ...synced(...records, item('d', { appId: 'chat' })),
    canMute: true,
  });
  expect(Desktop.shown).toHaveLength(3);
});

test('dismissing an item closes its desktop notification', () => {
  const press = (name: string) =>
    fireEvent.click(screen.getByRole('button', { name }));
  const show = dashboard(synced());
  show(synced(item('a'), item('b')));
  const [a, b] = Desktop.shown;
  press('Dismiss Title a');
  expect([a!.open, b!.open]).toEqual([false, true]);
  expect(Desktop.shown).toHaveLength(2);
  // Also while the receiver is out of reach.
  show({
    status: 'unavailable',
    records: [item('a'), item('b')],
    acceptedAt: 1_000,
  });
  expect(b!.open).toBe(true);
  press('Dismiss Title b');
  expect(b!.open).toBe(false);
});

test('clicking a desktop notification brings the dashboard to the front', () => {
  const focus = vi.spyOn(window, 'focus').mockReturnValue();
  const show = dashboard(synced());
  show(synced(item('a')));
  Desktop.shown[0]!.onclick!();
  expect(focus).toHaveBeenCalledOnce();
  expect(Desktop.shown[0]!.open).toBe(false);
});

test('the dashboard goes on when the browser refuses to show a notification', () => {
  vi.stubGlobal(
    'Notification',
    class {
      static permission = 'granted';
      constructor() {
        throw new TypeError('Illegal constructor');
      }
    },
  );
  const show = dashboard(synced());
  expect(() => show(synced(item('a')))).not.toThrow();
});

test('a tab that goes dormant takes its desktop notifications away, and its first sync once active shows none', () => {
  const show = dashboard(synced());
  show(synced(item('a')));
  show.setDormant(true);
  expect(Desktop.shown[0]!.open).toBe(false);
  show.setDormant(false);
  show(synced(item('a'), item('b')));
  expect(Desktop.shown).toHaveLength(1);
  show(synced(item('a'), item('b'), item('c')));
  expect(texts().at(-1)).toEqual(['Title c', 'Body c']);
});

const click = () => act(async () => void fireEvent.click(document.body));

test('once synced, the first click asks the browser, and what arrives next is shown', async () => {
  Desktop.permission = 'default';
  Desktop.answer = 'granted';
  const show = dashboard({ status: 'loading', records: [] });
  await click();
  expect(Desktop.requestPermission).not.toHaveBeenCalled();
  show(synced(item('a')));
  expect(Desktop.requestPermission).not.toHaveBeenCalled();
  await click();
  await click();
  expect(Desktop.requestPermission).toHaveBeenCalledOnce();
  show(synced(item('a'), item('b')));
  expect(texts()).toEqual([['Title b', 'Body b']]);
});

test.each([
  ['refused', 'denied'],
  ['dismissed', 'default'],
])(
  'a %s request turns the setting off, and it is not asked again',
  async (_, answer) => {
    Desktop.permission = 'default';
    Desktop.answer = answer;
    render(<DesktopNotificationControl />);
    const show = dashboard(synced(item('a')));
    expect(screen.getByRole('switch').getAttribute('aria-checked')).toBe(
      'true',
    );
    await click();
    expect(screen.getByRole('switch').getAttribute('aria-checked')).toBe(
      'false',
    );
    cleanup();
    dashboard(synced(item('a')));
    await click();
    expect(Desktop.requestPermission).toHaveBeenCalledOnce();
    show(synced(item('a'), item('b')));
    expect(texts()).toEqual([]);
  },
);

test('a click asks nothing in a dormant tab or with the setting off', async () => {
  Desktop.permission = 'default';
  dashboard(synced(item('a'))).setDormant(true);
  await click();
  cleanup();
  localStorage.setItem('phone-relay-desktop-notifications', 'off');
  dashboard(synced(item('a')));
  await click();
  expect(Desktop.requestPermission).not.toHaveBeenCalled();
});
