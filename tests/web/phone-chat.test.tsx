// @vitest-environment happy-dom
import {
  act,
  cleanup,
  createEvent,
  fireEvent,
  render,
  screen,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { afterEach, expect, test, vi } from 'vitest';
import type { NotificationContent } from '../../src/tailnet/contracts';
import type { NotificationView } from '../../src/web/mirroringViews';
import type { TextItem } from '../../src/web/textToPhone';
import { Shown } from './shown';

afterEach(cleanup);

const now = Date.now();
const record = (
  id: string,
  minutesAgo: number,
  more: Partial<NotificationContent> = {},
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
  notificationTime: now - minutesAgo * 60_000,
  truncated: false,
  dismissable: true,
  ...more,
});
const fromPhone = (id: string, body: string, minutesAgo = 5) =>
  record(id, minutesAgo, { appName: '', title: '', body, pushedText: true });
const sent = (id: string, more: Partial<TextItem> = {}): TextItem => ({
  id,
  sentAt: now - 60_000,
  expired: false,
  text: `Text ${id}`,
  ...more,
});
const synced = (...records: NotificationContent[]): NotificationView => ({
  status: 'synced',
  records,
  acceptedAt: now,
});
const canPush = (...items: TextItem[]) => ({ canPush: true, items });
const box = () => screen.getByRole('textbox', { name: 'Text or link' });
const push = () => screen.getByRole('button', { name: 'Push' });
const chat = () => screen.queryByRole('list', { name: 'Pushed texts' });
const layout = () => screen.getByRole('main').dataset.layout;

test('without a text there is one column with the push box and no chat', () => {
  render(<Shown view={synced(record('a', 1))} texts={canPush()} />);
  expect(layout()).toBe('column');
  expect(chat()).toBeNull();
  expect(box()).toBeVisible();
  expect(screen.getByRole('region', { name: 'Your phone' })).toHaveTextContent(
    'Paired & synced',
  );
});

test('the first text opens the chat and removing the last closes it, keeping draft, cursor and focus', async () => {
  const user = userEvent.setup();
  const view = synced(record('a', 1));
  const { rerender } = render(<Shown view={view} texts={canPush()} />);
  const field = box() as HTMLTextAreaElement;
  await user.type(field, 'Half a thought');
  field.setSelectionRange(4, 6);
  for (const [texts, expected] of [
    [canPush(sent('one')), 'split'],
    [canPush(), 'column'],
  ] as const) {
    rerender(<Shown view={view} texts={texts} />);
    expect(layout()).toBe(expected);
    expect(box()).toBe(field);
    expect(field).toHaveFocus();
    expect(field).toHaveValue('Half a thought');
    expect([field.selectionStart, field.selectionEnd]).toEqual([4, 6]);
  }
  // Without notifications the chat takes the centre.
  rerender(<Shown view={synced()} texts={canPush(sent('one'))} />);
  expect(layout()).toBe('chat');
  expect(screen.getByText('No notifications')).toBeVisible();
  expect(box()).toHaveFocus();
});

test('a layout change glides, and not when the owner asked for less motion', () => {
  const animate = vi.fn();
  Object.assign(HTMLElement.prototype, { animate });
  const reduced = vi.spyOn(window, 'matchMedia');
  const place = vi
    .spyOn(HTMLElement.prototype, 'getBoundingClientRect')
    .mockReturnValue(new DOMRect(0, 0, 100, 100));
  try {
    for (const matches of [false, true]) {
      reduced.mockReturnValue({ matches } as MediaQueryList);
      animate.mockClear();
      const view = synced(record('a', 1));
      const { rerender } = render(<Shown view={view} texts={canPush()} />);
      expect(animate).not.toHaveBeenCalled();
      rerender(<Shown view={view} texts={canPush(sent('one'))} />);
      expect(animate).toHaveBeenCalledTimes(matches ? 0 : 2);
      cleanup();
    }
  } finally {
    Reflect.deleteProperty(HTMLElement.prototype, 'animate');
    reduced.mockRestore();
    place.mockRestore();
  }
});

