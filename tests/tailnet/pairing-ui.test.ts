import { afterEach, expect, test } from 'vitest';
import {
  chromium,
  firefox,
  type Browser,
  type Page,
  type Route,
} from 'playwright';
import { createServer, type ViteDevServer } from 'vite';
import { resolve } from 'node:path';
import { readFile } from 'node:fs/promises';
import {
  protocol,
  type PairingResult,
  type PublicKey,
} from '../../src/tailnet/contracts.js';
import { bindingCommitment } from '../../src/web/mirroringPairing.js';
import { softwarePhone, type Notification } from './softwarePhone.js';

let browser: Browser | undefined;
let vite: ViteDevServer | undefined;

function luminance(color: string) {
  const channels = color
    .match(/[\d.]+/g)!
    .slice(0, 3)
    .map(Number)
    .map((byte) => {
      const channel = byte / 255;
      return channel <= 0.04045
        ? channel / 12.92
        : ((channel + 0.055) / 1.055) ** 2.4;
    });
  return channels[0]! * 0.2126 + channels[1]! * 0.7152 + channels[2]! * 0.0722;
}
afterEach(async () => {
  await browser?.close();
  await vite?.close();
});

async function checkResponsiveLayout(page: Page, name: string) {
  for (const width of [360, 1280]) {
    await page.setViewportSize({ width, height: 900 });
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    ).toBe(true);
    await page.screenshot({
      path: `/tmp/opencode/dashboard-${name}-${width}.png`,
      fullPage: true,
    });
  }
}

