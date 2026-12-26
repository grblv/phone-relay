// @vitest-environment happy-dom
import { StrictMode } from 'react';
import {
  act,
  cleanup,
  configure,
  render,
  screen,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import {
  afterEach,
  beforeEach,
  expect,
  onTestFinished,
  test,
  vi,
} from 'vitest';
import { loginRefusedCode, protocol } from '../../src/tailnet/contracts';
import { App } from '../../src/web/App';
import { snapshotReceiver } from './snapshotReceiver';

// RTL's default async drain uses a real setTimeout. At this controllable-time
// seam, user-event advances Vitest timers and React act flushes resulting work.
configure({
  asyncWrapper: async (action) => {
    let result;
    await act(async () => {
      result = await action();
    });
    return result;
  },
});

/** The receiver's answer to another Tailscale login; each read needs a fresh body. */
const loginRefused = () =>
  new Response(JSON.stringify({ code: loginRefusedCode }), { status: 403 });
/** A receiver answer: data, or an HTTP refusal such as 403. */
type Answer = { data: unknown } | Response;

const boundary = vi.hoisted(() => ({
  session: vi.fn<() => Promise<Answer>>(),
  pairingPrivate: true,
  openVault: vi.fn(),
  forgetPairing: vi.fn(),
  profile: null as unknown,
  /** The receiver's answers beside the session. */
  answer: undefined as ((path: string) => Promise<unknown>) | undefined,
}));

vi.mock('../../src/web/mirroringEnvironment', () => ({
  pairingOnPrivateOrigin: () => boundary.pairingPrivate,
  sentTextStore: undefined,
  pairingVault: () => {
    boundary.openVault();
    return {
      load: async () => ({ generation: 0, profile: boundary.profile }),
      save: async (_owner: string, _generation: number, profile: unknown) => {
        boundary.profile = profile;
        return true;
      },
      announceRevocation: () => {},
      onChange: () => () => {},
      forget: boundary.forgetPairing,
    };
  },
}));
// The real rendered pairing/QR/crypto path is covered in tests/tailnet/pairing-ui.test.ts.
vi.mock('../../src/web/MirroringPairing', () => ({
  MirroringPairing: () => null,
  PairingSettings: () => null,
}));

/** The receiver's session endpoint behind `fetch`, as the browser calls it. */
async function receiver(input: RequestInfo | URL) {
  const url = new URL(String(input), 'https://receiver.example.ts.net');
  if (url.pathname === '/api/mirroring/session') {
    const result = await boundary.session();
    return result instanceof Response ? result : Response.json(result.data);
  }
  if (boundary.answer)
    return Response.json(
      await boundary.answer(
        url.pathname.replace('/api/mirroring', '') + url.search,
      ),
    );
  return new Response(null, { status: 404 });
}

const initialTime = 1_798_358_400_000;
let container: HTMLElement;
let user: ReturnType<typeof userEvent.setup>;

async function mount() {
  await act(async () => {
    render(<App />);
  });
  // Tooltips are portalled outside the app's root.
  container = document.body;
}

const settings = () => screen.queryByRole('dialog', { name: 'Settings' });
async function closeSettings() {
  if (settings()) await user.keyboard('{Escape}');
}
/** Theme, pairing and diagnostics live in the settings dialog. */
async function openSettings() {
  if (settings()) return;
  await user.click(screen.getByRole('button', { name: 'Settings' }));
}
/** Signed in, the page always has its status. */
const privateDashboard = () => screen.queryByRole('status');
async function chooseTheme(choice: 'Dark' | 'Light' | 'System') {
  await openSettings();
  await user.click(screen.getByRole('combobox', { name: 'Theme' }));
  await user.click(screen.getByRole('option', { name: choice }));
}

beforeEach(() => {
  localStorage.clear();
  delete document.documentElement.dataset.theme;
  Object.assign(globalThis, { IS_REACT_ACT_ENVIRONMENT: true });
  vi.useFakeTimers({
    toFake: ['Date', 'setTimeout', 'clearTimeout', 'performance'],
  });
  vi.setSystemTime(initialTime);
  boundary.session.mockReset().mockResolvedValue({ data: { owner: 'owner' } });
  vi.stubGlobal('fetch', vi.fn(receiver));
  boundary.pairingPrivate = true;
  boundary.profile = null;
  boundary.answer = undefined;
  boundary.openVault.mockReset();
  boundary.forgetPairing
    .mockReset()
    .mockResolvedValue({ deleted: true, notified: true });
  user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
});

afterEach(async () => {
  cleanup();
  window.history.replaceState(null, '', '/');
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

test.each([
  '',
  '?debugConnection=0',
  '?debugConnection=true',
  '?debugConnection=1',
])(
  'connection debug is explicitly opted in through the private dashboard URL %s',
  async (query) => {
    window.history.replaceState(null, '', `/${query}`);
    boundary.pairingPrivate = true;
    await mount();
    await openSettings();
    const panel = screen.queryByRole('button', {
      name: 'Connection debug · this tab',
    });
    if (query === '?debugConnection=1') {
      expect(panel).toBeInTheDocument();
    } else expect(panel).not.toBeInTheDocument();
  },
);

test('the private dashboard has its header and status, and no battery or footer', async () => {
  await mount();
  expect(privateDashboard()).toBeInTheDocument();
  expect(screen.queryByText(/battery/i)).not.toBeInTheDocument();
  expect(screen.getByRole('banner')).toHaveTextContent('Phone Relay');
  expect(container.querySelector('footer')).toBeNull();
});

test('the Settings icon button names itself in a tooltip', async () => {
  await mount();
  await user.hover(screen.getByRole('button', { name: 'Settings' }));
  expect(screen.getByRole('tooltip')).toHaveTextContent('Settings');
});

/** The page loaded as dashboard `loaded`; `serve` is the receiver answering for another one, or none. */
async function openDashboard(loaded: string | null) {
  if (loaded) {
    const meta = document.createElement('meta');
    meta.name = 'dashboard-version';
    meta.content = loaded;
    document.head.append(meta);
    onTestFinished(() => meta.remove());
  }
  const answer = (dashboard?: string, extra = {}) =>
    boundary.session.mockResolvedValue({
      data: {
        protocol,
        origin: location.origin,
        owner: 'owner',
        phone: null,
        recipients: [],
        pairing: null,
        version: `session-${dashboard}`,
        dashboard,
        ...extra,
      },
    });
  answer('first');
  await mount();
  return {
    serve: async (dashboard?: string, extra = {}) => {
      answer(dashboard, extra);
      await act(async () => {
        window.dispatchEvent(new Event('online'));
      });
    },
  };
}
const reloadOffer = () => screen.queryByRole('button', { name: 'Reload' });

test('a tab offers a reload while the receiver serves another dashboard, and never reloads by itself', async () => {
  const reload = vi.spyOn(location, 'reload').mockReturnValue();
  onTestFinished(() => reload.mockRestore());
  const { serve } = await openDashboard('first');
  await serve('first');
  expect(reloadOffer()).toBeNull();

  await serve('second');
  expect(
    within(screen.getByRole('dialog', { name: 'Dashboard updated' })).getByRole(
      'button',
      { name: 'Reload' },
    ),
  ).toBeInTheDocument();
  await user.keyboard('{Escape}');
  expect(reloadOffer()).toBeInTheDocument();
  expect(reload).not.toHaveBeenCalled();
  await user.click(reloadOffer()!);
  expect(reload).toHaveBeenCalledOnce();

  // The deploy was rolled back to what this tab runs.
  await serve('first');
  expect(reloadOffer()).toBeNull();
});

test('the reload waits while a text is unsent, so it never discards one', async () => {
  const { happyDOM } = window as unknown as {
    happyDOM: { setURL(url: string): void };
  };
  const offered = () =>
    screen.queryByRole('button', { name: 'Reload', hidden: true });
  const before = location.href;
  happyDOM.setURL('https://receiver.example.ts.net/');
  onTestFinished(() => happyDOM.setURL(before));
  const paired = await snapshotReceiver(60_000);
  const { profile } = paired.browser;
  boundary.profile = profile;
  boundary.answer = paired.answer;
  const session = {
    phone: {
      installation: paired.phone.installation,
      publicKey: profile.phoneKey,
    },
    recipients: [
      { browserId: profile.browserId, publicKey: profile.publicKey },
    ],
    snapshotRevision: 1,
    texts: [],
  };
  const { serve } = await openDashboard('first');
  await serve('first', session);
  await act(() => vi.waitFor(() => screen.getByRole('textbox')));
  await user.type(screen.getByRole('textbox'), 'Buy milk');
  await serve('second', session);
  await act(() => vi.advanceTimersByTimeAsync(5_000));
  expect(offered()).toBeNull();
  expect(screen.getByRole('textbox')).toHaveValue('Buy milk');
  await user.clear(screen.getByRole('textbox'));
  expect(offered()).toBeInTheDocument();
});

test('a receiver this tab can no longer talk to still offers the reload', async () => {
  const { serve } = await openDashboard('first');
  await serve('second', { protocol: 'a-later-protocol' });
  expect(reloadOffer()).toBeInTheDocument();
});

test('a rollback to a receiver that names no dashboard offers the reload', async () => {
  const { serve } = await openDashboard('first');
  await serve(undefined);
  expect(reloadOffer()).toBeInTheDocument();
});

test('a tab that another one replaced offers no reload until it is used again', async () => {
  const locks = new EventTarget() as unknown as LockManager;
  let lose = (_: unknown) => {};
  locks.request = ((
    _name: string,
    options: LockOptions,
    held: LockGrantedCallback<unknown>,
  ) => {
    // Waiting in line behind the other tab.
    if (!options.ifAvailable && !options.steal) return new Promise(() => {});
    void held({ name: 'lock', mode: 'exclusive' });
    return new Promise((_resolve, reject) => {
      lose = reject;
    });
  }) as LockManager['request'];
  vi.stubGlobal(
    'navigator',
    new Proxy(navigator, {
      get: (target, key) =>
        key === 'locks' ? locks : Reflect.get(target, key, target),
    }),
  );
  onTestFinished(() => void vi.unstubAllGlobals());
  const { serve } = await openDashboard('first');
  await serve('second');
  expect(reloadOffer()).toBeInTheDocument();

  await act(async () => lose(new DOMException('Stolen', 'AbortError')));
  // Nor one hidden under the other tab's modal.
  expect(
    screen.queryByRole('button', { name: 'Reload', hidden: true }),
  ).toBeNull();
  await user.click(screen.getByRole('button', { name: 'Use this tab' }));
  expect(reloadOffer()).toBeInTheDocument();
});

test('a page that was not told its dashboard offers no reload', async () => {
  const { serve } = await openDashboard(null);
  await serve('second');
  expect(reloadOffer()).toBeNull();
});

test('settings name the deployed commit and when it was deployed', async () => {
  const versionLabel = 'Receiver & dashboard version';
  const { serve } = await openDashboard('first');
  await openSettings();
  expect(screen.queryByText(versionLabel)).toBeNull();

  const builtAt = '2026-12-13T00:06:00Z';
  await serve('first', {
    build: { commit: '36cdb68' + 'f'.repeat(33), builtAt },
  });
  expect(screen.getByText(versionLabel)).toHaveTextContent(
    /^Receiver & dashboard version\s*36cdb68 · deployed .*2026/,
  );
  const built = container.querySelector(`time[datetime="${builtAt}"]`);
  expect(built).toHaveTextContent('2026');

  // A rollback to a receiver that does not name its build.
  await serve('first');
  expect(screen.queryByText(versionLabel)).toBeNull();
});

/** The browser's permission prompt, answered with `answer`. */
function permissionPrompt(answer: NotificationPermission) {
  const browser = {
    permission: 'default' as NotificationPermission,
    requestPermission: vi.fn(async () => (browser.permission = answer)),
  };
  vi.stubGlobal('Notification', browser);
  return browser.requestPermission;
}
const desktopSwitch = () =>
  screen.getByRole('switch', { name: 'Desktop notifications' });

test('desktop notifications start on, stay off once turned off, and turning them on asks for permission', async () => {
  const requestPermission = permissionPrompt('granted');
  await mount();
  await openSettings();
  expect(desktopSwitch()).toBeChecked();
  await user.click(desktopSwitch());
  expect(desktopSwitch()).not.toBeChecked();
  expect(requestPermission).not.toHaveBeenCalled();
  await closeSettings();
  await openSettings();
  expect(desktopSwitch()).not.toBeChecked();
  await user.click(desktopSwitch());
  expect(requestPermission).toHaveBeenCalledOnce();
  expect(desktopSwitch()).toBeChecked();
});

test('desktop notifications stay off and say why when the browser blocks them', async () => {
  permissionPrompt('denied');
  await mount();
  await openSettings();
  await user.click(desktopSwitch());
  await user.click(desktopSwitch());
  expect(desktopSwitch()).not.toBeChecked();
  expect(screen.getByRole('alert')).toHaveTextContent(
    'This browser blocks notifications from Phone Relay.',
  );
});

test('a browser without desktop notifications offers no setting for them', async () => {
  vi.stubGlobal('Notification', undefined);
  await mount();
  await openSettings();
  expect(screen.queryByRole('switch')).toBeNull();
});

test('the public site never asks the receiver', async () => {
  boundary.pairingPrivate = false;
  await mount();
  expect(container.textContent).toContain(
    'Open Phone Relay at its private tailnet address.',
  );
  expect(fetch).not.toHaveBeenCalled();
});

test('settings are a dialog that holds theme, with no sign-in or sign-out, and return the focus to their button', async () => {
  await mount();
  await openSettings();
  const dialog = within(settings()!);
  expect(dialog.getByRole('combobox', { name: 'Theme' })).toBeInTheDocument();
  expect(
    dialog.queryByRole('button', { name: /Sign (in|out)|Continue with/ }),
  ).not.toBeInTheDocument();
  await user.click(dialog.getByRole('button', { name: 'Close' }));
  await act(() => vi.advanceTimersByTimeAsync(0));
  expect(settings()).toBeNull();
  expect(screen.getByRole('button', { name: 'Settings' })).toHaveFocus();
});

test('debug opt-in does not activate mirroring or key storage on the public site', async () => {
  boundary.pairingPrivate = false;
  window.history.replaceState(null, '', '/?debugConnection=1');
  await mount();
  await openSettings();
  expect(
    screen.queryByRole('button', { name: 'Connection debug · this tab' }),
  ).not.toBeInTheDocument();
  expect(boundary.openVault).not.toHaveBeenCalled();
});

test('the dashboard asks the receiver who the owner is and sends no credentials', async () => {
  await mount();
  expect(fetch).toHaveBeenCalledWith(
    '/api/mirroring/session',
    expect.anything(),
  );
  for (const [, init] of vi.mocked(fetch).mock.calls)
    expect(new Headers(init?.headers).has('Authorization')).toBe(false);
  expect(boundary.openVault).toHaveBeenCalled();
});

test('another Tailscale login sees a plain refusal and no phone data', async () => {
  boundary.session.mockImplementation(async () => loginRefused());
  await mount();
  expect(
    screen.getByRole('heading', { name: 'Not your Tailscale login' }),
  ).toBeInTheDocument();
  expect(privateDashboard()).toBeNull();
  expect(boundary.openVault).not.toHaveBeenCalled();
});

test('the page says it is checking until the receiver has answered', async () => {
  boundary.session.mockReturnValue(new Promise(() => {}));
  await mount();
  expect(screen.getByRole('button', { name: /^Checking…/ })).toBeVisible();
  expect(screen.queryByRole('heading')).toBeNull();
});

test('an unreachable receiver offers to try again', async () => {
  boundary.session.mockRejectedValueOnce(new TypeError('Failed to fetch'));
  await mount();
  expect(
    screen.getByRole('heading', { name: 'Can’t reach the receiver' }),
  ).toBeInTheDocument();
  expect(container.textContent).not.toContain('Failed to fetch');
  await user.click(screen.getByRole('button', { name: 'Try again' }));
  expect(privateDashboard()).toBeInTheDocument();
});

test('a receiver error on opening gives its reason and doesn’t blame Tailscale', async () => {
  boundary.session.mockResolvedValue(
    Response.json({ error: 'Database is locked' }, { status: 500 }),
  );
  await mount();
  expect(
    screen.getByRole('heading', {
      name: 'Unexpected answer from the receiver',
    }),
  ).toBeInTheDocument();
  expect(screen.getByText('Database is locked')).toBeVisible();
  expect(container).not.toHaveTextContent('Tailscale');
  expect(screen.getByRole('button', { name: 'Try again' })).toBeVisible();
});

test('a session that does not name a valid owner ID is not trusted', async () => {
  boundary.session.mockResolvedValue({ data: { owner: 'a/b' } });
  await mount();
  expect(
    screen.getByRole('heading', {
      name: 'Unexpected answer from the receiver',
    }),
  ).toBeInTheDocument();
  expect(screen.getByText('It names no valid owner.')).toBeVisible();
  expect(boundary.openVault).not.toHaveBeenCalled();
});

test('the dashboard still authorizes after StrictMode effect cleanup', async () => {
  await act(async () => {
    render(
      <StrictMode>
        <App />
      </StrictMode>,
    );
  });
  container = document.body;
  expect(privateDashboard()).toBeInTheDocument();
  expect(boundary.openVault).toHaveBeenCalled();
});

test.each([true, false])(
  'theme choices apply and persist with signedIn=%s',
  async (signedIn) => {
    if (!signedIn)
      boundary.session.mockImplementation(async () => loginRefused());
    await mount();
    await openSettings();
    const theme = container.querySelector<HTMLButtonElement>('#theme')!;
    expect(theme).toHaveTextContent('System');
    for (const choice of ['Dark', 'Light', 'System'] as const) {
      await chooseTheme(choice);
      expect(theme).toHaveTextContent(choice);
      expect(document.documentElement.dataset.theme).toBe(choice.toLowerCase());
      expect(localStorage.getItem('phone-relay-theme')).toBe(
        choice.toLowerCase(),
      );
    }
    if (!signedIn)
      expect(container.textContent).toContain('Not your Tailscale login');
  },
);

test('unavailable preference storage does not prevent changing this page’s theme', async () => {
  boundary.session.mockImplementation(async () => loginRefused());
  const write = vi.spyOn(localStorage, 'setItem').mockImplementation(() => {
    throw new Error('Storage blocked');
  });
  try {
    await mount();
    expect(container.textContent).toContain('Not your Tailscale login');
    await openSettings();
    const theme = container.querySelector<HTMLButtonElement>('#theme')!;
    await chooseTheme('Dark');
    expect(document.documentElement.dataset.theme).toBe('dark');
    expect(theme.textContent).toContain('Dark');
  } finally {
    write.mockRestore();
  }
});
