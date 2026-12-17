// @vitest-environment happy-dom
import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { NotificationSnapshot } from '../../src/web/NotificationSnapshot';
import type { NotificationView } from '../../src/web/mirroringViews';
import type { NotificationContent } from '../../src/tailnet/contracts';

beforeEach(() => localStorage.clear());
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  localStorage.clear();
});

/** Listed newest first, so `a` comes before `b` and `b` before `c`. */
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
  id: `opaque-${id}`,
  appName: 'Chat',
  title: `Title ${id}`,
  body: `Body ${id}`,
  notificationTime: 1_000 - id.charCodeAt(0),
  truncated: false,
  ...changes,
});
const synced = (...records: NotificationContent[]): NotificationView => ({
  status: 'synced',
  records,
});
const titles = () =>
  screen.queryAllByRole('heading').map(({ textContent }) => textContent);
const dismiss = (title: string) =>
  screen.getByRole('button', { name: `Dismiss ${title}` });

test('a dismissed item leaves the list and stays away after a reload', async () => {
  const user = userEvent.setup();
  const { unmount } = render(
    <NotificationSnapshot view={synced(item('a'), item('b'))} />,
  );
  await user.click(dismiss('Title a'));
  expect(titles()).toEqual(['Title b']);
  unmount();
  render(<NotificationSnapshot view={synced(item('a'), item('b'))} />);
  expect(titles()).toEqual(['Title b']);
});

test('the list says how many items are dismissed only while some are, and Restore brings them back', async () => {
  const user = userEvent.setup();
  render(<NotificationSnapshot view={synced(item('a'), item('b'))} />);
  expect(screen.queryByText(/dismissed/)).not.toBeInTheDocument();
  expect(
    screen.queryByRole('button', { name: 'Restore' }),
  ).not.toBeInTheDocument();
  await user.click(dismiss('Title a'));
  await user.click(dismiss('Title b'));
  expect(titles()).toEqual([]);
  expect(screen.getByText(/2 dismissed/)).toBeInTheDocument();
  // The phone still has notifications, so the list must not claim there are none.
  expect(screen.queryByText('No notifications')).not.toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: 'Restore' }));
  expect(titles()).toEqual(['Title a', 'Title b']);
  expect(screen.queryByText(/dismissed/)).not.toBeInTheDocument();
});

test('an item the phone removed no longer counts as dismissed and loses its mark', async () => {
  const user = userEvent.setup();
  const { rerender } = render(
    <NotificationSnapshot view={synced(item('a'), item('b'), item('c'))} />,
  );
  await user.click(dismiss('Title a'));
  rerender(<NotificationSnapshot view={synced(item('b'), item('c'))} />);
  expect(screen.queryByText(/dismissed/)).not.toBeInTheDocument();
  await user.click(dismiss('Title b'));
  expect(screen.getByText(/1 dismissed/)).toBeInTheDocument();
  expect(JSON.stringify(localStorage)).not.toContain('opaque-a');
});

test('dismissing from the keyboard moves on to the next item, then the previous one, then Restore', async () => {
  const user = userEvent.setup();
  render(
    <NotificationSnapshot view={synced(item('a'), item('b'), item('c'))} />,
  );
  dismiss('Title b').focus();
  await user.keyboard('{Enter}');
  expect(dismiss('Title c')).toHaveFocus();
  await user.keyboard('{Enter}');
  expect(dismiss('Title a')).toHaveFocus();
  await user.keyboard('{Enter}');
  expect(screen.getByRole('button', { name: 'Restore' })).toHaveFocus();
  await user.keyboard('{Enter}');
  expect(dismiss('Title a')).toHaveFocus();
});

test('dismissing stores no notification text', async () => {
  const user = userEvent.setup();
  render(<NotificationSnapshot view={synced(item('a'))} />);
  await user.click(dismiss('Title a'));
  expect(JSON.stringify(localStorage)).not.toMatch(/Title|Body|Chat/);
});

test('a browser that is no longer paired forgets what it dismissed', async () => {
  const user = userEvent.setup();
  const { rerender } = render(
    <NotificationSnapshot view={synced(item('a'))} />,
  );
  await user.click(dismiss('Title a'));
  rerender(<NotificationSnapshot view={{ status: 'loading', records: [] }} />);
  expect(localStorage).toHaveLength(1);
  rerender(<NotificationSnapshot view={{ status: 'unpaired', records: [] }} />);
  expect(localStorage).toHaveLength(0);
  rerender(<NotificationSnapshot view={synced(item('a'))} />);
  expect(titles()).toEqual(['Title a']);
});

test('dismissing works for the life of the page when storage is blocked', async () => {
  const user = userEvent.setup();
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('blocked', 'SecurityError');
  });
  const { rerender } = render(
    <NotificationSnapshot view={synced(item('a'), item('b'))} />,
  );
  await user.click(dismiss('Title a'));
  rerender(<NotificationSnapshot view={synced(item('a'), item('b'))} />);
  expect(titles()).toEqual(['Title b']);
});

test('another tab of this browser follows along', async () => {
  const user = userEvent.setup();
  render(<NotificationSnapshot view={synced(item('a'), item('b'))} />);
  await user.click(dismiss('Title a'));
  localStorage.clear();
  act(() => {
    window.dispatchEvent(new StorageEvent('storage', { key: null }));
  });
  expect(titles()).toEqual(['Title a', 'Title b']);
});

test('the Copy and Dismiss icon buttons name themselves in a tooltip', async () => {
  const user = userEvent.setup();
  render(<NotificationSnapshot view={synced(item('a'))} />);
  await user.hover(screen.getByRole('button', { name: 'Copy Title a' }));
  expect(await screen.findByRole('tooltip')).toHaveTextContent('Copy');
  await user.hover(dismiss('Title a'));
  await waitFor(() =>
    expect(screen.getByRole('tooltip')).toHaveTextContent('Dismiss'),
  );
});
