// @vitest-environment happy-dom
import { act, cleanup, render } from '@testing-library/react';
import '@testing-library/jest-dom/vitest';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { RelativeTime } from '../../src/web/RelativeTime';

const initialTime = 1_798_358_400_000;

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout'] });
  vi.setSystemTime(initialTime);
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

const time = () => document.querySelector<HTMLTimeElement>('time')!;
const advance = (milliseconds: number) =>
  act(async () => vi.advanceTimersByTimeAsync(milliseconds));
const tooltipOf = (element: Element) =>
  document.getElementById(element.getAttribute('aria-describedby')!);

test.each([
  [59_999, 'Changed < 1m ago'],
  [60_000, 'Changed 1m ago'],
  [36 * 60_000, 'Changed 36m ago'],
  [3_599_999, 'Changed 59m ago'],
  [5 * 60_000, 'Changed 5m ago'],
  [6 * 60_000 - 1, 'Changed 5m ago'],
  [3_600_000, 'Changed 1h ago'],
  [24 * 3_600_000 - 1, 'Changed 23h ago'],
  [24 * 3_600_000, 'Changed 1d ago'],
  [7 * 24 * 3_600_000 - 1, 'Changed 6d ago'],
  [7 * 24 * 3_600_000, 'Changed 1w ago'],
  [60 * 24 * 3_600_000, 'Changed 8w ago'],
  [-60_000, 'Changed < 1m ago'],
])('an age of %i ms reads %s', (age, expected) => {
  render(<RelativeTime timestamp={initialTime - age} label="Changed" />);
  expect(time().textContent).toBe(expected);
});

test('the age advances at minute boundaries of the timestamp', async () => {
  render(<RelativeTime timestamp={initialTime - 2000} label="Changed" />);
  await advance(57_999);
  expect(time().textContent).toBe('Changed < 1m ago');
  await advance(1);
  expect(time().textContent).toBe('Changed 1m ago');
  await advance(59 * 60_000);
  expect(time().textContent).toBe('Changed 1h ago');
});

test('a future timestamp stays under a minute until one whole minute has passed it', async () => {
  render(<RelativeTime timestamp={initialTime + 90_000} label="Changed" />);
  await advance(149_999);
  expect(time().textContent).toBe('Changed < 1m ago');
  await advance(1);
  expect(time().textContent).toBe('Changed 1m ago');
});

test.each(['focus', 'visibilitychange'])(
  'the age catches up on %s after timers were suspended',
  async (event) => {
    render(<RelativeTime timestamp={initialTime} label="Changed" />);
    vi.setSystemTime(initialTime + 96 * 60_000);
    await act(async () => {
      (event === 'focus' ? window : document).dispatchEvent(new Event(event));
    });
    expect(time().textContent).toBe('Changed 1h ago');
  },
);

test('a new timestamp recalculates the age from that timestamp', async () => {
  const { rerender } = render(
    <RelativeTime timestamp={initialTime - 96 * 60_000} label="Changed" />,
  );
  expect(time().textContent).toBe('Changed 1h ago');
  rerender(<RelativeTime timestamp={initialTime} label="Changed" />);
  expect(time().textContent).toBe('Changed < 1m ago');
  await advance(60_000);
  expect(time().textContent).toBe('Changed 1m ago');
});

test('keyboard focus shows the exact locale date, time and timezone, which Escape dismisses until the next focus', async () => {
  render(<RelativeTime timestamp={initialTime - 2000} label="Changed" />);
  const element = time();
  expect(element.tabIndex).toBe(0);
  expect(element.dateTime).toBe(new Date(initialTime - 2000).toISOString());
  await act(async () => element.focus());
  expect(tooltipOf(element)?.getAttribute('role')).toBe('tooltip');
  const shown = tooltipOf(element)?.textContent;
  expect(shown).toContain(new Date(initialTime - 2000).toLocaleDateString());
  expect(shown).toMatch(/:59:58 .*[A-Z]{3,5}([+-][\d:]+)?$/);
  await act(async () => {
    element.dispatchEvent(
      new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }),
    );
  });
  expect(document.querySelector('[role="tooltip"]')).toBeNull();
  await act(async () => {
    element.blur();
    element.focus();
  });
  expect(tooltipOf(element)?.getAttribute('role')).toBe('tooltip');
});