test('texts from both sides read oldest first, outside the notifications', () => {
  render(
    <Shown
      view={synced(
        record('a', 1),
        fromPhone('p1', 'From the phone', 30),
        fromPhone('p2', 'Phone again', 3),
      )}
      texts={canPush(
        sent('w', { text: 'Waits' }),
        sent('d', {
          text: 'Arrived',
          sentAt: now - 10 * 60_000,
          delivered: true,
        }),
        sent('x', {
          text: undefined,
          sentAt: now - 60 * 60_000,
          expired: true,
        }),
      )}
    />,
  );
  const [never, first, arrived, again, waits] = within(chat()!).getAllByRole(
    'listitem',
  );
  expect(never).toHaveTextContent('Not delivered');
  expect(first).toHaveTextContent('From your phoneFrom the phone');
  expect(arrived).toHaveTextContent(/From this browserArrived.* · Delivered$/);
  expect(again).toHaveTextContent('Phone again');
  expect(waits).toHaveTextContent('Waiting for phone');
  expect(
    screen.getByRole('region', { name: 'Notifications' }),
  ).not.toHaveTextContent('From the phone');
});

test('the push box asks the browser not to save its text, as Firefox does to restore a session', () => {
  render(<Shown view={synced()} texts={canPush()} />);
  expect(box()).toHaveAttribute('autocomplete', 'off');
});

test('Enter pushes the exact text, and Shift+Enter starts a new line', async () => {
  const user = userEvent.setup();
  const pushText = vi.fn(async () => {});
  render(<Shown view={synced()} texts={canPush()} pushText={pushText} />);
  expect(push()).toBeDisabled();
  await user.click(box());
  await user.keyboard('{Enter}');
  expect(pushText).not.toHaveBeenCalled();
  await user.keyboard('  first{Shift>}{Enter}{/Shift}second  ');
  expect(pushText).not.toHaveBeenCalled();
  await user.keyboard('{Enter}');
  expect(pushText).toHaveBeenCalledExactlyOnceWith(
    expect.any(String),
    '  first\nsecond  ',
  );
  expect(box()).toHaveValue('');
  expect(box()).toHaveFocus();
});

test('Enter that ends a composition neither pushes nor is swallowed', async () => {
  const user = userEvent.setup();
  const pushText = vi.fn(async () => {});
  render(<Shown view={synced()} texts={canPush()} pushText={pushText} />);
  await user.type(box(), 'にほん');
  for (const composing of [{ isComposing: true }, { keyCode: 229 }]) {
    const event = createEvent.keyDown(box(), { key: 'Enter', ...composing });
    fireEvent(box(), event);
    expect(event.defaultPrevented).toBe(false);
  }
  expect(pushText).not.toHaveBeenCalled();
});

test('the arrow in Push flies until the text has arrived', async () => {
  let arrive = () => {};
  const pushText = () =>
    new Promise<void>((resolve) => {
      arrive = resolve;
    });
  render(<Shown view={synced()} texts={canPush()} pushText={pushText} />);
  const flying = () => push().querySelector('[data-loading="true"]');
  await userEvent.type(box(), 'Milk');
  expect(flying()).toBeNull();

  await userEvent.click(push());
  expect(flying()).not.toBeNull();

  await act(async () => arrive());
  expect(flying()).toBeNull();
});

test('a failed push keeps the text, gives the reason and retries as the same text', async () => {
  const user = userEvent.setup();
  const pushText = vi.fn<(id: string, text: string) => Promise<void>>(
    async () => {},
  );
  pushText.mockRejectedValueOnce(new Error('Receiver unavailable.'));
  render(<Shown view={synced()} texts={canPush()} pushText={pushText} />);
  await user.type(box(), 'Buy milk');
  await user.click(push());
  expect(screen.getByRole('alert')).toHaveTextContent(
    'Couldn’t push the text: Receiver unavailable.',
  );
  expect(box()).toHaveValue('Buy milk');
  await user.click(push());
  expect(pushText.mock.calls[1]).toEqual(pushText.mock.calls[0]);
  expect(screen.queryByRole('alert')).toBeNull();
});

test('refuses a text over the limit with its length', async () => {
  const user = userEvent.setup();
  render(<Shown view={synced()} texts={canPush()} />);
  await user.click(box());
  // Characters, not UTF-16 units.
  await user.paste('😀'.repeat(16_000));
  expect(push()).toBeEnabled();
  await user.paste('x');
  expect(push()).toBeDisabled();
  expect(screen.getByRole('alert')).toHaveTextContent(
    `${(16_001).toLocaleString()} characters. The limit is ${(16_000).toLocaleString()}.`,
  );
});