async function createFixture() {
  const productionHtml = await readFile('src/web/dist/index.html', 'utf8');
  const favicon = await readFile('src/web/public/favicon.svg');
  const styleLinks = [
    ...productionHtml.matchAll(/<link\b[^>]*rel="stylesheet"[^>]*>/g),
  ].map((match) => match[0]);
  const styles = new Map(
    await Promise.all(
      styleLinks.map(async (link) => {
        const path = /href="([^"]+)"/.exec(link)![1]!;
        return [
          path,
          await readFile(resolve('src/web/dist', `.${path}`)),
        ] as const;
      }),
    ),
  );
  vite = await createServer({
    configFile: false,
    root: process.cwd(),
    logLevel: 'silent',
    // The fixture HTML and entry are virtual; scan the dashboard before the first page loads.
    optimizeDeps: { entries: ['src/web/main.tsx'] },
    plugins: [
      {
        name: 'test-auth-boundary',
        enforce: 'pre',
        configureServer(server) {
          server.middlewares.use((request, response, next) => {
            if (request.url === '/favicon.svg') {
              response.setHeader('Content-Type', 'image/svg+xml');
              response.end(favicon);
              return;
            }
            const style = styles.get(request.url ?? '');
            if (!style) return next();
            response.setHeader('Content-Type', 'text/css');
            response.end(style);
          });
          server.middlewares.use(
            '/pairing-ui-fixture',
            (_request, response) => {
              response.setHeader('Content-Type', 'text/html');
              response.end(
                `<!doctype html><html><head><title>Pairing UI test fixture</title><meta name="viewport" content="width=device-width, initial-scale=1"><script src="/src/web/public/theme.js"></script>${styleLinks.join('')}</head><body><div id="root"></div><script type="module" src="/pairing-ui-entry.tsx"></script></body></html>`,
              );
            },
          );
        },
        load(id) {
          if (id === '/pairing-ui-entry.tsx')
            return `
        import React from 'react';
        import { createRoot } from 'react-dom/client';
        import { App } from '/src/web/App.tsx';
        createRoot(document.getElementById('root')).render(React.createElement(App));`;
        },
        resolveId(id) {
          if (id === '/pairing-ui-entry.tsx') return id;
        },
      },
    ],
    server: { host: '127.0.0.1', port: 0 },
  });
  await vite.listen();
  const address = vite.httpServer!.address();
  if (!address || typeof address === 'string')
    throw new Error('No fixture server');
  const origin = `http://127.0.0.1:${address.port}`;
  const phone = await softwarePhone({ origin, owner: 'test-owner' });
  let result: PairingResult | undefined;
  let active = false;
  const recipients: { browserId: string; publicKey: PublicKey }[] = [];
  let holdConfirmations = true;
  let revision = 0;
  let snapshot: unknown = {
    snapshot: null,
    revision: 0,
    serverNow: Date.now(),
  };
  const recordJws = new Map<string, string>();
  /** What this browser left for the phone. */
  const texts = new Map<string, { sentAt: number; jwe: string }>();
  const mutes: { id: string; jwe: string }[] = [];
  browser = await (process.env.PAIRING_BROWSER === 'firefox'
    ? firefox
    : chromium
  ).launch({ headless: true });
  const context = await browser.newContext({
    deviceScaleFactor: process.env.DASHBOARD_SCREENSHOTS ? 2 : 1,
  });
  const page = await context.newPage();
  page.setDefaultTimeout(5000);
  const errors: string[] = [];
  page.on('pageerror', (error) => {
    errors.push(error.message);
  });
  const routeApi = async (route: Route) => {
    // Tailscale Serve identifies the owner; the browser sends no credentials.
    expect(route.request().headers().authorization).toBeUndefined();
    const path = new URL(route.request().url()).pathname;
    const body =
      route.request().method() === 'POST'
        ? route.request().postDataJSON()
        : undefined;
    let response: unknown;
    if (path.endsWith('/session'))
      response = {
        protocol,
        owner: 'test-owner',
        origin,
        build: {
          commit: 'c0ffee1'.padEnd(40, '0'),
          builtAt: '2026-12-24T01:18:00Z',
        },
        phone: {
          installation: phone.installation,
          publicKey: phone.key,
          sequence: active ? 1 : 0,
          epoch: active ? 1 : 0,
        },
        recipients,
        texts: [...texts].map(([id, { sentAt }]) => ({
          id,
          sentAt,
          expired: false,
        })),
        mutes,
      };
    else if (path.endsWith('/texts')) {
      texts.set(body.id, { sentAt: Date.now(), jwe: body.jwe });
      response = {};
    } else if (path.endsWith('/mutes')) {
      mutes.push({ id: body.id, jwe: body.jwe });
      response = {};
    } else if (path.includes('/texts/')) {
      const id = path.split('/texts/')[1]!.split('/')[0]!;
      if (path.endsWith('/remove')) texts.delete(id);
      response = { jwe: texts.get(id)?.jwe };
    } else if (path.endsWith('/snapshots')) response = snapshot;
    else if (path.includes('/records/'))
      response = { jws: recordJws.get(path.split('/').at(-1)!) };
    else if (path.endsWith('/pairings')) {
      expect(body.secret).toBeUndefined();
      expect(body.confirmationToken).toBeUndefined();
      result = {
        ...body,
        protocol,
        owner: 'test-owner',
        origin,
        installation: phone.installation,
        requestId: 'test-request',
        status: 'pending',
        approvalJws: null,
        expiresAt: Date.now() + 300_000,
        serverNow: Date.now(),
      };
      response = result;
    } else if (path.endsWith('/confirmations')) {
      expect(['approved', 'paired']).toContain(result!.status);
      expect(await bindingCommitment(body.token)).toBe(
        result!.confirmationCommitment,
      );
      active = true;
      if (!recipients.some((entry) => entry.browserId === result!.browserId))
        recipients.push({
          browserId: result!.browserId,
          publicKey: result!.publicKey,
        });
      result!.status = 'paired';
      if (holdConfirmations) {
        await route.fulfill({
          status: 503,
          json: { error: 'Synthetic reply loss' },
        });
        return;
      }
      response = result;
    } else response = result;
    await route.fulfill({ json: response });
  };
  await page.context().route('**/api/mirroring/**', routeApi);
  await page.goto(`${origin}/pairing-ui-fixture`);
  await page
    .getByRole('button', { name: 'Pair this browser', exact: true })
    .waitFor();
  return {
    page,
    origin,
    phone,
    errors,
    async openProfile() {
      const context = await browser!.newContext();
      await context.route('**/api/mirroring/**', routeApi);
      const page = await context.newPage();
      page.on('pageerror', (error) => errors.push(error.message));
      await page.goto(`${origin}/pairing-ui-fixture`);
      return page;
    },
    get result() {
      return result;
    },
    get active() {
      return active;
    },
    releaseConfirmations() {
      holdConfirmations = false;
    },
    async publish(body: string) {
      await this.publishAll([
        {
          id: 'record',
          appName: 'Synthetic',
          title: 'Private fixture',
          body,
          notificationTime: 1,
          truncated: false,
        },
      ]);
    },
    /** The phone revokes this browser. */
    revoke: () => recipients.splice(0),
    /** The phone collects every waiting text. */
    collectTexts: () => texts.clear(),
    waitingMutes: () => mutes.length,
    /** The phone acknowledges every waiting mute. */
    collectMutes: () => mutes.splice(0),
    async publishAll(
      notifications: Notification[],
      textKey?: string,
      state = 'synced',
      details?: Record<string, unknown>,
    ) {
      if (!result || !active) throw new Error('Pair the fixture first');
      const publication = await phone.publish(
        notifications,
        [result],
        {
          epoch: 1,
          revision: ++revision,
          state,
        },
        textKey ? { [result.browserId]: textKey } : undefined,
        details,
      );
      recordJws.clear();
      for (const [index, { id }] of notifications.entries())
        recordJws.set(id, publication.records[index]!.jws);
      const manifest = publication.snapshot.jws;
      const acceptedAt = Date.now();
      snapshot = {
        snapshot: { jws: manifest, acceptedAt },
        revision,
        serverNow: acceptedAt,
      };
    },
  };
}

