// @vitest-environment happy-dom
import { cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { afterEach, expect, test, vi } from 'vitest';
import { Shown } from './shown';
import { LinkedText } from '../../src/web/PushedText';
import type { NotificationContent } from '../../src/tailnet/contracts';

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  localStorage.clear();
});

const notification: NotificationContent = {
  protocol: 'phone-relay-pairing/1',
  owner: 'owner',
  origin: 'https://test.example.ts.net',
  installation: 'phone',
  epoch: 1,
  revision: 1,
  id: 'notification',
  appName: 'Chat',
  title: 'Alice',
  body: 'See https://example.com/from-a-notification',
  notificationTime: 1_000,
  truncated: false,
};
const pushed = (body: string): NotificationContent => ({
  ...notification,
  id: 'pushed',
  appName: '',
  title: '',
  body,
  notificationTime: 2_000,
  pushedText: true,
  dismissable: true,
});
const show = (...records: NotificationContent[]) => {
  render(<Shown view={{ status: 'synced', records }} />);
  return screen.getAllByRole('listitem');
};

test('with only pushed texts for other browsers the list is empty', () => {
  const other = { ...pushed(''), otherBrowser: true };
  render(<Shown view={{ status: 'synced', records: [other] }} />);
  expect(screen.getByText('No notifications')).toBeVisible();
  expect(screen.queryByRole('listitem')).toBeNull();
});

test('Copy copies the exact pushed text', async () => {
  const user = userEvent.setup();
  const exact = '  line one\n\tline two  ';
  const [text] = show(pushed(exact));
  await user.click(
    within(text!).getByRole('button', { name: 'Copy pushed text' }),
  );
  expect(await navigator.clipboard.readText()).toBe(exact);
  expect(
    await within(text!).findByRole('button', { name: 'Copied' }),
  ).toBeInTheDocument();
});

test('a notification without text has no Copy', () => {
  const [blank] = show({ ...notification, title: '', body: '' });
  expect(
    within(blank!).queryByRole('button', { name: /^Copy/ }),
  ).not.toBeInTheDocument();
});

test('a refused copy gives the browser’s reason', async () => {
  const user = userEvent.setup();
  vi.spyOn(navigator.clipboard, 'writeText').mockRejectedValue(
    new DOMException('Write permission denied.', 'NotAllowedError'),
  );
  const [text] = show(pushed('Buy milk'));
  await user.click(within(text!).getByRole('button', { name: /^Copy/ }));
  expect(await within(text!).findByRole('alert')).toHaveTextContent(
    'Couldn’t copy: Write permission denied.',
  );
});

test('web links in pushed text open in a new tab, and the text around them is unchanged', () => {
  const body =
    'Read https://example.com/a?b=1#c, (http://example.org/x_(y)) or https://example.net.';
  const [text] = show(pushed(body));
  const links = within(text!).getAllByRole('link');
  expect(links.map((link) => link.getAttribute('href'))).toEqual([
    'https://example.com/a?b=1#c',
    'http://example.org/x_(y)',
    'https://example.net',
  ]);
  for (const link of links) {
    expect(link).toHaveAttribute('target', '_blank');
    expect(link).toHaveAttribute('rel', 'noopener noreferrer');
  }
  expect(text).toHaveTextContent(body);
});

test.each([
  ['“https://example.com/a”, he said', ['https://example.com/a']],
  ['‘https://example.com/a’', ['https://example.com/a']],
  ['https://example.com/a… and more', ['https://example.com/a']],
  [
    'https://example.com/a,https://example.org/b',
    ['https://example.com/a', 'https://example.org/b'],
  ],
  ['https://example.com/a,b', ['https://example.com/a,b']],
  ['(https://example.com/x_(y)_[z])', ['https://example.com/x_(y)_[z]']],
])('a link in %s leaves out what is around it', (body, expected) => {
  const [text] = show(pushed(body));
  const links = within(text!).getAllByRole('link');
  expect(links.map((link) => link.getAttribute('href'))).toEqual(expected);
  expect(text).toHaveTextContent(body);
});