test('refuses a 21st waiting text, not counting undelivered and delivered ones', async () => {
  const user = userEvent.setup();
  const waiting = Array.from({ length: 19 }, (_, index) => sent(`t${index}`));
  const others = [
    sent('old', { expired: true }),
    sent('done', { delivered: true }),
  ];
  const view = synced();
  const { rerender } = render(
    <Shown view={view} texts={canPush(...waiting, ...others)} />,
  );
  await user.type(box(), 'x');
  expect(push()).toBeEnabled();
  rerender(<Shown view={view} texts={canPush(...waiting, sent('t'))} />);
  expect(push()).toBeDisabled();
  expect(screen.getByRole('alert')).toHaveTextContent(
    '20 texts are already waiting for the phone.',
  );
});

const unsynced: NotificationView[] = [
  { status: 'loading', records: [] },
  { status: 'unavailable', records: [] },
  { status: 'expired', records: [] },
  { status: 'stopped', records: [] },
  { status: 'setup-required', records: [] },
  { status: 'pending', records: [] },
  { status: 'authorization-required', records: [] },
  { status: 'unpaired', records: [] },
];

test.each(unsynced)(
  'while $status, an empty push box goes and one with an unsent text stays with its failure',
  async (view) => {
    const user = userEvent.setup();
    const onUnsent = vi.fn();
    const pairing =
      view.status === 'unpaired'
        ? ({ status: 'unpaired', phoneEnrolled: true } as const)
        : undefined;
    const first = render(<Shown view={synced()} texts={canPush()} />);
    first.rerender(<Shown view={view} pairing={pairing} />);
    expect(screen.queryByRole('textbox')).toBeNull();
    cleanup();

    const pushText = async () => {
      throw new Error('Can’t reach the receiver.');
    };
    const { rerender } = render(
      <Shown
        view={synced()}
        texts={canPush()}
        pushText={pushText}
        onUnsent={onUnsent}
      />,
    );
    await user.type(box(), 'Buy milk');
    await user.keyboard('{Enter}');
    rerender(<Shown view={view} pairing={pairing} onUnsent={onUnsent} />);
    expect(box()).toHaveValue('Buy milk');
    expect(screen.getByRole('alert')).toHaveTextContent(
      'Couldn’t push the text: Can’t reach the receiver.',
    );
    expect(onUnsent).toHaveBeenLastCalledWith(true);
    await user.clear(box());
    expect(screen.queryByRole('textbox')).toBeNull();
    expect(onUnsent).toHaveBeenLastCalledWith(false);
  },
);

test('without the phone’s key there is no push box', () => {
  render(<Shown view={synced()} />);
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(screen.getByRole('region', { name: 'Your phone' })).toBeVisible();
});

test('while mirroring is off, a waiting text says so below the card and can be removed', async () => {
  const user = userEvent.setup();
  const removeText = vi.fn(async () => {});
  render(
    <Shown
      view={{ status: 'stopped', records: [] }}
      texts={{ canPush: false, items: [sent('w')] }}
      removeText={removeText}
    />,
  );
  expect(
    screen.getByRole('heading', { name: 'Mirroring off on the phone' }),
  ).toBeVisible();
  expect(screen.getByRole('listitem')).toHaveTextContent(
    'Waiting · mirroring off on the phone',
  );
  await user.click(screen.getByRole('button', { name: 'Remove pushed text' }));
  expect(removeText).toHaveBeenCalledExactlyOnceWith('w');
});

test('a waiting text says that it is being removed until the receiver has answered', async () => {
  const user = userEvent.setup();
  let refuse = (_error: Error) => {};
  const removeText = () =>
    new Promise<void>((_resolve, reject) => {
      refuse = reject;
    });
  render(
    <Shown
      view={synced()}
      texts={canPush(sent('w'))}
      removeText={removeText}
    />,
  );
  const row = () => screen.getByRole('listitem');
  expect(row()).toHaveTextContent('Waiting for phone');
  await user.click(screen.getByRole('button', { name: 'Remove pushed text' }));
  expect(row()).toHaveTextContent('Removing…');
  expect(row()).not.toHaveTextContent('Waiting for phone');
  await act(async () => refuse(new Error('Receiver unavailable.')));
  expect(row()).toHaveTextContent('Waiting for phone');
});

test('a failed removal says why beside its text', async () => {
  const user = userEvent.setup();
  render(
    <Shown
      view={synced()}
      texts={canPush(sent('w'))}
      removeText={() => Promise.reject(new Error('Receiver unavailable.'))}
    />,
  );
  await user.click(screen.getByRole('button', { name: 'Remove pushed text' }));
  expect(
    within(screen.getByRole('listitem')).getByRole('alert'),
  ).toHaveTextContent('Couldn’t remove the text: Receiver unavailable.');
});

