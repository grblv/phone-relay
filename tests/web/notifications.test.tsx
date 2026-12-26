// @vitest-environment happy-dom
import { cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { Shown } from './shown';
import type { NotificationContent } from '../../src/tailnet/contracts';

beforeEach(() => localStorage.clear());
const synthetic = {
  protocol: 'phone-relay-pairing/1' as const,
  owner: 'owner',
  origin: 'https://test.example.ts.net',
  installation: 'phone',
  epoch: 1,
  revision: 1,
};
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  localStorage.clear();
});

test('the list has no grouping switch and stores no presentation preference', () => {
  render(<Shown view={{ status: 'synced', records: [], acceptedAt: 1000 }} />);
  expect(screen.queryByRole('switch')).not.toBeInTheDocument();
  expect(screen.getByText('No notifications')).toBeInTheDocument();
  expect(JSON.stringify(localStorage)).toBe('{}');
});

test('the home starts with the status and the notifications, without this browser’s name', () => {
  render(
    <Shown
      view={{ status: 'synced', records: [], acceptedAt: 1000 }}
      pairing={{
        status: 'paired',
        phoneEnrolled: true,
        browser: { name: 'Laptop Chromium', shortId: '3f7c2a1b' },
      }}
    />,
  );
  expect(
    screen.queryByText(/Laptop Chromium|3f7c2a1b/),
  ).not.toBeInTheDocument();
});

test('fragmented maximum-budget message text renders completely without one DOM node per line', () => {
  const source: NotificationContent = {
    protocol: 'phone-relay-pairing/1',
    owner: 'owner',
    origin: 'https://test.example.ts.net',
    installation: 'phone',
    epoch: 1,
    revision: 1,
    id: 'fragmented',
    appName: 'A',
    appId: 'app',
    title: '',
    body: '',
    notificationTime: 0,
    truncated: false,
    lines: Array<string>(15_999).fill('😀'),
  };
  render(
    <Shown
      view={{
        status: 'synced',
        records: Array.from({ length: 200 }, (_, index) => ({
          ...source,
          id: `fragmented-${index}`,
        })),
      }}
    />,
  );
  const items = screen.getAllByRole('listitem');
  expect(items).toHaveLength(200);
  const expected = '😀\n'.repeat(15_998) + '😀';
  // Inspect textContent rather than RTL's whitespace-normalized text matcher:
  // preserving every newline without thousands of DOM nodes is the contract.
  for (const item of items) {
    const paragraphs = within(item).getAllByRole('paragraph');
    expect(paragraphs).toHaveLength(1);
    expect(paragraphs[0]!.textContent).toBe(expected);
    expect(paragraphs[0]!.childElementCount).toBe(0);
  }
});

test('a long body shows six lines until expanded, and the control works from the keyboard', async () => {
  const user = userEvent.setup();
  // happy-dom has no layout: report overflow only for the long body.
  vi.spyOn(HTMLElement.prototype, 'scrollHeight', 'get').mockImplementation(
    function (this: HTMLElement) {
      return this.textContent?.includes('Long body') ? 120 : 40;
    },
  );
  vi.spyOn(HTMLElement.prototype, 'clientHeight', 'get').mockReturnValue(40);
  render(
    <Shown
      view={{
        status: 'synced',
        acceptedAt: 1000,
        records: [
          {
            ...synthetic,
            id: 'long',
            appName: 'Mail',
            title: 'Weekly report',
            body: 'Long body '.repeat(40),
            notificationTime: 20,
            truncated: false,
          },
          {
            ...synthetic,
            id: 'short',
            appName: 'Chat',
            title: 'Hi',
            body: 'Short body',
            notificationTime: 10,
            truncated: false,
          },
        ],
      }}
    />,
  );
  const [long, short] = screen.getAllByRole('listitem');
  expect(
    within(short!).queryByRole('button', { name: 'Show more' }),
  ).toBeNull();
  const toggle = within(long!).getByRole('button', { name: 'Show more' });
  expect(toggle).toHaveAttribute('aria-expanded', 'false');
  const body = document.getElementById(toggle.getAttribute('aria-controls')!);
  expect(body).toHaveAttribute('data-expanded', 'false');

  await user.click(toggle);
  expect(toggle).toHaveAttribute('aria-expanded', 'true');
  expect(toggle).toHaveTextContent('Show less');
  expect(body).toHaveAttribute('data-expanded', 'true');

  toggle.focus();
  await user.keyboard('{Enter}');
  expect(toggle).toHaveAttribute('aria-expanded', 'false');
  expect(body).toHaveAttribute('data-expanded', 'false');
});