test('opt-in connection debug shows real browser request failure and recovery without private fields', async () => {
  const f = await createFixture();
  expect(
    await f.page
      .getByRole('button', { name: 'Connection debug · this tab' })
      .count(),
  ).toBe(0);
  await f.page.goto(`${f.origin}/pairing-ui-fixture?debugConnection=1`);
  await openSettings(f.page);
  const log = f.page.getByRole('list', { name: 'Connection debug events' });
  await log.waitFor({ state: 'visible' });
  await f.page
    .getByText('Session response received', { exact: false })
    .first()
    .waitFor();
  let failSession = true;
  await f.page.context().route('**/api/mirroring/**', async (route) => {
    if (
      failSession &&
      new URL(route.request().url()).pathname.endsWith('/session')
    )
      await route.abort('failed');
    else await route.fallback();
  });
  await f.page
    .getByText('Session request failed', { exact: false })
    .first()
    .waitFor();
  failSession = false;
  await f.page
    .getByText('Session request recovered', { exact: false })
    .first()
    .waitFor();
  const text = await log.textContent();
  for (const value of [
    'synthetic-test-token',
    'test-owner',
    f.phone.installation,
    f.origin,
    'browserId',
  ])
    expect(text).not.toContain(value);
  await checkResponsiveLayout(f.page, 'connection-debug');
  expect(f.errors).toEqual([]);
});

async function approveFixture(
  fixture: Awaited<ReturnType<typeof createFixture>>,
  page = fixture.page,
) {
  const { phone } = fixture;
  const result = fixture.result!;
  const modules = await page.evaluateHandle<
    typeof import('../../src/web/mirroringPairingVault.js')
  >("import('/src/web/mirroringPairingVault.ts')");
  const pending = await page.evaluate(async ({ BrowserPairingVault }) => {
    const vault = new BrowserPairingVault();
    try {
      const row = await vault.load('test-owner');
      if (!row.profile || !('request' in row.profile))
        throw new Error('No durable QR');
      return {
        secret: row.profile.secret,
        request: row.profile.request,
        extractable: row.profile.privateKey.extractable,
      };
    } finally {
      await vault.close();
    }
  }, modules);
  expect(pending.extractable).toBe(false);
  result.approvalJws = (
    await phone.approve({ ...pending.request, secret: pending.secret })
  ).jws;
  result.status = 'approved';
}

/** Theme, the paired-browser row and diagnostics live in the settings dialog. */
const settings = (page: Page) =>
  page.getByRole('dialog', { name: 'Settings', exact: true });
async function goHome(page: Page) {
  if (!(await settings(page).isVisible())) return;
  await page.keyboard.press('Escape');
  await settings(page).waitFor({ state: 'hidden' });
}
async function openSettings(page: Page) {
  if (await settings(page).isVisible()) return;
  await page.getByRole('button', { name: 'Settings', exact: true }).click();
  await settings(page).waitFor();
}
async function waitPaired(page: Page) {
  await openSettings(page);
  await page
    .getByRole('region', { name: 'Browser pairing' })
    .getByText(/^This browser’s ID: /)
    .waitFor();
}
async function waitUnpaired(page: Page) {
  await goHome(page);
  await page
    .getByRole('status')
    .filter({ hasText: 'Pair this browser' })
    .waitFor();
}
/** The browser reports being online again, so the dashboard checks the receiver at once; returns home. */
async function checkPairing(page: Page) {
  await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await goHome(page);
}
/** Forgets from the settings dialog when paired and from the pairing card otherwise, then returns home. */
async function forgetBrowser(page: Page) {
  await openSettings(page);
  const button = page.getByRole('button', {
    name: 'Forget this browser',
    exact: true,
  });
  if (!(await button.isVisible())) await goHome(page);
  await button.click();
  await goHome(page);
}

async function pairRendered(
  fixture: Awaited<ReturnType<typeof createFixture>>,
  page = fixture.page,
) {
  fixture.releaseConfirmations();
  await page
    .getByRole('button', { name: 'Pair this browser', exact: true })
    .click();
  await page.getByRole('img', { name: /^Pairing QR code/ }).waitFor();
  await approveFixture(fixture, page);
  await checkPairing(page);
  await waitPaired(page);
}

test('forgetting one rendered browser profile leaves a separate profile paired', async () => {
  const fixture = await createFixture();
  await pairRendered(fixture);
  const second = await fixture.openProfile();
  await pairRendered(fixture, second);
  const browserId = fixture.result!.browserId;
  await forgetBrowser(fixture.page);
  await waitUnpaired(fixture.page);
  await checkPairing(second);
  await waitPaired(second);
  const modules = await second.evaluateHandle<
    typeof import('../../src/web/mirroringPairingVault.js')
  >("import('/src/web/mirroringPairingVault.ts')");
  const remaining = await second.evaluate(async ({ BrowserPairingVault }) => {
    const vault = new BrowserPairingVault();
    try {
      const row = await vault.load('test-owner');
      return {
        browserId: row.profile?.browserId,
        paired: !!row.profile && 'phoneKey' in row.profile,
        extractable: row.profile?.privateKey.extractable,
        generation: row.generation,
      };
    } finally {
      await vault.close();
    }
  }, modules);
  expect(remaining).toEqual({
    browserId,
    paired: true,
    extractable: false,
    generation: 0,
  });
  expect(fixture.errors).toEqual([]);
});

