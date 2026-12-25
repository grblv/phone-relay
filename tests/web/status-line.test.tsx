// @vitest-environment happy-dom
import { readFileSync } from 'node:fs';
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { afterEach, expect, test, vi } from 'vitest';
import {
  StatusAnnouncement,
  StatusLine as Line,
  tones,
  useSince,
  type Status,
  type Tone,
} from '../../src/web/StatusLine';

function StatusLine({ status }: { status: Status }) {
  return (
    <>
      <StatusAnnouncement status={status} />
      <Line status={status} since={useSince(status)} />
    </>
  );
}

const details = { reason: 'Why' };
const openDetails = () =>
  fireEvent.click(screen.getByRole('button', { name: /details$/ }));

afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

const spoken: Record<Tone, string> = {
  ok: 'OK',
  waiting: 'Waiting',
  action: 'Action needed',
  failed: 'Failed',
  off: 'Off',
};

test('each tone shows its own icon and says its name with the headline', () => {
  expect(tones).toEqual(['ok', 'waiting', 'action', 'failed', 'off']);
  for (const tone of tones) {
    const { container, unmount } = render(
      <StatusLine status={{ headline: 'Synced', tone, details }} />,
    );
    const live = screen.getByRole('status');
    expect(live).toHaveTextContent(`${spoken[tone]}: Synced`);
    expect(live).toHaveAttribute('aria-live', 'polite');
    const icon = container.querySelector(`svg[data-tone="${tone}"]`);
    expect(icon).not.toBeNull();
    expect(icon).toHaveAttribute('aria-hidden', 'true');
    unmount();
  }
});

test('only a loading status moves, and it is still announced as waiting', () => {
  const status: Status = { headline: 'Checking…', tone: 'waiting', details };
  const { container, rerender } = render(
    <StatusLine status={{ ...status, loading: true }} />,
  );
  const moving = () =>
    container.querySelector('svg[data-tone="waiting"][data-loading="true"]');
  expect(moving()).not.toBeNull();
  expect(screen.getByRole('status')).toHaveTextContent('Waiting: Checking…');

  rerender(<StatusLine status={status} />);
  expect(moving()).toBeNull();
});

test('a changed headline or tone restarts the change time and a repeat keeps it', () => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date('2026-11-27T10:00:00Z'));
  const { rerender, container } = render(
    <StatusLine status={{ headline: 'Syncing…', tone: 'waiting', details }} />,
  );
  openDetails();
  const changed = () =>
    container.querySelector('time')?.getAttribute('dateTime');
  expect(changed()).toBe('2026-11-27T10:00:00.000Z');

  vi.setSystemTime(new Date('2026-11-27T10:05:00Z'));
  rerender(
    <StatusLine status={{ headline: 'Syncing…', tone: 'waiting', details }} />,
  );
  expect(changed()).toBe('2026-11-27T10:00:00.000Z');

  rerender(<StatusLine status={{ headline: 'Synced', tone: 'ok', details }} />);
  expect(changed()).toBe('2026-11-27T10:05:00.000Z');

  vi.setSystemTime(new Date('2026-11-27T10:07:00Z'));
  rerender(
    <StatusLine status={{ headline: 'Synced', tone: 'failed', details }} />,
  );
  expect(changed()).toBe('2026-11-27T10:07:00.000Z');
});

test('details open and close and run their one action', async () => {
  const user = userEvent.setup();
  const run = vi.fn();
  render(
    <StatusLine
      status={{
        headline: 'Pair this browser',
        tone: 'action',
        details: {
          reason: 'This browser has no pairing with the phone yet.',
          action: { label: 'Show pairing code', run },
        },
      }}
    />,
  );
  const toggle = screen.getByRole('button', { name: /details$/ });
  expect(toggle).toHaveAttribute('aria-expanded', 'false');
  expect(
    screen.queryByText('This browser has no pairing with the phone yet.'),
  ).toBeNull();

  await user.click(toggle);
  expect(toggle).toHaveAttribute('aria-expanded', 'true');
  expect(
    screen.getByText('This browser has no pairing with the phone yet.'),
  ).toBeVisible();
  await user.click(screen.getByRole('button', { name: 'Show pairing code' }));
  expect(run).toHaveBeenCalledOnce();

  await user.click(toggle);
  expect(toggle).toHaveAttribute('aria-expanded', 'false');
  expect(
    screen.queryByText('This browser has no pairing with the phone yet.'),
  ).toBeNull();
});

test('details are keyboard-operable', async () => {
  const user = userEvent.setup();
  render(
    <StatusLine
      status={{
        headline: 'Out of date · no sync in 24 h',
        tone: 'failed',
        details: { reason: 'No successful phone sync within 24 hours.' },
      }}
    />,
  );
  await user.tab();
  expect(screen.getByRole('button', { name: /details$/ })).toHaveFocus();
  await user.keyboard('{Enter}');
  expect(
    screen.getByText('No successful phone sync within 24 hours.'),
  ).toBeVisible();
});

test('the change time keeps counting while the status stays the same', () => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date('2026-11-27T10:00:00Z'));
  render(<StatusLine status={{ headline: 'Synced', tone: 'ok', details }} />);
  openDetails();
  expect(screen.getByText(/Changed < 1m ago/)).toBeInTheDocument();
  act(() => vi.advanceTimersByTime(3 * 60_000));
  expect(screen.getByText(/Changed 3m ago/)).toBeInTheDocument();
});

// WCAG relative luminance and contrast ratio.
function luminance(hex: string) {
  const channel = (start: number) => {
    const value = parseInt(hex.slice(start, start + 2), 16) / 255;
    return value <= 0.03928 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
  };
  return 0.2126 * channel(1) + 0.7152 * channel(3) + 0.0722 * channel(5);
}

function contrast(a: string, b: string) {
  const [first, second] = [luminance(a), luminance(b)];
  return (Math.max(first, second) + 0.05) / (Math.min(first, second) + 0.05);
}

test('every text pair passes 4.5:1 in light and dark mode', () => {
  const css = readFileSync('src/web/theme.css', 'utf8');
  const token = (name: string) => {
    const match = new RegExp(
      `--${name}:\\s*light-dark\\((#[0-9a-f]{6}),\\s*(#[0-9a-f]{6})\\)`,
      'i',
    ).exec(css);
    expect(match, `--${name} is light-dark() of two colours`).not.toBeNull();
    return [match?.[1] ?? '', match?.[2] ?? ''] as const;
  };
  for (const [text, surfaces] of Object.entries({
    foreground: ['background', 'surface', 'well', 'error-surface'],
    'muted-foreground': ['background', 'surface', 'well', 'error-surface'],
    primary: ['background', 'surface'],
    'primary-foreground': ['primary'],
    'soft-foreground': ['soft'],
    error: ['background', 'surface', 'error-surface'],
  }))
    for (const surface of surfaces)
      for (const mode of [0, 1] as const)
        expect(
          contrast(token(text)[mode], token(surface)[mode]),
          `${text} on ${surface}, ${mode ? 'dark' : 'light'}`,
        ).toBeGreaterThanOrEqual(4.5);
});
