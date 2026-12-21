// @vitest-environment happy-dom
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { useState } from 'react';
import { afterEach, expect, test, vi } from 'vitest';
import { NotificationSnapshot } from '../../src/web/NotificationSnapshot';
import type { NotificationView } from '../../src/web/mirroringViews';
import type {
  NotificationContent,
  WaitingDismissal,
} from '../../src/tailnet/contracts';

afterEach(() => {
  cleanup();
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
  dismissable: true,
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

/** A dashboard whose dismissals the receiver lists at once, as the tab's own do. */
function Dashboard({
  records,
  dismissed = vi.fn(),
}: {
  records: NotificationContent[];
  dismissed?: (record: WaitingDismissal) => void;
}) {
  const [dismissals, setDismissals] = useState<WaitingDismissal[]>([]);
  return (
    <NotificationSnapshot
      view={synced(...records)}
      dismissals={dismissals}
      onDismiss={async ({ id, revision }) => {
        const dismissal = { record: id, revision };
        setDismissals((before) => [...before, dismissal]);
        dismissed(dismissal);
      }}
    />
  );
}

test('only an item the phone can dismiss offers Dismiss', () => {
  render(
    <NotificationSnapshot
      view={synced(item('a'), item('b', { dismissable: false }))}
    />,
  );
  expect(dismiss('Title a')).toBeInTheDocument();
  expect(
    screen.queryByRole('button', { name: 'Dismiss Title b' }),
  ).not.toBeInTheDocument();
  expect(
    screen.getByRole('button', { name: 'Copy Title b' }),
  ).toBeInTheDocument();
  // A phone build that can't dismiss marks nothing.
  cleanup();
  render(
    <NotificationSnapshot
      view={synced(item('a', { dismissable: undefined }))}
    />,
  );
  expect(screen.queryByRole('button', { name: /Dismiss/ })).toBeNull();
});

test('dismissing asks the phone for the revision the owner saw, and the row goes at once', async () => {
  const user = userEvent.setup();
  const dismissed = vi.fn();
  render(
    <Dashboard
      records={[item('a', { revision: 7 }), item('b')]}
      dismissed={dismissed}
    />,
  );
  await user.click(dismiss('Title a'));
  expect(dismissed).toHaveBeenCalledExactlyOnceWith({
    record: 'opaque-a',
    revision: 7,
  });
  expect(titles()).toEqual(['Title b']);
});

test('an item the phone published anew is listed again', () => {
  render(
    <NotificationSnapshot
      view={synced(item('a', { revision: 2 }), item('b'))}
      dismissals={[
        { record: 'opaque-a', revision: 1 },
        { record: 'opaque-b', revision: 1 },
      ]}
    />,
  );
  expect(titles()).toEqual(['Title a']);
});

test('dismissing from the keyboard moves on to the next item, then the previous one', async () => {
  const user = userEvent.setup();
  render(<Dashboard records={[item('a'), item('b'), item('c')]} />);
  dismiss('Title b').focus();
  await user.keyboard('{Enter}');
  expect(dismiss('Title c')).toHaveFocus();
  await user.keyboard('{Enter}');
  expect(dismiss('Title a')).toHaveFocus();
});

test('a failed dismissal says why', async () => {
  const user = userEvent.setup();
  render(
    <NotificationSnapshot
      view={synced(item('a'))}
      onDismiss={() =>
        Promise.reject(new Error('200 dismissals already wait for the phone.'))
      }
    />,
  );
  await user.click(dismiss('Title a'));
  expect(await screen.findByRole('alert')).toHaveTextContent(
    'Couldn’t dismiss Title a: 200 dismissals already wait for the phone.',
  );
});

test('nothing is hidden in this browser alone: no count, no Restore, and old marks are deleted', async () => {
  localStorage.setItem(
    'phone-relay-dismissed-items',
    JSON.stringify({ installation: 'phone', marks: ['opaque-a:1'] }),
  );
  const user = userEvent.setup();
  render(<Dashboard records={[item('a'), item('b')]} />);
  expect(titles()).toEqual(['Title a', 'Title b']);
  expect(localStorage.getItem('phone-relay-dismissed-items')).toBeNull();
  await user.click(dismiss('Title a'));
  expect(screen.queryByText(/dismissed/)).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: 'Restore' })).toBeNull();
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