test('with less motion asked for, the loading icon is a still clock', async () => {
  const { page, errors } = await createFixture();
  let answer = () => {};
  const held = new Promise<void>((resolve) => {
    answer = resolve;
  });
  await page.route('**/api/mirroring/pairings', async (route) => {
    await held;
    await route.fallback();
  });
  await page
    .getByRole('button', { name: 'Pair this browser', exact: true })
    .click();
  const icon = page.locator('svg[data-loading="true"]');
  const arrow = icon.locator('g path');
  const clock = icon.locator('> path');
  await arrow.waitFor();
  expect(await clock.isVisible()).toBe(false);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await clock.waitFor();
  expect(await arrow.isVisible()).toBe(false);
  answer();
  await page.getByRole('img', { name: /^Pairing QR code/ }).waitFor();
  expect(errors).toEqual([]);
}, 60_000);

test('one tab of a browser is active; others stay behind a modal until chosen or the active one closes, and a revocation clears them all', async () => {
  const fixture = await createFixture();
  const { page: first, origin } = fixture;
  const modal = (page: Page) =>
    page.getByRole('dialog', { name: 'Phone Relay is open in another tab' });
  await pairRendered(fixture);
  await fixture.publish('First synthetic private body');
  await checkPairing(first);
  await first.getByText('First synthetic private body').waitFor();

  const second = await first.context().newPage();
  second.setDefaultTimeout(5000);
  const checks: string[] = [];
  second.on('request', (request) => {
    if (request.url().includes('browserId=')) checks.push(request.url());
  });
  await second.goto(`${origin}/pairing-ui-fixture`);
  await modal(second).waitFor();
  await second.keyboard.press('Escape');
  await second.mouse.click(5, 5);
  await second.waitForTimeout(3_500);
  expect(await modal(second).isVisible()).toBe(true);
  expect(await modal(first).isVisible()).toBe(false);
  expect(checks).toEqual([]);

  const use = (page: Page) =>
    modal(page)
      .getByRole('button', { name: 'Use this tab', exact: true })
      .click();
  await use(second);
  await modal(first).waitFor();
  await second.getByText('First synthetic private body').waitFor();
  expect(await modal(second).isVisible()).toBe(false);
  await fixture.publish('Second synthetic private body');
  await checkPairing(second);
  await second.getByText('Second synthetic private body').waitFor();
  // The dormant tab keeps what it last showed.
  expect(await first.getByText('First synthetic private body').count()).toBe(1);

  // The active tab stays active through a reload, though the other one waits.
  await second.reload();
  await second.getByText('Second synthetic private body').waitFor();
  await modal(first).waitFor();
  expect(await modal(second).isVisible()).toBe(false);

  await second.close();
  await modal(first).waitFor({ state: 'hidden' });
  await fixture.publish('Third synthetic private body');
  await checkPairing(first);
  await first.getByText('Third synthetic private body').waitFor();

  // A revocation that the active tab learns of clears the waiting one too.
  const third = await first.context().newPage();
  third.setDefaultTimeout(5000);
  await third.goto(`${origin}/pairing-ui-fixture`);
  await use(third);
  await modal(first).waitFor();
  await third.getByText('Third synthetic private body').waitFor();
  fixture.revoke();
  await checkPairing(third);
  for (const page of [third, first])
    await page
      .getByText('Third synthetic private body')
      .waitFor({ state: 'detached' });
  expect(fixture.errors).toEqual([]);
}, 60_000);