test('each notification shows its age, with its full date, time and timezone on hover', async () => {
  const user = userEvent.setup();
  const notificationTime = Date.now() - 5.5 * 60_000;
  render(
    <Shown
      view={{
        status: 'synced',
        records: [
          {
            ...synthetic,
            id: 'aged',
            appName: 'Synthetic app',
            title: 'Aged',
            body: '',
            notificationTime,
            truncated: false,
          },
        ],
        acceptedAt: 1000,
      }}
    />,
  );
  const age = within(screen.getByRole('listitem')).getByText('5m ago');
  await user.hover(age);
  expect(await screen.findByRole('tooltip')).toHaveTextContent(
    new Date(notificationTime).toLocaleString([], { timeZoneName: 'short' }),
  );
});

test('each notification shows its app icon before the app name, or a neutral placeholder without one', () => {
  const icon = 'iVBORw0KGgoAAAANSUhEUgAAADAAAAAwCAYAAAA=';
  const base = { ...synthetic, title: '', truncated: false };
  render(
    <Shown
      view={{
        status: 'synced',
        acceptedAt: 1000,
        records: [
          {
            ...base,
            id: 'mail',
            appName: 'Mail',
            appIcon: icon,
            body: 'With icon',
            notificationTime: 20,
          },
          {
            ...base,
            id: 'notes',
            appName: 'Notes',
            body: 'Without icon',
            notificationTime: 10,
          },
        ],
      }}
    />,
  );
  const [withIcon, withoutIcon] = screen.getAllByRole('listitem');
  const image = within(withIcon!).getByTestId('app-icon');
  expect(image.tagName).toBe('IMG');
  expect(image).toHaveAttribute('src', `data:image/png;base64,${icon}`);
  expect(image).toHaveAttribute('width', '40');
  expect(image).toHaveAttribute('height', '40');
  // The app name beside it is the icon's text; screen readers hear it once.
  expect(image).toHaveAttribute('alt', '');
  expect(within(withIcon!).getByTestId('app-name')).toHaveTextContent('Mail');
  const placeholder = within(withoutIcon!).getByTestId('app-icon');
  expect(placeholder.tagName).not.toBe('IMG');
  expect(placeholder).toHaveAttribute('aria-hidden', 'true');
  expect(within(withoutIcon!).getByTestId('app-name')).toHaveTextContent(
    'Notes',
  );
  expect(within(screen.getByRole('list')).queryAllByRole('img')).toHaveLength(
    0,
  );
});

test('a notification Android redacted is badged as hidden by Android, and an ordinary one is not', () => {
  const base = { ...synthetic, appName: 'Bank', truncated: false };
  render(
    <Shown
      view={{
        status: 'synced',
        acceptedAt: 1000,
        records: [
          {
            ...base,
            id: 'code',
            title: 'Bank',
            body: 'Sensitive notification content hidden',
            notificationTime: 20,
            redacted: true,
          },
          {
            ...base,
            id: 'plain',
            title: 'Statement ready',
            body: 'Your statement is available',
            notificationTime: 10,
          },
        ],
      }}
    />,
  );
  const [redacted, plain] = screen.getAllByRole('listitem');
  expect(within(redacted!).getByText('Hidden by Android')).toBeInTheDocument();
  expect(within(plain!).queryByText('Hidden by Android')).toBeNull();
});

