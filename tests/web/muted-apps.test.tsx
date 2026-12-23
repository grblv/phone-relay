// @vitest-environment happy-dom
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { useState } from 'react';
import { afterEach, expect, test, vi } from 'vitest';
import { Shown } from './shown';
import type { NotificationView } from '../../src/web/mirroringViews';
import type { NotificationContent } from '../../src/tailnet/contracts';

afterEach(cleanup);

/** Listed newest first, so `a` comes before `b` and `b` before `c`. */
const item = (
  id: string,
  app: string,
  changes: Partial<NotificationContent> = {},
): NotificationContent => ({
  protocol: 'phone-relay-pairing/1',
  owner: 'owner',
  origin: 'https://test.example.ts.net',
  installation: 'phone',
  epoch: 1,
  revision: 1,
  id,
  appName: app,
  appId: `id-of-${app}`,
  title: `Title ${id}`,
  body: `Body ${id}`,
  notificationTime: 1_000 - id.charCodeAt(0),
  truncated: false,
  dismissable: true,
  ...changes,
});
const synced = (...records: NotificationContent[]): NotificationView => ({
  status: 'synced',
  records,
  canMute: true,
});
const titles = () =>
  screen
    // The list is hidden from assistive technology behind the question.
    .queryAllByRole('heading', { level: 3, hidden: true })
    .map((it) => it.textContent);
const mutes = (app: string) =>
  screen.queryAllByRole('button', { name: `Mute ${app}` });
const dialog = () => screen.queryByRole('dialog');

/** A dashboard whose mutes wait at the receiver, as the tab's own do. */
function Dashboard({
  records,
  muted = vi.fn(),
}: {
  records: NotificationContent[];
  muted?: (appId: string) => void;
}) {
  const [waiting, setWaiting] = useState<string[]>([]);
  return (
    <Shown
      view={synced(...records)}
      mutes={waiting}
      onMute={async (appId) => {
        setWaiting((before) => [...before, appId]);
        muted(appId);
      }}
    />
  );
}

test('every notification that names its app offers Mute, once the phone can do it', () => {
  const records = [
    item('a', 'Chat'),
    item('b', 'Music', { dismissable: false }),
    item('c', 'Old', { appId: undefined }),
    item('d', '', { appId: '', pushedText: true, body: 'A pushed text' }),
  ];
  const { rerender } = render(<Shown view={synced(...records)} />);
  expect(
    screen
      .getAllByRole('button', { name: /^Mute/ })
      .map((button) => button.getAttribute('aria-label')),
  ).toEqual(['Mute Chat', 'Mute Music']);
  rerender(<Shown view={{ ...synced(...records), canMute: false }} />);
  expect(screen.queryByRole('button', { name: /^Mute/ })).toBeNull();
});

test('muting asks first, then every notification of that app goes and the others stay', async () => {
  const user = userEvent.setup();
  const muted = vi.fn();
  const summary = { groupId: 'group', groupSummary: true };
  const records = [
    item('a', 'Chat'),
    item('b', 'Mail'),
    item('c', 'Chat', { dismissable: false }),
    item('d', 'Chat', summary),
  ];
  const { rerender } = render(<Dashboard records={records} muted={muted} />);
  await user.click(mutes('Chat')[0]!);
  expect(dialog()).toHaveAccessibleName('Mute Chat?');
  expect(dialog()).toHaveAccessibleDescription(
    'You can turn it back on in Select apps on the phone.',
  );
  expect(muted).not.toHaveBeenCalled();
  expect(titles()).toHaveLength(4);

  await user.click(screen.getByRole('button', { name: 'Mute' }));
  expect(dialog()).toBeNull();
  expect(muted).toHaveBeenCalledExactlyOnceWith('id-of-Chat');
  expect(titles()).toEqual(['Title b']);
  rerender(
    <Dashboard records={[item('A', 'Chat'), ...records]} muted={muted} />,
  );
  expect(titles()).toEqual(['Title b']);
});