test.each([
  ['closing', ')'.repeat(16_000)],
  ['paired', '('.repeat(8_000) + ')'.repeat(8_000)],
  ['closing, then a letter', `${')'.repeat(16_000)}a`],
])('finding links in 16,000 %s brackets takes no time', (_, brackets) => {
  const startedAt = performance.now();
  LinkedText({ text: `https://example.com/${brackets}` });
  expect(performance.now() - startedAt).toBeLessThan(50);
});

test.each([
  ['a user name', 'https://www.bank.com@evil.example/login'],
  [
    'a user name after extra slashes',
    'https:///www.bank.com@evil.example/login',
  ],
  ['a user name and password', 'https://www.bank.com:443@evil.example/'],
  ['a backslash', 'https://evil.example\\.bank.com/'],
  ['a right-to-left override', 'https://evil.example/\u202emoc.knab'],
  ['a right-to-left mark', 'https://evil.example/\u200fmoc.knab'],
  ['an isolate', 'https://evil.example/\u2067moc.knab'],
])('an address that %s can disguise stays plain text', (_, address) => {
  const [text] = show(pushed(`See ${address} now`));
  expect(within(text!).queryByRole('link')).not.toBeInTheDocument();
  expect(text!.textContent).toContain(address);
});

test('an @ or a colon later in an address still makes a link', () => {
  const body = 'https://example.com/@ana?at=a@b.example#x:y';
  const [text] = show(pushed(body));
  expect(within(text!).getByRole('link')).toHaveAttribute('href', body);
});

test('text before a link can’t reverse how its address reads', () => {
  const [text] = show(pushed('\u202ehttps://evil.example/moc.knab.www'));
  expect(within(text!).getByRole('link')).toHaveStyle({
    unicodeBidi: 'isolate',
  });
});

// Mail senders pad a short preview, so that the rest of the mail stays out of it.
test.each([
  ['line breaks', '\n'.repeat(12)],
  ['no-break spaces', ' \u00a0'.repeat(300)],
  ['invisible joiners', ' \u034f \u200c \u00a0'.repeat(150)],
  ['figure spaces and soft hyphens', ' \u2007\u00ad'.repeat(300)],
])('%s after the last word are not shown', (_, padding) => {
  const items = show(
    { ...notification, body: `A converted\n\nschool${padding}` },
    pushed(`A converted\n\nschool${padding}`),
  );
  expect(items).toHaveLength(2);
  for (const item of items)
    expect(within(item).getByRole('paragraph').textContent).toBe(
      'A converted\n\nschool',
    );
});

test('looking for a blank end in 16,000 blanks takes no time', () => {
  const startedAt = performance.now();
  LinkedText({ text: `${' '.repeat(16_000)}a` });
  LinkedText({ text: ' \u034f'.repeat(8_000) });
  expect(performance.now() - startedAt).toBeLessThan(50);
});

test('an emoji at the end of a text keeps the invisible character that colours it', () => {
  const [text] = show(pushed('Thanks \u2764\ufe0f \u034f '));
  expect(within(text!).getByRole('paragraph').textContent).toBe(
    'Thanks \u2764\ufe0f',
  );
});

test('web links in a notification open in a new tab too', () => {
  const [chat] = show(notification);
  const link = within(chat!).getByRole('link');
  expect(link).toHaveAttribute(
    'href',
    'https://example.com/from-a-notification',
  );
  expect(link).toHaveAttribute('target', '_blank');
  expect(link).toHaveAttribute('rel', 'noopener noreferrer');
});

test('other schemes and bare domains stay plain text', () => {
  const [text] = show(
    pushed(
      'javascript:alert(1) data:text/html,x file:///etc/passwd https:// www.example.com bit.ly/abc',
    ),
  );
  expect(within(text!).queryByRole('link')).not.toBeInTheDocument();
});