test('expanded, sender and message content remains readable without inventing unavailable-content causes', () => {
  const base = {
    protocol: 'phone-relay-pairing/1' as const,
    owner: 'owner',
    origin: 'https://test.example.ts.net',
    installation: 'phone',
    epoch: 1,
    revision: 1,
    appName: 'Synthetic chat',
    title: '',
    body: '',
    notificationTime: 0,
    truncated: false,
  };
  const { container } = render(
    <Shown
      view={{
        status: 'synced',
        records: [
          {
            ...base,
            id: 'expanded',
            expandedText: 'Complete expanded text',
            expandedTitle: 'Expanded heading',
            summaryText: 'Distinct style summary',
            sender: 'Alice',
            conversation: 'Project chat',
            lines: ['Alice: First message', 'Bob: Second message'],
          },
          { ...base, id: 'partial', title: 'Available title only' },
          { ...base, id: 'unavailable' },
        ],
      }}
    />,
  );
  for (const text of [
    'Complete expanded text',
    'Expanded heading',
    'Distinct style summary',
    'Project chat',
    'Alice',
    'Available title only',
  ]) {
    expect(screen.getByText(text)).toBeInTheDocument();
  }
  expect(
    screen.getByText('Alice: First message Bob: Second message'),
  ).toBeInTheDocument();
  expect(screen.getAllByText('Content unavailable')).toHaveLength(1);
  expect(
    screen.queryByText(/redacted|custom layout|sensitive content/i),
  ).not.toBeInTheDocument();
  expect(screen.queryByRole('alert')).not.toBeInTheDocument();
  expect(container.querySelector('audio, img')).toBeNull();
});

test('a browser can mute an app but not turn one on, and offline rendering does not claim an excluded app has been removed', async () => {
  const user = userEvent.setup();
  const background = {
    ...synthetic,
    id: 'opaque-background',
    appName: 'Synthetic non-launcher app',
    title: 'Synthetic ongoing notification',
    body: 'Controlled sample',
    notificationTime: 42,
    truncated: false,
  };
  const own = {
    ...background,
    id: 'opaque-own',
    appName: 'Phone Relay',
    title: 'Synthetic test notification',
  };
  const apps = () =>
    screen.queryAllByTestId('app-name').map((name) => name.textContent);
  const { rerender, container } = render(
    <Shown
      view={{ status: 'synced', records: [background, own], acceptedAt: 1000 }}
    />,
  );
  await user.click(screen.getByRole('button', { name: /details$/ }));
  expect(
    screen.getByText(/Choose what is sent in Select apps on the phone/),
  ).toBeInTheDocument();
  expect(apps()).toEqual(['Synthetic non-launcher app', 'Phone Relay']);
  // The phone may have excluded both apps, but no verified snapshot reached this browser.
  rerender(
    <Shown
      view={{
        status: 'unavailable',
        records: [background, own],
        acceptedAt: 1000,
      }}
    />,
  );
  expect(screen.getByRole('status')).toHaveTextContent(
    'Can’t reach the receiver',
  );
  expect(screen.getByText(/^Last verified sync · /)).toBeInTheDocument();
  expect(apps()).toEqual(['Synthetic non-launcher app', 'Phone Relay']);
  rerender(
    <Shown view={{ status: 'synced', records: [own], acceptedAt: 2000 }} />,
  );
  expect(apps()).toEqual(['Phone Relay']);
  rerender(
    <Shown view={{ status: 'synced', records: [], acceptedAt: 3000 }} />,
  );
  expect(screen.queryAllByRole('listitem')).toHaveLength(0);
  expect(screen.getByText('No notifications')).toBeInTheDocument();
  // Reselection only returns the still-active notification supplied by the phone.
  rerender(
    <Shown
      view={{ status: 'synced', records: [background], acceptedAt: 4000 }}
    />,
  );
  expect(apps()).toEqual(['Synthetic non-launcher app']);
  expect(
    screen.queryByText('Synthetic test notification'),
  ).not.toBeInTheDocument();
  expect(screen.queryByRole('combobox')).not.toBeInTheDocument();
  expect(screen.queryByRole('switch')).not.toBeInTheDocument();
  expect(container.querySelector('input')).toBeNull(); // Presentation only, never a phone capture control.
});

