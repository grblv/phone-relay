// @vitest-environment happy-dom
import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { afterEach, expect, test, vi } from 'vitest';
import {
  MirroringPairing,
  PairingSettings,
} from '../../src/web/MirroringPairing';
import type {
  MirroringLifetime,
  MirroringView,
} from '../../src/web/mirroringLifetime';
import type { PairingView } from '../../src/web/mirroringViews';

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

/** A lifetime that holds one view; pairing checks and forgetting do nothing. */
function owner(pairing: PairingView): MirroringLifetime {
  const view: MirroringView = {
    pairing,
    notifications: { status: 'synced', records: [], acceptedAt: 1000 },
    texts: { canPush: false, items: [] },
    dismissals: [],
    mutes: [],
  };
  return {
    subscribe: () => () => {},
    getSnapshot: () => view,
    check: async () => {},
    forget: async () => ({}),
  } as unknown as MirroringLifetime;
}

test('Settings’ browser pairing row gives this browser’s ID, then its name on the phone or its own description', () => {
  vi.stubGlobal('navigator', {
    userAgent:
      'Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0',
  });
  render(
    <PairingSettings
      owner={owner({
        status: 'paired',
        phoneEnrolled: true,
        browser: { name: 'Laptop Chromium', shortId: '3f7c2a1b' },
      })}
    />,
  );
  expect(
    screen.getByRole('region', { name: 'Browser pairing' }),
  ).toHaveTextContent('This browser’s ID: 3f7c2a1b · Laptop Chromium');
  // The header's status already says it is paired.
  expect(screen.queryByText('This browser is paired')).toBeNull();
  cleanup();
  render(
    <PairingSettings
      owner={owner({
        status: 'paired',
        phoneEnrolled: true,
        browser: { shortId: '3f7c2a1b' },
      })}
    />,
  );
  expect(
    screen.getByRole('region', { name: 'Browser pairing' }),
  ).toHaveTextContent('This browser’s ID: 3f7c2a1b · Firefox on Linux');
});

test('a paired browser can only be forgotten, as the dashboard checks the pairing by itself', () => {
  render(
    <PairingSettings
      owner={owner({ status: 'paired', phoneEnrolled: true })}
    />,
  );
  expect(
    screen.getAllByRole('button').map(({ textContent }) => textContent),
  ).toEqual(['Forget this browser']);
});

test('the pairing card offers pairing, forgetting and its explanation', () => {
  render(
    <MirroringPairing
      owner={owner({ status: 'unpaired', phoneEnrolled: true })}
    />,
  );
  expect(
    screen.getAllByRole('button').map(({ textContent }) => textContent),
  ).toEqual(['Pair this browser', 'Forget this browser', 'About pairing']);
});

test('the pairing card asks to pair this browser and explains pairing in three sentences', async () => {
  render(
    <MirroringPairing
      owner={owner({ status: 'unpaired', phoneEnrolled: true })}
    />,
  );
  expect(
    screen.getByRole('heading', { name: 'Pair this browser' }),
  ).toBeInTheDocument();
  await userEvent.click(screen.getByRole('button', { name: 'About pairing' }));
  const about = screen.getByText(/Keys stay in this browser/).textContent!;
  expect(about.trim().split(/(?<=\.)\s+/).length).toBeLessThanOrEqual(3);
  expect(document.body.textContent).not.toMatch(/Private|operator/);
});