test('dismissing a text from the phone asks the phone for the revision shown', async () => {
  const user = userEvent.setup();
  const onDismiss = vi.fn(async () => {});
  render(
    <Shown
      view={synced(fromPhone('p', 'From the phone'))}
      texts={canPush()}
      onDismiss={onDismiss}
    />,
  );
  await user.click(screen.getByRole('button', { name: 'Dismiss pushed text' }));
  expect(onDismiss).toHaveBeenCalledExactlyOnceWith(
    expect.objectContaining({ id: 'p', revision: 1 }),
  );
});

test('a dismissal the receiver refused gives its reason once the text is back', async () => {
  const user = userEvent.setup();
  let refuse = (_error: Error) => {};
  const onDismiss = () =>
    new Promise<void>((_resolve, reject) => {
      refuse = reject;
    });
  const shown = (...records: NotificationContent[]) => (
    <Shown view={synced(...records)} texts={canPush()} onDismiss={onDismiss} />
  );
  const text = fromPhone('p', 'From the phone');
  const { rerender } = render(shown(text));
  await user.click(screen.getByRole('button', { name: 'Dismiss pushed text' }));
  rerender(shown());
  await act(async () => refuse(new Error('Receiver unavailable.')));
  rerender(shown(text));
  expect(screen.getByRole('alert')).toHaveTextContent(
    'Couldn’t dismiss the text: Receiver unavailable.',
  );
});

test('the focus moves to the next text once one goes, and stays where the owner has moved it', async () => {
  const user = userEvent.setup();
  const all = ['one', 'two', 'three'].map((id, index) =>
    sent(id, { sentAt: now - (3 - index) * 60_000 }),
  );
  let finish = () => {};
  const removeText = () =>
    new Promise<void>((resolve) => {
      finish = resolve;
    });
  const shown = (from: number) => (
    <Shown
      view={synced()}
      texts={canPush(...all.slice(from))}
      removeText={removeText}
    />
  );
  const { rerender } = render(shown(0));
  const gone = async (from: number) => {
    rerender(shown(from));
    await act(async () => finish());
  };
  const buttons = () =>
    screen.queryAllByRole('button', { name: 'Remove pushed text' });
  await user.click(buttons()[0]!);
  await gone(1);
  expect(buttons()[0]).toHaveFocus();
  await user.click(buttons()[0]!);
  await user.type(box(), 'Half a thought');
  await gone(2);
  expect(box()).toHaveFocus();
  // After the last one, the push box.
  await user.click(buttons()[0]!);
  await gone(3);
  expect(box()).toHaveFocus();
});

test('a long text shows six lines until expanded', async () => {
  const user = userEvent.setup();
  const height = vi
    .spyOn(HTMLElement.prototype, 'scrollHeight', 'get')
    .mockReturnValue(400);
  try {
    render(
      <Shown view={synced()} texts={canPush(sent('w', { text: 'Long' }))} />,
    );
    const more = screen.getByRole('button', { name: 'Show more' });
    await user.click(more);
    expect(more).toHaveTextContent('Show less');
  } finally {
    height.mockRestore();
  }
});

test('web links in a text open in a new tab', () => {
  render(
    <Shown
      view={synced()}
      texts={canPush(sent('w', { text: 'Read https://example.com/a.' }))}
    />,
  );
  const link = within(chat()!).getByRole('link');
  expect(link).toHaveAttribute('href', 'https://example.com/a');
  expect(link).toHaveAttribute('target', '_blank');
  expect(link).toHaveAttribute('rel', 'noopener noreferrer');
});

test('checking moves only in the tab that asks the receiver', () => {
  const loading: NotificationView = { status: 'loading', records: [] };
  const { rerender } = render(<Shown view={loading} />);
  const moving = () => document.querySelector('[data-loading="true"]');
  expect(moving()).not.toBeNull();
  rerender(<Shown view={loading} dormant />);
  expect(moving()).toBeNull();
});

test('checking shows no card, and keeps nothing on the page that then disappears', async () => {
  await act(async () => {
    render(
      <Shown
        view={{ status: 'loading', records: [] }}
        texts={{ canPush: false, items: [sent('w')] }}
      />,
    );
  });
  expect(screen.getByRole('button', { name: /^Checking…/ })).toBeVisible();
  expect(screen.queryByRole('heading')).toBeNull();
  expect(chat()).toBeNull();
});