test('acknowledged stop and access cleanup release last-synced content and explain pairing-preserving recovery', () => {
  const source: NotificationContent = {
    ...synthetic,
    id: 'opaque',
    appName: 'Synthetic',
    title: 'Previously synchronized',
    body: 'Private old body',
    notificationTime: 42,
    truncated: false,
  };
  const { rerender } = render(
    <Shown
      view={{
        status: 'unavailable',
        records: [source],
        acceptedAt: 1000,
      }}
    />,
  );
  expect(screen.getByText('Private old body')).toBeInTheDocument();
  expect(screen.getByRole('status')).toHaveTextContent(
    'Can’t reach the receiver',
  );
  rerender(<Shown view={{ status: 'stopped', records: [] }} />);
  expect(screen.queryByText('Private old body')).not.toBeInTheDocument();
  expect(screen.queryByText(/Last verified sync/)).not.toBeInTheDocument();
  expect(screen.getByRole('status')).toHaveTextContent(
    'Off: Mirroring off on the phone',
  );
  expect(
    screen.getByText(/Turn mirroring on in Phone Relay/),
  ).toBeInTheDocument();
  rerender(<Shown view={{ status: 'setup-required', records: [] }} />);
  expect(screen.getByRole('status')).toHaveTextContent(
    'Action needed: Phone setup needed',
  );
  expect(screen.queryByText('No notifications')).not.toBeInTheDocument();
});

test('notification presentation distinguishes empty, pending, stopped and unavailable without arrival alerts', () => {
  const { container, rerender } = render(
    <Shown view={{ status: 'pending', records: [] }} />,
  );
  expect(screen.getByRole('status')).toHaveTextContent(
    'Waiting: Waiting for the phone’s first sync',
  );
  expect(screen.queryByText('No notifications')).not.toBeInTheDocument();
  rerender(
    <Shown view={{ status: 'synced', records: [], acceptedAt: 1000 }} />,
  );
  expect(screen.getByRole('status')).toHaveTextContent(
    `OK: Paired & synced · ${new Date(1000).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })}`,
  );
  expect(screen.getByText('No notifications')).toBeInTheDocument();
  const record = {
    ...synthetic,
    id: 'opaque',
    appName: 'Synthetic app',
    title: 'Private title',
    body: '<script>not markup</script>',
    notificationTime: 42,
    truncated: true,
  };
  rerender(
    <Shown
      view={{
        status: 'synced',
        records: [record],
        acceptedAt: 1000,
        omitted: 3,
      }}
    />,
  );
  expect(screen.getByText('Private title')).toBeInTheDocument();
  expect(container.querySelector('script')).toBeNull();
  expect(screen.getByText('Text truncated')).toBeInTheDocument();
  // Too old or unreadable: the phone sends only the count.
  expect(screen.getByText(/3 notifications omitted/)).toHaveTextContent(
    'The phone sends the newest 200 it can read.',
  );
  expect(screen.queryByRole('alert')).not.toBeInTheDocument();
  rerender(
    <Shown
      view={{ status: 'unavailable', records: [record], acceptedAt: 1000 }}
    />,
  );
  expect(screen.getByRole('status')).toHaveTextContent(
    'Can’t reach the receiver',
  );
  expect(screen.getByText('Private title')).toBeInTheDocument();
  rerender(<Shown view={{ status: 'stopped', records: [] }} />);
  expect(screen.getByRole('status')).toHaveTextContent(
    'Mirroring off on the phone',
  );
  expect(screen.queryByText('Private title')).not.toBeInTheDocument();
});