test.each(['crypto', 'storage'] as const)(
  'two rendered tabs cannot revive forgotten content or keys after delayed %s',
  async (mode) => {
    const fixture = await createFixture();
    const { page, origin } = fixture;
    await pairRendered(fixture);
    const oldBrowserId = fixture.result!.browserId;
    await fixture.publish('First synthetic private body');
    await checkPairing(page);
    await page
      .getByText('First synthetic private body', { exact: true })
      .waitFor();
    const second = await page.context().newPage();
    second.setDefaultTimeout(10_000);
    // Without locks the browser cannot choose one active tab, so both stay live.
    await second.addInitScript(() =>
      Object.defineProperty(Navigator.prototype, 'locks', { value: undefined }),
    );
    await second.goto(`${origin}/pairing-ui-fixture`);
    await second
      .getByText('First synthetic private body', { exact: true })
      .waitFor();
    const modules = await second.evaluateHandle<
      typeof import('../../src/web/mirroringPairingVault.js')
    >("import('/src/web/mirroringPairingVault.ts')");
    const retainedKey = await second.evaluateHandle(
      async ({ BrowserPairingVault }) => {
        const vault = new BrowserPairingVault();
        try {
          return (await vault.load('test-owner')).profile!.privateKey;
        } finally {
          await vault.close();
        }
      },
      modules,
    );
    await second.evaluate(
      ({ modules, mode }) => {
        let release!: () => void;
        const held = new Promise<void>((resolve) => {
          release = resolve;
        });
        const gate = { entered: false, release, unsafeFlash: false };
        Object.assign(window, { lifetimeGate: gate });
        new MutationObserver(() => {
          if (
            document.body.textContent?.includes('Late synthetic private body')
          )
            gate.unsafeFlash = true;
        }).observe(document.body, {
          subtree: true,
          childList: true,
          characterData: true,
        });
        let once = true;
        if (mode === 'crypto') {
          const decrypt = crypto.subtle.decrypt.bind(crypto.subtle);
          crypto.subtle.decrypt = async (
            ...args: Parameters<SubtleCrypto['decrypt']>
          ) => {
            const plaintext = await decrypt(...args);
            if (once) {
              once = false;
              gate.entered = true;
              await held;
            }
            return plaintext;
          };
        } else {
          const save = modules.BrowserPairingVault.prototype.save;
          modules.BrowserPairingVault.prototype.save = async function (
            ...args
          ) {
            if (once && 'notificationReplay' in args[2]) {
              once = false;
              gate.entered = true;
              await held;
            }
            return save.apply(this, args);
          };
        }
      },
      { modules, mode },
    );
    await fixture.publish('Late synthetic private body');
    await checkPairing(second);
    await second.waitForFunction(
      () =>
        (window as unknown as { lifetimeGate: { entered: boolean } })
          .lifetimeGate.entered,
    );
    await forgetBrowser(page);
    await waitUnpaired(page);
    await second
      .getByText('First synthetic private body', { exact: true })
      .waitFor({ state: 'hidden' });
    await second
      .getByRole('button', { name: 'Pair this browser', exact: true })
      .click();
    await second.getByRole('img', { name: /^Pairing QR code/ }).waitFor();
    const newBrowserId = fixture.result!.browserId;
    expect(newBrowserId).not.toBe(oldBrowserId);
    await second.evaluate(() =>
      (
        window as unknown as { lifetimeGate: { release: () => void } }
      ).lifetimeGate.release(),
    );
    await checkPairing(second);
    const durable = await second.evaluate(async ({ BrowserPairingVault }) => {
      const vault = new BrowserPairingVault();
      try {
        const row = await vault.load('test-owner');
        return {
          browserId: row.profile?.browserId,
          paired: !!row.profile && 'phoneKey' in row.profile,
          generation: row.generation,
        };
      } finally {
        await vault.close();
      }
    }, modules);
    expect(durable).toEqual({
      browserId: newBrowserId,
      paired: false,
      generation: 1,
    });
    expect(await retainedKey.evaluate((key) => key.extractable)).toBe(false);
    expect(
      await second
        .getByText('Late synthetic private body', { exact: true })
        .count(),
    ).toBe(0);
    expect(
      await second.evaluate(
        () =>
          (window as unknown as { lifetimeGate: { unsafeFlash: boolean } })
            .lifetimeGate.unsafeFlash,
      ),
    ).toBe(false);
    expect(fixture.active).toBe(true); // Forget never globally revokes the phone's other approvals.
  },
  60_000,
);

test('dashboard typography and themes remain accessible at mobile and desktop sizes', async () => {
  const { page, errors } = await createFixture();
  expect(
    await page
      .locator('header img')
      .evaluate((image: HTMLImageElement) => image.naturalWidth),
  ).toBeGreaterThan(0);
  expect(
    await page
      .locator('body')
      .evaluate((body) => getComputedStyle(body).fontFamily),
  ).toMatch(/^system-ui, /);
  // The private dashboard leads with notifications: no hero heading.
  expect(await page.getByRole('heading', { level: 1 }).count()).toBe(0);
  for (const { theme, system } of [
    { theme: 'light', system: 'dark' },
    { theme: 'dark', system: 'light' },
    { theme: 'system', system: 'dark' },
    { theme: 'system', system: 'light' },
  ] as const) {
    await page.emulateMedia({ colorScheme: system });
    await openSettings(page);
    await page.getByRole('combobox', { name: 'Theme', exact: true }).click();
    await page
      .getByRole('option', { name: new RegExp(`^${theme}$`, 'i') })
      .click();
    await goHome(page);
    const colors = await page
      .getByRole('heading', { name: 'Pair this browser', exact: true })
      .evaluate((heading) => ({
        heading: getComputedStyle(heading).color,
        text: getComputedStyle(document.documentElement).color,
        background: getComputedStyle(document.documentElement).backgroundColor,
      }));
    const dark = theme === 'dark' || (theme === 'system' && system === 'dark');
    expect(colors.heading).toBe(
      dark ? 'rgb(232, 234, 237)' : 'rgb(27, 29, 33)',
    );
    expect(colors.background).toBe(
      dark ? 'rgb(17, 19, 22)' : 'rgb(242, 244, 247)',
    );
    expect(
      colors.heading,
      `Pairing heading must use themed text in ${theme} mode; background ${colors.background}`,
    ).toBe(colors.text);
    const foreground = luminance(colors.heading);
    const background = luminance(colors.background);
    const contrast =
      (Math.max(foreground, background) + 0.05) /
      (Math.min(foreground, background) + 0.05);
    expect(
      contrast,
      `Pairing heading contrast in ${theme}: ${JSON.stringify(colors)}`,
    ).toBeGreaterThanOrEqual(4.5);
    await page.getByRole('region', { name: 'Pair this browser' }).screenshot({
      path: `/tmp/opencode/pairing-heading-${theme}-${system}.png`,
    });
    await checkResponsiveLayout(page, `${theme}-${system}`);
  }
  const themeControl = page.getByRole('combobox', {
    name: 'Theme',
    exact: true,
  });
  await openSettings(page);
  // Arrive by keyboard: Firefox draws no focus ring for a scripted focus after clicks.
  await themeControl.focus();
  await page.keyboard.press('Shift+Tab');
  await page.keyboard.press('Tab');
  await themeControl.press('Enter');
  await page.waitForFunction(
    () => document.activeElement?.getAttribute('role') === 'option',
  );
  await page.keyboard.press('End');
  await page.waitForFunction(
    () => document.activeElement?.textContent === 'Dark',
  );
  await page.keyboard.press('Enter');
  expect(await themeControl.textContent()).toContain('Dark');
  expect(
    await page.evaluate(() => localStorage.getItem('phone-relay-theme')),
  ).toBe('dark');
  // The list hands the focus back just after it closes.
  await expect
    .poll(() =>
      themeControl.evaluate((element) => ({
        focused: document.activeElement === element,
        outline: getComputedStyle(element).outlineWidth,
      })),
    )
    .toEqual({ focused: true, outline: '3px' });
  await page.reload();
  await page
    .getByRole('button', { name: 'Pair this browser', exact: true })
    .waitFor();
  await openSettings(page);
  expect(await themeControl.textContent()).toContain('Dark');
  expect(errors).toEqual([]);
});

