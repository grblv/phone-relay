// @vitest-environment happy-dom
import { cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { afterEach, expect, test, vi } from 'vitest';
import { NotificationSnapshot } from '../../src/web/NotificationSnapshot';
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
  render(<NotificationSnapshot view={{ status: 'synced', records }} />);
  return screen.getAllByRole('listitem');
};

test('pushed text is listed with the notifications under its own name and mark', () => {
  const [text, chat] = show(notification, pushed('Buy milk'));
  expect(within(text!).getByText('Pushed text')).toBeInTheDocument();
  expect(within(text!).getByText('Buy milk')).toBeInTheDocument();
  expect(within(text!).getByTestId('pushed-icon')).toBeInTheDocument();
  expect(within(text!).queryByText('Unknown app')).not.toBeInTheDocument();
  expect(
    within(text!).getByRole('button', { name: 'Dismiss pushed text' }),
  ).toBeInTheDocument();
  expect(within(chat!).queryByText('Pushed text')).not.toBeInTheDocument();
  expect(within(chat!).queryByTestId('pushed-icon')).not.toBeInTheDocument();
});

test('with only pushed texts for other browsers the list is empty', () => {
  const other = { ...pushed(''), otherBrowser: true };
  render(
    <NotificationSnapshot view={{ status: 'synced', records: [other] }} />,
  );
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