test('the relay row is hidden while every part of the relay is OK', () => {
  render(<Shown view={{ status: 'synced', records: [], acceptedAt: 1000 }} />);
  expect(screen.getByRole('status')).toHaveTextContent('OK: Paired & synced');
  expect(
    screen.queryByRole('img', { name: /^Phone:/ }),
  ).not.toBeInTheDocument();
  expect(document.querySelector('[data-hop]')).toBeNull();
});

test('while the receiver is unreachable, the list says when its notifications were last synced', () => {
  const acceptedAt = new Date(2026, 10, 27, 9, 5).getTime();
  const record: NotificationContent = {
    ...synthetic,
    id: 'kept',
    appName: 'Synthetic app',
    title: 'Kept',
    body: '',
    notificationTime: 42,
    truncated: false,
  };
  const { rerender } = render(
    <Shown view={{ status: 'unavailable', records: [record], acceptedAt }} />,
  );
  expect(
    screen.getByText(
      `Last verified sync · ${new Date(acceptedAt).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })}`,
    ),
  ).toBeVisible();
  rerender(<Shown view={{ status: 'unavailable', records: [], acceptedAt }} />);
  expect(screen.queryByText(/Last verified sync/)).toBeNull();
});

test('on a break, the relay row above the list shows which part of the relay needs attention', () => {
  render(<Shown view={{ status: 'expired', records: [] }} />);
  const relay = screen.getByRole('img', {
    name: 'Phone: Failed, receiver: OK, this browser: OK',
  });
  expect(
    Array.from(
      relay.querySelectorAll('[data-hop]'),
      (hop) =>
        `${hop.getAttribute('data-hop')}:${hop.getAttribute('data-state')}`,
    ),
  ).toEqual([
    'phone:failed',
    'phone-link:failed',
    'receiver:ok',
    'browser-link:ok',
    'browser:ok',
  ]);
});

test.each([
  [
    'unreachable',
    'Can’t reach the receiver',
    'Check Tailscale on this device.',
    'receiver: Failed, this browser: OK',
  ],
  [
    'refused',
    'The receiver reported an error',
    'Database is locked',
    'receiver: Failed, this browser: OK',
  ],
  [
    'unverified',
    'Couldn’t verify the notifications',
    'Database is locked',
    'receiver: OK, this browser: Failed',
  ],
  [
    'storage',
    'Browser storage unavailable',
    'Database is locked',
    'receiver: unknown, this browser: Failed',
  ],
] as const)(
  'a check that failed as %s has its own headline, reason and relay row',
  (kind, headline, reason, relay) => {
    render(
      <Shown
        view={{
          status: 'unavailable',
          records: [],
          failure: { kind, message: 'Database is locked' },
        }}
      />,
    );
    expect(screen.getByRole('heading', { name: headline })).toBeVisible();
    expect(screen.getByText(reason)).toBeVisible();
    expect(
      screen.getByRole('img', { name: `Phone: unknown, ${relay}` }),
    ).toBeVisible();
    // Nothing else is held, so the card stands alone.
    expect(screen.queryByRole('region')).toBeNull();
    expect(
      screen.queryAllByRole('button').map(({ textContent }) => textContent),
    ).toEqual(kind === 'storage' ? ['Forget this browser'] : []);
  },
);

test('Copy code copies the digits alone', async () => {
  const user = userEvent.setup();
  render(
    <Shown
      view={{
        status: 'synced',
        records: [
          {
            ...synthetic,
            id: 'code',
            appName: 'Bank',
            title: 'Bank',
            body: 'Your code is 482 913',
            notificationTime: 1,
            truncated: false,
          },
        ],
      }}
    />,
  );
  await user.click(screen.getByRole('button', { name: 'Copy 482913' }));
  expect(await navigator.clipboard.readText()).toBe('482913');
  expect(screen.getByRole('button', { name: 'Copied' })).toBeVisible();
});