test('the version and theme rows fill the settings dialog on one line', async () => {
  const fixture = await createFixture();
  const { page, errors } = fixture;
  await pairRendered(fixture);
  await openSettings(page);
  const version = page.getByText('Receiver & dashboard version');
  await version.waitFor();
  const theme = settings(page).locator('> div', {
    has: page.getByRole('combobox', { name: 'Theme', exact: true }),
  });
  for (const row of [version, theme]) {
    const box = (await row.boundingBox())!;
    expect(box.width).toBe(620);
    expect(box.height).toBeLessThan(60);
  }
  expect(errors).toEqual([]);
});

test('rendered private setup shows real QR, verifies/acknowledges approval, reloads and forgets', async () => {
  const fixture = await createFixture();
  const { page, errors } = fixture;
  await page
    .getByRole('button', { name: 'Pair this browser', exact: true })
    .click();
  const image = page.getByRole('img', { name: /^Pairing QR code/ });
  await image.waitFor();
  const result = fixture.result!;
  expect(await image.getAttribute('src')).toMatch(/^data:image\/png;base64,/);
  expect(
    await image.evaluate((element: HTMLImageElement) => element.naturalWidth),
  ).toBe(560);
  await approveFixture(fixture);
  await checkPairing(page);
  await page
    .getByRole('alert')
    .filter({ hasText: /could not be verified/ })
    .waitFor();
  await page.clock.setFixedTime(new Date(result!.expiresAt + 1000));
  await page.reload();
  await waitUnpaired(page);
  expect(
    await page
      .getByRole('region', { name: 'Pair this browser' })
      .getByRole('alert')
      .textContent(),
  ).toBe(
    'QR expired. A completed pairing recovers by itself; otherwise forget and pair again.',
  );
  expect(await image.count()).toBe(0);
  // The dashboard retries the saved confirmation itself every 3 s, so it recovers unasked.
  fixture.releaseConfirmations();
  await waitPaired(page);
  expect(fixture.active).toBe(true);
  expect(await image.count()).toBe(0);
  await page.reload();
  await waitPaired(page);
  await page.setViewportSize({ width: 390, height: 844 });
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await page.screenshot({ path: '/tmp/opencode/pairing-dashboard-paired.png' });
  await forgetBrowser(page);
  await waitUnpaired(page);
  expect(fixture.active).toBe(true); // Local forget is deliberately not receiver revocation.
  await page
    .getByRole('button', { name: 'Pair this browser', exact: true })
    .click();
  await image.waitFor();
  await page.clock.setFixedTime(
    new Date((await page.evaluate(() => Date.now())) + 300_001),
  );
  await page.reload();
  await waitUnpaired(page);
  const pairingAlert = page
    .getByRole('region', { name: 'Pair this browser' })
    .getByRole('alert');
  expect(await pairingAlert.textContent()).toBe(
    'Pairing expired or was cancelled. Create a fresh QR.',
  );
  await page
    .getByRole('button', { name: 'Pair this browser', exact: true })
    .waitFor();
  expect(await pairingAlert.textContent()).toBe(
    'Pairing expired or was cancelled. Create a fresh QR.',
  );
  expect(await image.count()).toBe(0);
  await page.addInitScript(() => {
    Object.defineProperty(window, 'indexedDB', {
      get() {
        throw new DOMException('Synthetic storage denial', 'SecurityError');
      },
    });
  });
  await page.reload();
  await page
    .getByRole('heading', { name: 'Browser storage unavailable' })
    .waitFor();
  expect(
    await page
      .getByRole('button', { name: 'Pair this browser', exact: true })
      .count(),
  ).toBe(0);
  expect(await image.count()).toBe(0);
  expect(errors).toEqual([]);
});