test('Cancel and Escape mute nothing and go back to the button', async () => {
  const user = userEvent.setup();
  const muted = vi.fn();
  render(
    <Dashboard
      records={[item('a', 'Mail'), item('b', 'Chat')]}
      muted={muted}
    />,
  );
  for (const leave of [
    () => user.click(screen.getByRole('button', { name: 'Cancel' })),
    () => user.keyboard('{Escape}'),
  ]) {
    mutes('Chat')[0]!.focus();
    await user.keyboard('{Enter}');
    expect(dialog()).toBeInTheDocument();
    await leave();
    expect(dialog()).toBeNull();
    await waitFor(() => expect(mutes('Chat')[0]).toHaveFocus());
  }
  expect(muted).not.toHaveBeenCalled();
  expect(titles()).toHaveLength(2);
});

test('the question stays when its notification goes, and still mutes the app', async () => {
  const user = userEvent.setup();
  const muted = vi.fn();
  const { rerender } = render(
    <Dashboard records={[item('a', 'Chat')]} muted={muted} />,
  );
  await user.click(mutes('Chat')[0]!);
  rerender(<Dashboard records={[]} muted={muted} />);
  expect(dialog()).toHaveAccessibleName('Mute Chat?');
  await user.click(screen.getByRole('button', { name: 'Mute' }));
  expect(muted).toHaveBeenCalledExactlyOnceWith('id-of-Chat');
});

test('muting moves on to the next notification that stays, then the previous one', async () => {
  const user = userEvent.setup();
  render(
    <Dashboard
      records={[
        item('a', 'Mail'),
        item('b', 'Chat'),
        item('c', 'Chat'),
        item('d', 'Music', { dismissable: false }),
      ]}
    />,
  );
  mutes('Chat')[1]!.focus();
  await user.keyboard('{Enter}');
  screen.getByRole('button', { name: 'Mute' }).focus();
  await user.keyboard('{Enter}');
  const music = screen.getByText('Title d').closest('li');
  await waitFor(() => expect(music).toContainElement(focused()));
  mutes('Music')[0]!.focus();
  await user.keyboard('{Enter}');
  screen.getByRole('button', { name: 'Mute' }).focus();
  await user.keyboard('{Enter}');
  await waitFor(() =>
    expect(
      screen.getByRole('button', { name: 'Dismiss Title a' }),
    ).toHaveFocus(),
  );
});
const focused = () => document.activeElement as HTMLElement;

test('a mute that can’t be sent says why', async () => {
  const user = userEvent.setup();
  render(
    <Shown
      view={synced(item('a', 'Chat'))}
      onMute={() =>
        Promise.reject(new Error('200 mutes already wait for the phone.'))
      }
    />,
  );
  await user.click(mutes('Chat')[0]!);
  await user.click(screen.getByRole('button', { name: 'Mute' }));
  expect(await screen.findByRole('alert')).toHaveTextContent(
    'Couldn’t mute Chat: 200 mutes already wait for the phone.',
  );
  expect(titles()).toEqual(['Title a']);
});

test('the reason still shows when the list has gone meanwhile', async () => {
  const user = userEvent.setup();
  const onMute = () => Promise.reject(new Error('Can’t reach the receiver.'));
  const { rerender } = render(
    <Shown view={synced(item('a', 'Chat'))} onMute={onMute} />,
  );
  await user.click(mutes('Chat')[0]!);
  rerender(
    <Shown view={{ status: 'unavailable', records: [] }} onMute={onMute} />,
  );
  await user.click(screen.getByRole('button', { name: 'Mute' }));
  expect(
    await screen.findByText('Couldn’t mute Chat: Can’t reach the receiver.'),
  ).toBeVisible();
});

test('the Mute button names the app in a tooltip', async () => {
  const user = userEvent.setup();
  render(<Shown view={synced(item('a', 'Chat'))} />);
  await user.hover(mutes('Chat')[0]!);
  expect(await screen.findByRole('tooltip')).toHaveTextContent('Mute Chat');
});