/** Everything this browser stores for the dashboard. */
const stored = (page: Page) =>
  page.evaluate(async () => {
    const databases = await indexedDB.databases();
    const contents = await Promise.all(
      databases.map(async ({ name, version }) => {
        const database = await new Promise<IDBDatabase>((done, fail) => {
          const request = indexedDB.open(name!);
          request.onsuccess = () => done(request.result);
          request.onerror = () => fail(request.error);
        });
        const rows = await Promise.all(
          [...database.objectStoreNames].map(
            (store) =>
              new Promise<unknown[]>((done) => {
                const request = database
                  .transaction(store)
                  .objectStore(store)
                  .getAll();
                request.onsuccess = () => done(request.result);
              }),
          ),
        );
        database.close();
        return [name, { version, rows: rows.flat() }] as const;
      }),
    );
    return {
      databases: Object.fromEntries(contents),
      local: { ...localStorage },
      session: { ...sessionStorage },
    };
  });

test('a delivered text survives a reload, sealed in its own database, until mirroring goes off or the browser is forgotten', async () => {
  const fixture = await createFixture();
  const { page, errors } = fixture;
  await pairRendered(fixture);
  await goHome(page);
  const textKey = 'A'.repeat(43);
  const sync = async (state?: string) => {
    await fixture.publishAll([], state ? undefined : textKey, state);
    await checkPairing(page);
  };
  const push = async (text: string) => {
    const box = page.getByRole('textbox', { name: 'Text or link' });
    await box.fill(text);
    await box.press('Enter');
    await page.getByText('Waiting for phone').waitFor();
    fixture.collectTexts();
    await checkPairing(page);
    await page.getByText('Delivered').waitFor();
  };
  const sentTexts = async () =>
    (await stored(page)).databases['phone-relay-sent-texts']!.rows;
  await sync();
  await push('Synthetic secret');

  const storage = await stored(page);
  expect(storage.databases['phone-relay-sent-texts']!.rows).toHaveLength(1);
  // An upgrade of the pairing's database would wait for every tab left open.
  expect(storage.databases['phone-relay-pairing']!.version).toBe(2);
  expect(JSON.stringify(storage)).not.toContain('Synthetic secret');
  expect(JSON.stringify(storage)).not.toContain(textKey);

  await page.reload();
  await page.getByText('Synthetic secret').waitFor();
  await page.getByText('Delivered').waitFor();

  await sync('stopped');
  await page
    .getByRole('heading', { name: 'Mirroring off on the phone' })
    .waitFor();
  await expect.poll(sentTexts).toEqual([]);
  await sync();
  await page.getByText('No notifications').waitFor();
  expect(await page.getByText('Synthetic secret').count()).toBe(0);

  await push('Another secret');
  await forgetBrowser(page);
  await waitUnpaired(page);
  await expect.poll(sentTexts).toEqual([]);
  expect(errors).toEqual([]);
}, 60_000);

test('a muted app’s notifications stay hidden over a reload, never flash, and leave nothing in browser storage', async () => {
  const fixture = await createFixture();
  const { page, errors } = fixture;
  await pairRendered(fixture);
  await goHome(page);
  const textKey = 'A'.repeat(43);
  const notification = (id: string, appName: string) => ({
    id,
    appName,
    appId: `id-of-${appName}`,
    title: `${appName} title`,
    body: `${appName} body`,
    notificationTime: 1,
    truncated: false,
  });
  await fixture.publishAll(
    [
      notification('a', 'Noisy'),
      notification('b', 'Noisy'),
      notification('c', 'Mail'),
    ],
    textKey,
    'synced',
    { mutes: true },
  );
  await checkPairing(page);
  await page.getByText('Mail title').waitFor();
  const before = await stored(page);
  await page.getByRole('button', { name: 'Mute Noisy' }).first().click();
  await page.getByRole('dialog', { name: 'Mute Noisy?' }).waitFor();
  await page.getByRole('button', { name: 'Mute', exact: true }).click();
  await expect.poll(() => page.getByText('Noisy title').count()).toBe(0);
  await expect.poll(fixture.waitingMutes).toBe(1);

  // Sees every change of the page, also one that is gone before the next frame.
  await page.addInitScript(() => {
    const seen = { muted: false, other: false };
    Object.assign(window, { seen });
    new MutationObserver(() => {
      const text = document.body?.textContent ?? '';
      seen.muted ||= text.includes('Noisy title');
      seen.other ||= text.includes('Mail title');
    }).observe(document, {
      childList: true,
      subtree: true,
      characterData: true,
    });
  });
  const seen = () =>
    page.evaluate(() => (window as unknown as { seen: object }).seen);
  await page.reload();
  await page.getByText('Mail title').waitFor();
  await checkPairing(page);
  expect(await seen()).toEqual({ muted: false, other: true });
  expect(await stored(page)).toEqual(before);

  fixture.collectMutes();
  await checkPairing(page);
  await page.getByText('Noisy title').first().waitFor();
  expect(errors).toEqual([]);
}, 60_000);

test('the push box stays in view above many notifications, and the chat opens at its newest text', async () => {
  const fixture = await createFixture();
  const { page, errors } = fixture;
  await page.setViewportSize({ width: 1280, height: 720 });
  await pairRendered(fixture);
  await goHome(page);
  const publish = async (...texts: string[]) => {
    await fixture.publishAll(
      [
        ...Array.from({ length: 30 }, (_, index) => ({
          id: `n${index}`,
          appName: 'Synthetic',
          title: `Notification ${index}`,
          body: 'Body',
          notificationTime: 1_000 - index,
          truncated: false,
        })),
        ...texts.map((body, index) => ({
          id: `t${index}`,
          appName: '',
          title: '',
          body,
          notificationTime: 2_000 + index,
          truncated: false,
          pushedText: true,
        })),
      ],
      'A'.repeat(43),
    );
    await checkPairing(page);
  };
  const box = page.getByRole('textbox', { name: 'Text or link' });
  /** Whether a click in the middle of the box would reach it. */
  const reachable = () =>
    box.evaluate((element) => {
      const { x, y, width, height } = element.getBoundingClientRect();
      return (
        document.elementFromPoint(x + width / 2, y + height / 2) === element
      );
    });
  await publish();
  await page.getByText('Notification 29').waitFor({ state: 'attached' });
  expect(await reachable()).toBe(true);
  await box.fill('line\n'.repeat(40));
  expect(await reachable()).toBe(true);
  await box.fill('');

  const long = 'A line of the text\n'.repeat(20);
  await publish(long, long, long);
  await page.getByRole('button', { name: 'Show more' }).nth(2).waitFor();
  // The notifications pass over it while the chat opens.
  await expect.poll(reachable).toBe(true);
  await expect
    .poll(() =>
      page
        .getByRole('list', { name: 'Pushed texts' })
        .evaluate((list) =>
          Math.round(list.scrollHeight - list.clientHeight - list.scrollTop),
        ),
    )
    .toBeLessThanOrEqual(1);
  expect(errors).toEqual([]);
}, 60_000);

// Writes the README's dashboard screenshots to the folder DASHBOARD_SCREENSHOTS names.
test.runIf(process.env.DASHBOARD_SCREENSHOTS)(
  'captures the dashboard with made-up notifications',
  async () => {
    const fixture = await createFixture();
    const { page, errors } = fixture;
    await pairRendered(fixture);
    const minute = 60_000;
    const samples = [
      [
        'Bank',
        '#0b7a75',
        'Confirm your sign-in',
        'Your one-time code is 482913.',
        1,
      ],
      [
        'Messages',
        '#1a73e8',
        'Sam',
        'Running ten minutes late, save me a seat.',
        2,
      ],
      [
        'Mail',
        '#d93025',
        'Your order has shipped',
        'Arriving Thursday between 9:00 and 13:00.',
        18,
      ],
      ['Calendar', '#188038', 'Team standup', 'Starts at 10:00 in Room 2', 41],
      [
        'Weather',
        '#f29900',
        'Rain this afternoon',
        'Showers likely after 16:00.',
        130,
      ],
    ] as const;
    const icons = await page.evaluate(
      (apps) =>
        apps.map(([name, colour]) => {
          const canvas = document.createElement('canvas');
          canvas.width = canvas.height = 48;
          const draw = canvas.getContext('2d')!;
          draw.fillStyle = colour;
          draw.beginPath();
          draw.roundRect(0, 0, 48, 48, 12);
          draw.fill();
          draw.fillStyle = '#fff';
          draw.font = '600 28px sans-serif';
          draw.textAlign = 'center';
          draw.textBaseline = 'middle';
          draw.fillText(name[0]!, 24, 26);
          return canvas.toDataURL('image/png').split(',')[1]!;
        }),
      samples.map(([name, colour]) => [name, colour] as const),
    );
    const now = Date.now();
    await fixture.publishAll(
      [
        ...samples.map(([appName, , title, body, age], index) => ({
          id: `sample-${index}`,
          appName,
          title,
          body,
          notificationTime: now - age * minute,
          truncated: false,
          appIcon: icons[index]!,
        })),
        {
          id: 'sample-text',
          appName: '',
          title: '',
          body: 'Recipe for tonight: https://example.com/pumpkin-soup',
          notificationTime: now - 25 * minute,
          truncated: false,
          pushedText: true,
        },
      ],
      'A'.repeat(43),
    );
    await checkPairing(page);
    await page.getByText('Rain this afternoon').waitFor();
    const box = page.getByRole('textbox', { name: 'Text or link' });
    await box.fill('Packing list: tent, stove, matches, a torch each');
    await box.press('Enter');
    await page.getByText('Waiting for phone').waitFor();
    fixture.collectTexts();
    await checkPairing(page);
    await page.getByText('Delivered').waitFor();
    await box.blur();
    await page.setViewportSize({ width: 1280, height: 720 });
    for (const colorScheme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme });
      await page.mouse.move(0, 0);
      await page.screenshot({
        path: resolve(
          process.env.DASHBOARD_SCREENSHOTS!,
          `dashboard-${colorScheme}.png`,
        ),
      });
    }
    expect(errors).toEqual([]);
  },
);
