import {
  afterEach,
  beforeEach,
  expect,
  onTestFinished,
  test,
  vi,
} from 'vitest';
import {
  chmod,
  mkdir,
  mkdtemp,
  readFile,
  rm,
  stat,
  writeFile,
} from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { once } from 'node:events';
import { request as httpRequest } from 'node:http';
import { connect, type Socket } from 'node:net';
import { randomUUID } from 'node:crypto';
import { DatabaseSync } from 'node:sqlite';
import { createReadStream, existsSync } from 'node:fs';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { createInterface } from 'node:readline';
import { chromium } from 'playwright';
import { createServer as createViteServer } from 'vite';
import { importJWK, CompactEncrypt } from 'jose';
import { createPairingReceiver } from '../../src/tailnet/server.js';
import { PairingStore } from '../../src/tailnet/pairingStore.js';
import { digest } from '../../src/tailnet/validation.js';
import {
  loginRefusedCode,
  protocol,
  type Approval,
  type ApprovalProof,
  type EnrollmentCode,
  type PairingResult,
  type PublicKey,
} from '../../src/tailnet/contracts.js';
import {
  acceptPhoneApproval,
  browserPairingCode,
  newBrowserIdentity,
  type PairedBrowser,
} from '../../src/web/mirroringPairing.js';
import {
  MirroringLifetime,
  type NotificationView,
} from '../../src/web/mirroringLifetime.js';
import {
  softwarePhone as createSoftwarePhone,
  type SoftwarePhone,
} from './softwarePhone.js';

const origin = 'https://skylab.example.ts.net';
const owner = 'configured-owner';
const ownerLogin = 'owner@example.com';
const artifactDirectory =
  process.env.INTEROP_ARTIFACT_DIRECTORY ?? '/tmp/opencode';

test('private receiver CSP allows only its own origin, without arbitrary scripts', async () => {
  const response = await fetch(endpoint, {
    headers: { Host: new URL(origin).host },
  });
  const policy = response.headers.get('Content-Security-Policy')!;
  expect(policy).toContain("script-src 'self';");
  expect(policy).toContain("connect-src 'self';");
  expect(policy).not.toMatch(/https?:/);
  expect(policy).not.toContain("'unsafe-inline'");
  expect(policy).not.toContain("'unsafe-eval'");
});

test('the receiver serves sessions with 64 idle connections and closes them at the header timeout', async () => {
  const port = Number(new URL(endpoint).port);
  const idle = await Promise.all(
    Array.from(
      { length: 64 },
      () =>
        new Promise<Socket>((ready, fail) => {
          const socket = connect(port, '127.0.0.1', () => ready(socket));
          // Read the 408 so the socket can reach 'close'.
          socket.resume();
          socket.once('error', fail);
        }),
    ),
  );
  try {
    const closed = Promise.all(idle.map((socket) => once(socket, 'close')));
    const started = Date.now();
    expect((await call('/session', undefined, null)).status).toBe(401);
    expect((await call('/session')).status).toBe(200);
    await closed;
    expect(Date.now() - started).toBeLessThan(12_500);
  } finally {
    for (const socket of idle) socket.destroy();
  }
}, 20_000);

test('a ninth concurrent record or snapshot request waits for one of eight slots, while other routes still serve', async () => {
  // Owner publications that send headers but withhold the body hold a large-body slot.
  const held = Array.from({ length: 8 }, () => {
    const upload = httpRequest(`${endpoint}/api/mirroring/records`, {
      method: 'POST',
      headers: {
        host: new URL(origin).host,
        'tailscale-user-login': token,
        'content-type': 'application/json',
        'content-length': '1000',
      },
    });
    upload.on('error', () => {});
    upload.flushHeaders();
    return upload;
  });
  try {
    // Let the held uploads authenticate and take their slots.
    await new Promise((settle) => setTimeout(settle, 300));
    let answered = false;
    const queued = call('/snapshots').then((result) => {
      answered = true;
      return result;
    });
    expect((await call('/session')).status).toBe(200);
    await new Promise((settle) => setTimeout(settle, 500));
    expect(answered).toBe(false);
    held[0]!.destroy();
    expect((await queued).status).toBeGreaterThanOrEqual(400);
  } finally {
    for (const upload of held) upload.destroy();
  }
}, 20_000);

test('an unreadable dashboard file returns a server error and the receiver keeps serving', async () => {
  const web = join(directory, 'web');
  await mkdir(web);
  await writeFile(join(web, 'locked.js'), 'export {};');
  await chmod(join(web, 'locked.js'), 0o000);
  await stop();
  await start({}, web);
  const diagnostic = vi.spyOn(console, 'error').mockImplementation(() => {});
  onTestFinished(() => diagnostic.mockRestore());
  const locked = await new Promise<{ status: number; body: string }>(
    (resolve, reject) => {
      const request = httpRequest(
        `${endpoint}/locked.js?browserId=private`,
        { headers: { Host: new URL(origin).host } },
        (response) => {
          const chunks: Buffer[] = [];
          response.on('data', (chunk) => chunks.push(chunk));
          response.on('end', () =>
            resolve({
              status: response.statusCode!,
              body: Buffer.concat(chunks).toString('utf8'),
            }),
          );
          response.on('error', reject);
        },
      );
      request.on('error', reject);
      request.end();
    },
  );
  expect(locked.status).toBe(500);
  expect(JSON.parse(locked.body)).toEqual({
    error: 'Mirroring operation failed',
  });
  expect(diagnostic).toHaveBeenCalledExactlyOnceWith(
    expect.stringMatching(/^GET \/locked\.js failed: EACCES/),
  );
  // A refusal is an answer, not a failure.
  expect((await call('/session?browserId=', undefined, null)).status).toBe(401);
  expect(diagnostic).toHaveBeenCalledOnce();
  expect((await call('/session?browserId=')).status).toBe(200);
});

test('an upload cut off by its phone is not logged as a failure', async () => {
  const diagnostic = vi.spyOn(console, 'error').mockImplementation(() => {});
  onTestFinished(() => diagnostic.mockRestore());
  const upload = httpRequest(`${endpoint}/api/mirroring/records`, {
    method: 'POST',
    headers: {
      host: new URL(origin).host,
      'tailscale-user-login': token,
      'content-type': 'application/json',
      'content-length': '1000',
    },
  });
  upload.on('error', () => {});
  const received = once(receiver.server, 'request');
  upload.flushHeaders();
  const [, response] = await received;
  const closed = once(response, 'close');
  upload.destroy();
  await closed;
  await new Promise((settle) => setTimeout(settle, 50));
  expect(diagnostic).not.toHaveBeenCalled();
});

test('the page and the session name the same dashboard, which changes only with its files', async () => {
  const web = join(directory, 'web');
  await mkdir(join(web, 'assets'), { recursive: true });
  await writeFile(join(web, 'index.html'), '<head></head>');
  await writeFile(join(web, 'assets', 'theme.js'), 'first');
  const restart = async () => {
    await stop();
    await start({}, web);
  };
  const pageDashboard = async () => {
    const response = await new Promise<string>((resolve, reject) => {
      httpRequest(
        endpoint,
        { headers: { Host: new URL(origin).host } },
        async (page) => resolve(Buffer.concat(await page.toArray()).toString()),
      )
        .on('error', reject)
        .end();
    });
    return /name="dashboard-version" content="([^"]+)"/.exec(response)?.[1];
  };
  const session = async (after = '') =>
    (await call(`/session?browserId=${after && `&after=${after}`}`)).body;

  await restart();
  const first = await session();
  expect(first.dashboard).toMatch(/^[\w-]{43}$/);
  expect(await pageDashboard()).toBe(first.dashboard);

  // A deploy that leaves the dashboard alone.
  await restart();
  expect((await session()).dashboard).toBe(first.dashboard);

  // A tab still waiting on the replaced receiver's session hears at once.
  await writeFile(join(web, 'assets', 'theme.js'), 'second');
  await restart();
  const second = await session(first.version);
  expect(second.dashboard).toMatch(/^[\w-]{43}$/);
  expect(second.dashboard).not.toBe(first.dashboard);
  expect(await pageDashboard()).toBe(second.dashboard);
}, 10_000);

test('the session names the receiver’s build only when the receiver knows it', async () => {
  const session = async () => (await call('/session?browserId=')).body;
  expect(await session()).not.toHaveProperty('build');
  const build = { commit: 'a'.repeat(40), builtAt: '2026-12-13T00:06:00Z' };
  await stop();
  await start({ build });
  expect((await session()).build).toEqual(build);
});

test('dashboard theme and generated styles run under the actual receiver CSP without allowing untrusted styles', async () => {
  function getAsset(path: string) {
    return new Promise<Response>((resolve, reject) => {
      const request = httpRequest(
        new URL(path, endpoint),
        { headers: { Host: new URL(origin).host } },
        (response) => {
          const chunks: Buffer[] = [];
          response.on('data', (chunk) => chunks.push(chunk));
          response.on('end', () =>
            resolve(
              new Response(Buffer.concat(chunks).toString('utf8'), {
                status: response.statusCode!,
                headers: response.headers as Record<string, string>,
              }),
            ),
          );
          response.on('error', reject);
        },
      );
      request.on('error', reject);
      request.end();
    });
  }
  const response = await getAsset('/');
  const policy = response.headers.get('Content-Security-Policy')!;
  const html = await response.text();
  expect(response.status, html).toBe(200);
  const nonce = /name="style-nonce" content="([^"]+)"/.exec(html)?.[1];
  expect(nonce).toBeDefined();
  expect(policy).toContain(`'nonce-${nonce}'`);
  const next = await getAsset('/');
  expect(await next.text()).not.toContain(`content="${nonce}"`);
  const browser = await chromium.launch({ headless: true });
  try {
    const page = await browser.newPage();
    await page.addInitScript(() => {
      localStorage.setItem('phone-relay-theme', 'dark');
      Object.assign(window, { cspViolations: [] as string[] });
      document.addEventListener('securitypolicyviolation', (event) => {
        (window as unknown as { cspViolations: string[] }).cspViolations.push(
          event.effectiveDirective,
        );
      });
    });
    await page.route('**/*', async (route) => {
      const path = new URL(route.request().url()).pathname;
      if (path === '/')
        return route.fulfill({
          body: html,
          contentType: 'text/html',
          headers: { 'Content-Security-Policy': policy },
        });
      // Without Tailscale Serve there is no owner: the page offers to try again.
      if (path.startsWith('/api/')) return route.abort();
      if (route.request().url().startsWith(endpoint)) {
        const resource = await getAsset(path);
        return route.fulfill({
          body: Buffer.from(await resource.arrayBuffer()),
          status: resource.status,
          headers: Object.fromEntries(resource.headers),
        });
      }
      return route.abort();
    });
    await page.goto(endpoint);
    await page
      .getByRole('button', { name: 'Try again', exact: true })
      .waitFor();
    await page.getByRole('button', { name: 'Settings', exact: true }).click();
    const themeControl = page.getByRole('combobox', {
      name: 'Theme',
      exact: true,
    });
    await themeControl.click();
    await page.getByRole('option', { name: 'Light', exact: true }).waitFor();
    expect(
      await page
        .locator('body')
        .evaluate((body) => getComputedStyle(body).overflow),
    ).toBe('hidden');
    await page.getByRole('option', { name: 'Light', exact: true }).click();
    await themeControl.click();
    await page.getByRole('option', { name: 'Dark', exact: true }).click();
    await page.keyboard.press('Escape');
    await page
      .getByRole('dialog', { name: 'Settings', exact: true })
      .waitFor({ state: 'hidden' });
    const result = await page.evaluate(() => ({
      theme: document.documentElement.dataset.theme,
      background: getComputedStyle(document.documentElement).backgroundColor,
      violations: (window as unknown as { cspViolations: string[] })
        .cspViolations,
    }));
    expect(result).toEqual({
      theme: 'dark',
      background: 'rgb(17, 19, 22)',
      violations: [],
    });
    expect(
      await page
        .getByRole('button', { name: 'Try again', exact: true })
        .evaluate((button) => getComputedStyle(button).backgroundColor),
    ).toBe('rgb(163, 195, 250)');
    expect(await page.locator('style[data-emotion]').count()).toBeGreaterThan(
      0,
    );
    expect(
      await page
        .locator('style[data-emotion]')
        .evaluateAll((styles) =>
          styles.every((style) => (style as HTMLStyleElement).nonce !== ''),
        ),
    ).toBe(true);
    await page.evaluate(async () => {
      const rogue = document.createElement('style');
      rogue.textContent = 'body { display: none !important }';
      document.head.append(rogue);
      await new Promise((resolve) =>
        requestAnimationFrame(() => requestAnimationFrame(resolve)),
      );
    });
    expect(
      await page
        .getByRole('button', { name: 'Try again', exact: true })
        .isVisible(),
    ).toBe(true);
    expect(
      await page.evaluate(
        () => (window as unknown as { cspViolations: string[] }).cspViolations,
      ),
    ).toContain('style-src-elem');
    await page.route('**/assets/*.js', (route) =>
      route.fulfill({ body: '', contentType: 'text/javascript' }),
    );
    await page.reload();
    expect(await page.locator('#root').textContent()).toBe('');
    expect(
      await page.evaluate(() => ({
        theme: document.documentElement.dataset.theme,
        background: getComputedStyle(document.documentElement).backgroundColor,
        violations: (window as unknown as { cspViolations: string[] })
          .cspViolations,
      })),
    ).toEqual({ theme: 'dark', background: 'rgb(17, 19, 22)', violations: [] });
  } finally {
    await browser.close();
  }
});
let now: number;
let directory: string;
let receiver: ReturnType<typeof createPairingReceiver>;
let endpoint: string;
let token: string;
let phone: SoftwarePhone;

const softwarePhone = () =>
  createSoftwarePhone({ origin, owner }, () => receiver.store);

async function start(
  options: Parameters<typeof createPairingReceiver>[1] = {},
  webDirectory = resolve('src/web/dist'),
) {
  receiver = createPairingReceiver(
    {
      origin,
      ownerId: owner,
      ownerLogin,
      databaseFile: join(directory, 'receiver.sqlite'),
      webDirectory,
    },
    { now: () => now, ...options },
  );
  receiver.server.listen(0, '127.0.0.1');
  await once(receiver.server, 'listening');
  const address = receiver.server.address();
  if (!address || typeof address === 'string')
    throw new Error('Test receiver did not start');
  endpoint = `http://127.0.0.1:${address.port}`;
}

async function stop() {
  const closed = once(receiver.server, 'close');
  receiver.server.close();
  receiver.server.closeAllConnections();
  await closed;
}

async function call(
  path: string,
  data?: unknown,
  authorization: string | null = token,
  headers: Record<string, string> = {},
) {
  return new Promise<{
    status: number;
    body: ReturnType<typeof JSON.parse>;
    headers: Headers;
  }>((resolve, reject) => {
    const request = httpRequest(
      `${endpoint}/api/mirroring${path}`,
      {
        method: data === undefined ? 'GET' : 'POST',
        headers: {
          host: new URL(origin).host,
          // Tailscale Serve attaches the requester's login; null is a request without one.
          ...(authorization ? { 'tailscale-user-login': authorization } : {}),
          'content-type': 'application/json',
          ...headers,
        },
      },
      (response) => {
        const chunks: Buffer[] = [];
        response.on('data', (chunk) => chunks.push(chunk));
        response.on('end', () => {
          const responseHeaders = new Headers();
          for (const [key, value] of Object.entries(response.headers))
            if (value)
              responseHeaders.set(
                key,
                Array.isArray(value) ? value.join(',') : value,
              );
          resolve({
            status: response.statusCode!,
            body: JSON.parse(Buffer.concat(chunks).toString('utf8')),
            headers: responseHeaders,
          });
        });
        response.on('error', reject);
      },
    );
    request.on('error', reject);
    request.end(data === undefined ? undefined : JSON.stringify(data));
  });
}

async function enrollment(
  code: EnrollmentCode = receiver.store.issueEnrollment(),
  identity = phone,
) {
  return identity.enroll(code);
}

async function enroll() {
  expect((await call('/enroll', await enrollment())).status).toBe(200);
}

test('only a refused Tailscale login is marked as one', async () => {
  for (const login of [null, 'someone-else@example.com']) {
    const refused = await call('/session', undefined, login);
    expect(refused.status).toBe(login ? 403 : 401);
    expect(refused.body.code).toBe(loginRefusedCode);
  }
  // The receiver knows no phone, and no browser is a recipient.
  const unknownPhone = await call('/snapshots', { jws: 'x.y.z' });
  expect(unknownPhone.status).toBe(401);
  expect(unknownPhone.body.code).toBeUndefined();
  const notRecipient = await call('/records/record?browserId=browser');
  expect(notRecipient.status).toBe(403);
  expect(notRecipient.body.code).toBeUndefined();
});

test('a failed enrollment issue leaves no reserved output files, so a corrected run succeeds', async () => {
  await enroll();
  const admin = join(directory, 'admin');
  await mkdir(admin);
  const config = join(admin, 'config.json');
  await writeFile(
    config,
    JSON.stringify({
      origin,
      ownerId: owner,
      ownerLogin,
      databaseFile: join(directory, 'receiver.sqlite'),
    }),
  );
  const provision = (...args: string[]) =>
    promisify(execFile)(process.execPath, [
      resolve('src/tailnet/lib/provision.js'),
      config,
      ...args,
    ]);
  const outputs = ['enrollment-code.json', 'enrollment-code.png'].map((name) =>
    join(admin, name),
  );
  // An enrolled phone requires its installation ID before a replacement code issues.
  await expect(provision()).rejects.toThrow(
    'Explicit current installation required',
  );
  expect(outputs.map((file) => existsSync(file))).toEqual([false, false]);
  await provision(phone.installation);
  const code = JSON.parse(await readFile(outputs[0]!, 'utf8'));
  expect(code).toMatchObject({ type: 'enroll-phone', owner });
  expect((await stat(outputs[1]!)).size).toBeGreaterThan(0);
});

test('signed destruction works without account credentials, survives retries and cannot affect a replacement', async () => {
  await enroll();
  const profiles: PairedBrowser[] = [];
  const oldApprovals: { jws: string }[] = [];
  for (let index = 0; index < 2; index++) {
    const request = await pending();
    const signed = await approval(request.code);
    oldApprovals.push(signed);
    const accepted = await call('/approvals', signed);
    expect(accepted.status).toBe(200);
    profiles.push(await acceptPhoneApproval(request.profile, accepted.body));
    expect(
      (
        await call('/confirmations', {
          requestId: request.code.requestId,
          token: request.profile.confirmationToken,
        })
      ).status,
    ).toBe(200);
  }
  const {
    records: [record],
    snapshot,
  } = await phone.publish(
    [
      {
        id: 'reset-record',
        appName: 'Synthetic',
        title: 'Reset fixture',
        body: 'Synthetic private body',
        notificationTime: 1,
        truncated: false,
      },
    ],
    profiles,
  );
  expect((await call('/records', record)).status).toBe(200);
  expect((await call('/snapshots', snapshot)).status).toBe(200);
  const views: NotificationView[] = [];
  let profile = profiles[0]!;
  const browser = new MirroringLifetime(
    owner,
    origin,
    () => ({
      load: async () => ({ generation: 0, profile }),
      save: async (_owner, _generation, value) => {
        if (!('phoneKey' in value)) throw new Error('Paired profile required');
        profile = value;
        return true;
      },
      announceRevocation: () => {},
      onChange: () => () => {},
      forget: async () => {
        throw new Error('Reset test does not forget browser profiles');
      },
    }),
    async <T>(path: string): Promise<T> => {
      const response = await call(path);
      if (response.status !== 200)
        throw new Error('Synthetic request rejected');
      return response.body as T;
    },
    () => true,
  );
  browser.subscribe(() => views.push(browser.getSnapshot().notifications));
  await browser.check();
  expect(views.at(-1)).toMatchObject({
    status: 'synced',
    records: [{ body: 'Synthetic private body' }],
  });
  const reset = await phone.reset();
  expect(receiver.store.recipients()).toHaveLength(2);
  expect((await call('/reset', reset, null)).status).toBe(200);
  expect((await call('/session')).body).toMatchObject({
    phone: null,
    recipients: [],
  });
  await browser.check();
  expect(views.at(-1)).toEqual({ status: 'unpaired', records: [] });
  browser.close();
  expect(
    (await call(`/records/reset-record?browserId=${profile.browserId}`)).status,
  ).toBe(403);
  expect((await call('/snapshots', snapshot)).status).toBe(401);
  expect((await call('/records', record)).status).toBe(401);
  for (const old of oldApprovals)
    expect((await call('/approvals', old)).status).toBe(401);
  for (const route of [
    '/enroll',
    '/approvals',
    '/revocations',
    '/records',
    '/snapshots',
    '/pairings',
    '/confirmations',
  ]) {
    expect((await call(route, reset, null)).status).toBe(401);
    expect((await call(route, reset)).status).toBeGreaterThanOrEqual(400);
  }
  await stop();
  await start();
  expect((await call('/reset', reset, null)).body).toEqual({
    installation: phone.installation,
    reset: true,
  });
  const replacement = await softwarePhone();
  const newEnrollment = await enrollment(
    receiver.store.issueEnrollment(),
    replacement,
  );
  expect((await call('/enroll', newEnrollment)).status).toBe(200);
  expect((await call('/reset', reset, null)).status).toBe(200);
  expect((await call('/session')).body.phone.installation).toBe(
    replacement.installation,
  );
  expect((await call('/snapshots', snapshot)).status).toBe(401);
  expect((await call('/records', record)).status).toBe(401);
  for (const old of oldApprovals)
    expect((await call('/approvals', old)).status).toBe(401);
});

test('reset rejects substituted keys, context and extra authority, and waits out uncommitted enrollment', async () => {
  const code = receiver.store.issueEnrollment();
  const lateEnrollment = await enrollment(code);
  const enrollmentHash = digest(code.token);
  const reset = await phone.reset({ enrollmentHash });
  expect((await call('/reset', reset, null)).status).toBe(409);
  expect((await call('/enroll', lateEnrollment)).status).toBe(200);
  const attacker = await softwarePhone();
  const forged = await attacker.reset({
    installation: phone.installation,
    enrollmentHash,
  });
  expect((await call('/reset', forged, null)).status).toBe(403);
  for (const change of [
    { owner: 'other' },
    { origin: 'https://other.example.ts.net' },
    { type: 'approve-browser' },
    { records: [] },
    { epoch: 2 },
    { expiresAt: 1 },
  ]) {
    expect(
      (
        await call(
          '/reset',
          await phone.reset({ enrollmentHash, ...change }),
          null,
        )
      ).status,
    ).toBeGreaterThanOrEqual(400);
  }
  expect(
    (await call('/reset', { jws: reset.jws + 'broken' }, null)).status,
  ).toBe(401);
  expect(
    (await call('/reset', reset, null, { origin: 'https://evil.example' }))
      .status,
  ).toBe(403);
  expect((await call('/reset', undefined, null)).status).toBe(401);
  expect(receiver.store.phone()?.installation).toBe(phone.installation);
  expect((await call('/reset', reset, null)).status).toBe(200);
  expect((await call('/enroll', lateEnrollment)).status).toBe(409);

  const neverEnrolled = await softwarePhone();
  const unused = receiver.store.issueEnrollment();
  const abandonedEnrollment = await enrollment(unused, neverEnrolled);
  const abandonedReset = await neverEnrolled.reset({
    enrollmentHash: digest(unused.token),
  });
  expect((await call('/reset', abandonedReset, null)).status).toBe(409);
  now = unused.expiresAt;
  expect((await call('/reset', abandonedReset, null)).status).toBe(200);
  expect((await call('/enroll', abandonedEnrollment)).status).toBe(410);
});

async function pending(publicKey?: PublicKey) {
  const browser = await newBrowserIdentity(owner, origin);
  if (publicKey) {
    browser.publicKey = publicKey;
    browser.browserId = publicKey.kid;
  }
  const result = await call('/pairings', {
    browserId: browser.browserId,
    publicKey: browser.publicKey,
    commitment: browser.commitment,
    confirmationCommitment: browser.confirmationCommitment,
  });
  expect(result.status).toBe(200);
  return browserPairingCode(browser, result.body as PairingResult);
}

function approval(
  request: PairingResult | ReturnType<typeof browserPairingCode>['code'],
  overrides: Partial<Approval> = {},
  proofOverrides: Partial<ApprovalProof> = {},
) {
  return phone.approve(
    { secret: 'unknown-secret', ...request },
    overrides,
    proofOverrides,
  );
}

beforeEach(async () => {
  now = Date.parse('2026-11-05T12:00:00Z');
  await mkdir(artifactDirectory, { recursive: true });
  directory = await mkdtemp(join(artifactDirectory, 'secure-pairing-'));
  token = ownerLogin;
  phone = await softwarePhone();
  await start();
});
afterEach(async () => {
  await stop();
  await rm(directory, { recursive: true, force: true });
});

test('the owner’s Tailscale login is required on every owner route and any other login is refused', async () => {
  // Serve sends no login for a tagged device, so it is refused like a missing header.
  for (const path of ['/session', '/pairings/missing'])
    expect((await call(path, undefined, null)).status).toBe(401);
  for (const path of [
    '/enroll',
    '/pairings',
    '/approvals',
    '/confirmations',
    '/pairings/missing/cancel',
  ])
    expect((await call(path, {}, null)).status).toBe(401);
  expect((await call('/session', undefined, '')).status).toBe(401);
  for (const login of [
    'someone@example.com',
    'Owner@example.com',
    `${ownerLogin}, someone@example.com`,
  ])
    expect((await call('/session', undefined, login)).status).toBe(403);
  // A Firebase-era bearer token is no longer owner identity.
  expect(
    (
      await call('/session', undefined, null, {
        authorization: 'Bearer synthetic-test-token',
      })
    ).status,
  ).toBe(401);
  const valid = await call('/session');
  expect(valid.status).toBe(200);
  expect(valid.body).toMatchObject({
    owner,
    phone: null,
    recipients: [],
  });
  expect(JSON.stringify(valid.body)).not.toContain(ownerLogin);
});

test('a receiver without an owner login does not start', () => {
  for (const ownerLogin of ['', undefined])
    expect(() =>
      createPairingReceiver({
        origin,
        ownerId: owner,
        ownerLogin: ownerLogin as string,
        databaseFile: join(directory, 'no-login.sqlite'),
      }),
    ).toThrow('Owner Tailscale login required');
});

test('tailnet access, old owner headers and browser sign-in cannot bootstrap without operator authority', async () => {
  expect(
    (
      await call('/session', undefined, null, {
        'X-Prototype-Owner': 'synthetic-owner',
      })
    ).status,
  ).toBe(401);
  const data = await enrollment();
  expect(
    (await call('/enroll', { ...data, token: 'A'.repeat(43) })).status,
  ).not.toBe(200);
  expect(receiver.store.phone()).toBeNull();
  const browser = await newBrowserIdentity(owner, origin);
  expect(
    await call('/pairings', {
      browserId: browser.browserId,
      publicKey: browser.publicKey,
      commitment: browser.commitment,
      confirmationCommitment: browser.confirmationCommitment,
    }),
  ).toMatchObject({ status: 409, body: { error: 'Enroll the phone first' } });
});

test('single-use enrollment is signed, durable and idempotent only for its exact active installation', async () => {
  const data = await enrollment();
  expect((await call('/enroll', data)).status).toBe(200);
  expect((await call('/enroll', data)).status).toBe(200);
  expect(receiver.store.phone()).toMatchObject({
    installation: phone.installation,
    sequence: 0,
    epoch: 0,
  });
  expect((await stat(join(directory, 'receiver.sqlite'))).mode & 0o077).toBe(0);
  await stop();
  await start();
  expect((await call('/session')).body.phone.installation).toBe(
    phone.installation,
  );
  expect((await call('/enroll', data)).status).toBe(200);
  expect(() => receiver.store.issueEnrollment()).toThrow(
    'Explicit current installation',
  );
  const replacement = receiver.store.issueEnrollment(phone.installation);
  const nextPhone = await softwarePhone();
  expect(
    (await call('/enroll', await enrollment(replacement, nextPhone))).status,
  ).toBe(200);
  expect((await call('/enroll', data)).status).not.toBe(200);
});

test('enrollment code expires at the exact boundary and cannot be consumed by a different owner', async () => {
  const data = await enrollment();
  now += 600_000;
  expect((await call('/enroll', data)).status).toBe(410);
  expect(receiver.store.phone()).toBeNull();
  now -= 600_000;
  const wrongOwner = await phone.enroll(receiver.store.issueEnrollment(), {
    owner: 'wrong-owner',
  });
  expect((await call('/enroll', wrongOwner)).status).toBe(409);
});

test('Phone command enrollment preserves shape, key, signature and context rejection order', async () => {
  const token = 'a'.repeat(43);
  const command = {
    protocol,
    type: 'enroll-phone',
    origin,
    owner,
    installation: phone.installation,
    publicKey: phone.key,
    tokenHash: digest(token),
  };
  const otherPhone = await softwarePhone();
  const cases: [unknown, number, string][] = [
    [
      { token: 'invalid', jws: 'invalid' },
      400,
      'Enrollment code and signature required',
    ],
    [{ token, jws: 'invalid' }, 400, 'Signed enrollment required'],
    [{ token, jws: await phone.sign('{') }, 400, 'Signed enrollment required'],
    [{ token, jws: await phone.sign(null) }, 400, 'Signed enrollment required'],
    [
      {
        token,
        jws: await phone.sign({ ...command, publicKey: null, owner: 'other' }),
      },
      400,
      'Object required',
    ],
    [
      {
        token,
        jws: await phone.sign({
          ...command,
          publicKey: { ...phone.key, d: 'private' },
          owner: 'other',
        }),
      },
      400,
      'Public P-256 key required',
    ],
    [
      {
        token,
        jws: await phone.sign({ ...command, owner: 'other' }, 'wrong-context'),
      },
      401,
      'Valid phone signature required',
    ],
    [
      { token, jws: await otherPhone.sign(command) },
      401,
      'Valid phone signature required',
    ],
    [
      {
        token,
        jws: await phone.sign({
          ...command,
          owner: 'other',
          installation: '!',
        }),
      },
      409,
      'Wrong enrollment context',
    ],
    [
      {
        token,
        jws: await phone.sign({
          ...command,
          tokenHash: 'wrong',
          installation: '!',
        }),
      },
      409,
      'Wrong enrollment context',
    ],
    [
      { token, jws: await phone.sign({ ...command, installation: '!' }) },
      400,
      'Invalid identity',
    ],
  ];
  for (const [data, status, error] of cases)
    expect(await call('/enroll', data), error).toMatchObject({
      status,
      body: { error },
    });
  expect((await call('/session')).body.phone).toBeNull();
});

test('Phone commands distinguish missing enrollment from invalid signatures and collapse signed-payload errors', async () => {
  const paths = ['/approvals', '/records', '/snapshots'];
  const invalid = { jws: 'invalid' };
  for (const path of paths)
    expect(await call(path, invalid)).toMatchObject({
      status: 401,
      body: { error: 'Enrolled phone required' },
    });
  await enroll();
  const invalidSignatures = [
    invalid,
    { jws: await phone.sign('{') },
    { jws: await phone.sign(null) },
    { jws: await phone.sign([]) },
    { jws: await phone.sign({}, 'wrong-context') },
    { jws: await (await softwarePhone()).sign({}) },
  ];
  for (const path of paths) {
    expect(await call(path, { jws: 123 })).toMatchObject({
      status: 401,
      body: { error: 'Enrolled phone required' },
    });
    for (const data of invalidSignatures)
      expect(await call(path, data), path).toMatchObject({
        status: 401,
        body: { error: 'Valid phone signature required' },
      });
  }
});

test('Phone command approval preserves key, context, identity and encrypted-proof rejection order', async () => {
  await enroll();
  const { code } = await pending();
  const valid = await approval(code);
  const command = JSON.parse(
    Buffer.from(valid.jws.split('.')[1]!, 'base64url').toString('utf8'),
  );
  const proof = JSON.parse(command.proof);
  const recipientProof = (header: unknown) =>
    JSON.stringify({
      ...proof,
      recipients: [{ ...proof.recipients[0], header }],
    });
  const cases: [Record<string, unknown>, string][] = [
    [{ publicKey: null, owner: 'other' }, 'Object required'],
    [
      { publicKey: { ...code.publicKey, d: 'private' }, owner: 'other' },
      'Public P-256 key required',
    ],
    [{ owner: 'other', requestId: '!', proof: '{' }, 'Wrong approval context'],
    [{ requestId: '!', sequence: 1.5, proof: '{' }, 'Invalid identity'],
    [{ sequence: 1.5, proof: '{' }, 'Bounded encrypted approval required'],
    [{ proof: 'x'.repeat(16_385) }, 'Bounded encrypted approval required'],
    [{ proof: '{' }, 'JWE approval required'],
    [{ proof: 'null' }, 'JWE approval required'],
    [{ proof: '{}' }, 'Single-recipient encrypted approval required'],
    [
      { proof: JSON.stringify({ ...proof, recipients: [] }) },
      'Single-recipient encrypted approval required',
    ],
    [
      {
        proof: JSON.stringify({
          ...proof,
          protected: Buffer.from('{').toString('base64url'),
        }),
      },
      'JWE header required',
    ],
    [
      {
        proof: JSON.stringify({
          ...proof,
          protected: Buffer.from('[]').toString('base64url'),
        }),
      },
      'JWE header required',
    ],
    [
      { proof: JSON.stringify({ ...proof, unprotected: [] }) },
      'Object required',
    ],
    [{ proof: recipientProof([]) }, 'Object required'],
    [
      { proof: recipientProof({ ...proof.recipients[0].header, alg: 'dir' }) },
      'Unsupported approval encryption',
    ],
    [
      {
        proof: recipientProof({
          ...proof.recipients[0].header,
          crit: ['unsupported'],
        }),
      },
      'Unsupported approval encryption',
    ],
  ];
  for (const [overrides, error] of cases)
    expect(
      await call('/approvals', {
        jws: await phone.sign({ ...command, ...overrides }),
      }),
      error,
    ).toMatchObject({
      status: error === 'Wrong approval context' ? 409 : 400,
      body: { error },
    });
  expect((await call(`/pairings/${code.requestId}`)).body.status).toBe(
    'pending',
  );
  expect((await call('/session')).body.phone).toMatchObject({
    sequence: 0,
    epoch: 0,
  });
});

test('Phone command notifications preserve context, metadata and encrypted-envelope rejection order', async () => {
  await enroll();
  const browser = await newBrowserIdentity(owner, origin);
  const { CompactEncrypt } = await import('jose');
  const jwe = await new CompactEncrypt(new TextEncoder().encode('synthetic'))
    .setProtectedHeader({
      alg: 'ECDH-ES+A128KW',
      enc: 'A128GCM',
      kid: browser.browserId,
    })
    .encrypt(await importJWK(browser.publicKey, 'ECDH-ES+A128KW'));
  const context = {
    protocol,
    origin,
    owner,
    installation: phone.installation,
    epoch: 0,
    revision: 1,
  };
  const record = {
    ...context,
    type: 'notification-record',
    id: 'opaque-record',
    envelopes: [{ browserId: browser.browserId, jwe }],
  };
  const snapshot = {
    ...context,
    type: 'notification-snapshot',
    state: 'synced',
    records: [],
  };
  const reference = { id: record.id, hash: 'a'.repeat(64) };
  const cases: [string, unknown, number, string][] = [
    [
      '/records',
      { ...record, owner: 'other', extra: true },
      409,
      'Wrong notification context',
    ],
    [
      '/records',
      { ...record, extra: true },
      400,
      'Bounded notification context required',
    ],
    [
      '/records',
      { ...record, epoch: -1 },
      400,
      'Bounded notification context required',
    ],
    [
      '/records',
      { ...record, id: '!', envelopes: [] },
      400,
      'Invalid identity',
    ],
    [
      '/records',
      { ...record, envelopes: [] },
      400,
      'Encrypted recipients required',
    ],
    [
      '/records',
      { ...record, envelopes: [...record.envelopes, ...record.envelopes] },
      400,
      'Bounded unique recipient envelope required',
    ],
    [
      '/records',
      {
        ...record,
        envelopes: [{ browserId: browser.browserId, jwe: 'invalid' }],
      },
      400,
      'Supported encrypted record required',
    ],
    [
      '/records',
      {
        ...record,
        envelopes: [{ browserId: browser.browserId, jwe: JSON.stringify({}) }],
      },
      400,
      'Supported encrypted record required',
    ],
    [
      '/snapshots',
      { ...snapshot, state: 'unknown' },
      400,
      'Bounded current manifest required',
    ],
    [
      '/snapshots',
      { ...snapshot, state: 'stopped', records: [reference] },
      400,
      'Bounded current manifest required',
    ],
    [
      '/snapshots',
      { ...snapshot, state: 'stopped', details: [] },
      400,
      'Only synchronized snapshots carry encrypted details',
    ],
    [
      '/snapshots',
      { ...snapshot, details: [] },
      400,
      'Encrypted recipients required',
    ],
    [
      '/snapshots',
      { ...snapshot, records: [reference, reference] },
      400,
      'Unique encrypted record reference required',
    ],
    [
      '/snapshots',
      { ...snapshot, records: [{ ...reference, revision: 2 }] },
      400,
      'Unique encrypted record reference required',
    ],
  ];
  for (const [path, command, status, error] of cases)
    expect(
      await call(path, { jws: await phone.sign(command) }),
      `${path}: ${error}`,
    ).toMatchObject({ status, body: { error } });
  expect((await call('/session')).body).toMatchObject({
    notificationRevision: 0,
    snapshotRevision: 0,
  });
});

test('Phone command enrollment accepts extra signed fields and retries only its original signed bytes', async () => {
  const data = await enrollment();
  const command = {
    ...JSON.parse(
      Buffer.from(data.jws.split('.')[1]!, 'base64url').toString('utf8'),
    ),
    extension: { synthetic: true },
  };
  const signed = {
    token: data.token,
    jws: await phone.sign(JSON.stringify(command, null, 2)),
  };
  const accepted = await call('/enroll', signed);
  expect(accepted).toMatchObject({
    status: 200,
    body: { phone: { installation: phone.installation, publicKey: phone.key } },
  });
  expect(await call('/enroll', signed)).toMatchObject({
    status: 200,
    body: accepted.body,
  });
  expect(
    await call('/enroll', { ...signed, jws: await phone.sign(command) }),
  ).toMatchObject({
    status: 409,
    body: { error: 'Enrollment code already consumed' },
  });
});

test('Phone command approval accepts extra signed fields and returns original signed bytes for verification and retry', async () => {
  await enroll();
  const { profile, code } = await pending();
  const valid = await approval(code);
  const command = {
    ...JSON.parse(
      Buffer.from(valid.jws.split('.')[1]!, 'base64url').toString('utf8'),
    ),
    extension: { synthetic: true },
  };
  const data = {
    jws: await phone.sign(JSON.stringify(command, null, 2)),
  };
  const accepted = await call('/approvals', data);
  expect(accepted).toMatchObject({
    status: 200,
    body: { status: 'approved', approvalJws: data.jws },
  });
  expect(await acceptPhoneApproval(profile, accepted.body)).toMatchObject({
    installation: phone.installation,
    phoneKey: phone.key,
  });
  expect(await call('/approvals', data)).toMatchObject({
    status: 200,
    body: accepted.body,
  });
  expect(
    await call('/approvals', { jws: await phone.sign(command) }),
  ).toMatchObject({
    status: 409,
    body: { error: 'Pairing cancelled, consumed or expired' },
  });
  expect((await call(`/pairings/${code.requestId}`)).body.approvalJws).toBe(
    data.jws,
  );
});

test('the browser keeps the name the phone gave it, and only a plain bounded one', async () => {
  await enroll();
  for (const [given, kept] of [
    ['Laptop Chromium', 'Laptop Chromium'],
    ['  Work Firefox  ', 'Work Firefox'],
    [undefined, undefined],
    ['', undefined],
    ['x'.repeat(41), undefined],
    ['Bad\u0007name', undefined],
    ['Bidi\u202ename', undefined],
    [42, undefined],
  ] as const) {
    const { profile, code } = await pending();
    const accepted = await call(
      '/approvals',
      await approval(
        code,
        {},
        // A malformed name, such as a number, comes from a faulty phone.
        (given === undefined ? {} : { name: given }) as Partial<ApprovalProof>,
      ),
    );
    const paired = await acceptPhoneApproval(profile, accepted.body);
    expect(paired.name).toBe(kept);
    expect('name' in paired).toBe(kept !== undefined);
    await call('/confirmations', {
      requestId: code.requestId,
      token: profile.confirmationToken,
    });
  }
});

test('actual encrypted approval pins the phone without exposing the binding secret to the receiver', async () => {
  await enroll();
  const { profile, code } = await pending();
  const accepted = await call('/approvals', await approval(code));
  expect(accepted.status).toBe(200);
  const paired = await acceptPhoneApproval(profile, accepted.body);
  expect(receiver.store.recipients()).toEqual([]);
  const confirmation = {
    requestId: code.requestId,
    token: profile.confirmationToken,
  };
  expect((await call('/confirmations', confirmation)).body.status).toBe(
    'paired',
  );
  expect((await call('/confirmations', confirmation)).body.status).toBe(
    'paired',
  );
  expect(receiver.store.recipients()).toHaveLength(1);
  expect(paired.phoneKey).toEqual(phone.key);
  expect(paired.installation).toBe(phone.installation);
  expect(paired.privateKey.extractable).toBe(false);
  await expect(
    crypto.subtle.exportKey('jwk', paired.privateKey),
  ).rejects.toThrow();
  expect(paired).not.toHaveProperty('secret');
  const database = Buffer.concat(
    await Promise.all(
      ['receiver.sqlite', 'receiver.sqlite-wal'].map((name) =>
        readFile(join(directory, name)),
      ),
    ),
  ).toString('utf8');
  expect(database).not.toContain(profile.secret);
  expect(database).not.toContain(token);
  expect(database).not.toContain('PRIVATE KEY');
});

test('only a signed complete notification snapshot becomes visible and exact retries preserve phone sync time', async () => {
  await enroll();
  const { profile, code } = await pending();
  expect((await call('/approvals', await approval(code))).status).toBe(200);
  await call('/confirmations', {
    requestId: code.requestId,
    token: profile.confirmationToken,
  });
  const context = {
    protocol,
    origin,
    owner,
    installation: phone.installation,
    epoch: 1,
    revision: 1,
  };
  const notification = {
    id: 'opaque-record',
    appName: 'Synthetic app',
    title: 'Private title',
    body: 'Private body',
    notificationTime: 123,
    truncated: false,
  };
  const recipient = [{ browserId: code.browserId, publicKey: code.publicKey }];
  const publication = await phone.publish([notification], recipient);
  // Built before anything lands, so both are revision 1. Encryption is randomised,
  // so the same notification encrypts to a conflicting record.
  const conflict = (await phone.publish([notification], recipient)).records[0];
  const record = publication.records[0]!.jws;
  const manifest = publication.snapshot.jws;
  expect((await call('/snapshots', { jws: manifest })).status).toBe(409);
  expect(
    (await call(`/snapshots?browserId=${code.browserId}`)).body.snapshot,
  ).toBeNull();
  expect((await call('/records', { jws: record })).status).toBe(200);
  expect((await call('/records', { jws: record })).status).toBe(200);
  expect((await call('/records', conflict)).status).toBe(409);
  const mismatched = await phone.sign({
    ...context,
    type: 'notification-snapshot',
    state: 'synced',
    records: [{ id: 'opaque-record', hash: '0'.repeat(64) }],
  });
  expect((await call('/snapshots', { jws: mismatched })).status).toBe(409);
  const committed = await call('/snapshots', { jws: manifest });
  expect(committed.status).toBe(200);
  expect(committed.body.acceptedAt).toBe(now);
  now += 1000;
  expect((await call('/snapshots', { jws: manifest })).body.acceptedAt).toBe(
    now - 1000,
  );
  const visible = await call(`/snapshots?browserId=${code.browserId}`);
  expect(visible.body.snapshot.jws).toBe(manifest);
  expect(
    (await call(`/records/opaque-record?browserId=${code.browserId}`)).body.jws,
  ).toBe(record);
  for (const path of ['/records', '/snapshots']) {
    expect((await call(path, { jws: manifest }, null)).status).toBe(401);
    expect(
      (await call(path, { jws: manifest }, 'someone@example.com')).status,
    ).toBe(403);
    expect(
      (
        await call(
          path,
          (
            await (
              await softwarePhone()
            ).publish([], [], {
              installation: phone.installation,
              state: 'stopped',
            })
          ).snapshot,
        )
      ).status,
    ).toBe(401);
  }
  const database = Buffer.concat(
    await Promise.all(
      ['receiver.sqlite', 'receiver.sqlite-wal'].map((name) =>
        readFile(join(directory, name)),
      ),
    ),
  ).toString('utf8');
  for (const text of ['Synthetic app', 'Private title', 'Private body'])
    expect(database).not.toContain(text);
  // A destructive stop must work while another browser awaits confirmation.
  const awaiting = await pending();
  expect((await call('/approvals', await approval(awaiting.code))).status).toBe(
    200,
  );
  const { snapshot: stopped } = await phone.publish([], [], {
    state: 'stopped',
  });
  expect((await call('/snapshots', stopped)).status).toBe(200);
  expect(
    (await call(`/records/opaque-record?browserId=${code.browserId}`)).status,
  ).toBe(404);
  expect((await call('/records', { jws: record })).status).toBe(409);
  expect((await call('/records', { jws: 'a'.repeat(524_288) })).status).toBe(
    413,
  );
});

test.each(['stopped', 'setup-required'])(
  '%s clears current and staged records during pending approval, survives restart and fences late commits without forgetting pairings',
  async (state) => {
    await enroll();
    const first = await pending();
    await call('/approvals', await approval(first.code));
    await call('/confirmations', {
      requestId: first.code.requestId,
      token: first.profile.confirmationToken,
    });
    const context = {
      protocol,
      origin,
      owner,
      installation: phone.installation,
      epoch: 1,
      revision: 1,
    };
    const jwe = await new CompactEncrypt(
      new TextEncoder().encode('Synthetic private content'),
    )
      .setProtectedHeader({
        alg: 'ECDH-ES+A128KW',
        enc: 'A128GCM',
        kid: first.code.browserId,
      })
      .encrypt(await importJWK(first.code.publicKey, 'ECDH-ES+A128KW'));
    const record = await phone.sign({
      ...context,
      type: 'notification-record',
      id: 'opaque',
      envelopes: [{ browserId: first.code.browserId, jwe }],
    });
    expect((await call('/records', { jws: record })).status).toBe(200);
    const manifest = await phone.sign({
      ...context,
      type: 'notification-snapshot',
      state: 'synced',
      records: [{ id: 'opaque', hash: digest(record) }],
    });
    expect((await call('/snapshots', { jws: manifest })).status).toBe(200);
    const staged = await phone.sign({
      ...context,
      revision: 2,
      type: 'notification-record',
      id: 'inflight',
      envelopes: [{ browserId: first.code.browserId, jwe }],
    });
    expect((await call('/records', { jws: staged })).status).toBe(200);
    const awaiting = await pending();
    await call('/approvals', await approval(awaiting.code));
    const cleared = await phone.sign({
      ...context,
      epoch: 2,
      revision: 3,
      type: 'notification-snapshot',
      state,
      records: [],
    });
    const accepted = await call('/snapshots', { jws: cleared });
    expect(accepted.status).toBe(200);
    await stop();
    await start();
    now += 1000;
    expect((await call('/snapshots', { jws: cleared })).body).toEqual(
      accepted.body,
    );
    expect((await call('/records', { jws: staged })).status).toBe(409);
    expect((await call('/snapshots', { jws: manifest })).status).toBe(409);
    expect(
      (await call(`/snapshots?browserId=${first.code.browserId}`)).body.snapshot
        .jws,
    ).toBe(cleared);
    expect(
      (await call('/session')).body.recipients.map(
        (entry: { browserId: string }) => entry.browserId,
      ),
    ).toEqual([first.code.browserId]);
    const db = new DatabaseSync(join(directory, 'receiver.sqlite'), {
      readOnly: true,
    });
    try {
      expect(
        db.prepare('SELECT count(*) AS count FROM notification_records').get()
          ?.count,
      ).toBe(0);
    } finally {
      db.close();
    }
    // Clearing is not revocation: both the existing recipient and the pending approval survive.
    expect(
      (
        await call('/confirmations', {
          requestId: awaiting.code.requestId,
          token: awaiting.profile.confirmationToken,
        })
      ).status,
    ).toBe(200);
    expect((await call('/session')).body.recipients).toHaveLength(2);
    const resumed = await phone.sign({
      ...context,
      epoch: 2,
      revision: 4,
      type: 'notification-snapshot',
      state: 'synced',
      records: [],
    });
    expect((await call('/snapshots', { jws: resumed })).status).toBe(200);
    expect((await call('/snapshots', { jws: cleared })).status).toBe(409);
  },
);

test('interrupted publication and discarded HTTP acknowledgements recover across receiver restart without replaying offline removals', async () => {
  await enroll();
  const { profile, code } = await pending();
  await call('/approvals', await approval(code));
  await call('/confirmations', {
    requestId: code.requestId,
    token: profile.confirmationToken,
  });
  const context = {
    protocol,
    origin,
    owner,
    installation: phone.installation,
    epoch: 1,
  };
  const { CompactEncrypt } = await import('jose');
  const encrypted = await new CompactEncrypt(
    new TextEncoder().encode('Synthetic private notification'),
  )
    .setProtectedHeader({
      alg: 'ECDH-ES+A128KW',
      enc: 'A128GCM',
      kid: code.browserId,
    })
    .encrypt(await importJWK(code.publicKey, 'ECDH-ES+A128KW'));
  const record = await phone.sign({
    ...context,
    revision: 1,
    type: 'notification-record',
    id: 'removed-offline',
    envelopes: [{ browserId: code.browserId, jwe: encrypted }],
  });
  async function discardAcknowledgement(path: string, jws: string) {
    await new Promise<void>((resolve, reject) => {
      const request = httpRequest(
        `${endpoint}/api/mirroring${path}`,
        {
          method: 'POST',
          headers: {
            host: new URL(origin).host,
            'tailscale-user-login': token,
            'content-type': 'application/json',
          },
        },
        (response) => {
          // The real receiver has committed; close without reading the acknowledgement body.
          const status = response.statusCode;
          response.destroy();
          if (status === 200) resolve();
          else reject(new Error('Synthetic publication was rejected'));
        },
      );
      request.on('error', reject);
      request.end(JSON.stringify({ jws }));
    });
  }
  await discardAcknowledgement('/records', record);
  await stop();
  await start();
  expect((await call('/records', { jws: record })).status).toBe(200);
  expect(
    (await call(`/snapshots?browserId=${code.browserId}`)).body.snapshot,
  ).toBeNull();
  const incomplete = await phone.sign({
    ...context,
    revision: 1,
    type: 'notification-snapshot',
    state: 'synced',
    records: [{ id: 'missing', revision: 1, hash: digest(record) }],
  });
  expect((await call('/snapshots', { jws: incomplete })).status).toBe(409);
  const current = await phone.sign({
    ...context,
    revision: 2,
    type: 'notification-snapshot',
    state: 'synced',
    records: [],
  });
  const acceptedAt = now;
  await discardAcknowledgement('/snapshots', current);
  await stop();
  await start();
  now += 10_000;
  expect((await call('/snapshots', { jws: current })).body.acceptedAt).toBe(
    acceptedAt,
  );
  expect((await call('/records', { jws: record })).status).toBe(409);
  const visible = await call(`/snapshots?browserId=${code.browserId}`);
  expect(visible.body.snapshot).toMatchObject({ jws: current, acceptedAt });
  const inspection = new DatabaseSync(join(directory, 'receiver.sqlite'), {
    readOnly: true,
  });
  try {
    expect(
      inspection
        .prepare('SELECT count(*) AS count FROM notification_records')
        .get()?.count,
    ).toBe(0);
  } finally {
    inspection.close();
  }
});

test('receiver wires daily maintenance without requests, retries safe failures and stops its timer on close', async () => {
  await stop();
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  await start();
  const maintain = vi.spyOn(receiver.store, 'maintainNotifications');
  const diagnostic = vi.spyOn(console, 'error').mockImplementation(() => {});
  try {
    await vi.advanceTimersByTimeAsync(86_400_000 - 1);
    expect(maintain).not.toHaveBeenCalled();
    maintain.mockImplementationOnce(() => {
      throw new Error('Synthetic storage failure');
    });
    await vi.advanceTimersByTimeAsync(1);
    expect(diagnostic).toHaveBeenCalledExactlyOnceWith(
      'Notification maintenance failed; retrying on the next daily check.',
    );
    await vi.advanceTimersByTimeAsync(86_400_000);
    expect(maintain).toHaveBeenCalledTimes(2);
    await stop();
    await vi.advanceTimersByTimeAsync(86_400_000);
    expect(maintain).toHaveBeenCalledTimes(2);
  } finally {
    if (receiver.server.listening) await stop();
    vi.useRealTimers();
    vi.restoreAllMocks();
    await start();
  }
});

test('independent maintenance expires content and sweeps abandoned staging without renewing or rewinding generations', async () => {
  await enroll();
  const { profile, code } = await pending();
  await call('/approvals', await approval(code));
  await call('/confirmations', {
    requestId: code.requestId,
    token: profile.confirmationToken,
  });
  const context = {
    protocol,
    origin,
    owner,
    installation: phone.installation,
    epoch: 1,
  };
  const jwe = await new CompactEncrypt(new TextEncoder().encode('synthetic'))
    .setProtectedHeader({
      alg: 'ECDH-ES+A128KW',
      enc: 'A128GCM',
      kid: code.browserId,
    })
    .encrypt(await importJWK(code.publicKey, 'ECDH-ES+A128KW'));
  const record = async (id: string, revision: number) => {
    const jws = await phone.sign({
      ...context,
      revision,
      type: 'notification-record',
      id,
      envelopes: [{ browserId: code.browserId, jwe }],
    });
    expect((await call('/records', { jws })).status).toBe(200);
    return { id, revision, hash: digest(jws) };
  };
  const manifest = (revision: number, records: unknown[]) =>
    phone.sign({
      ...context,
      revision,
      type: 'notification-snapshot',
      state: 'synced',
      records,
    });
  const active = await record('active', 1);
  const initial = await manifest(1, [active]);
  await call('/snapshots', { jws: initial });
  const firstSync = now;
  await record('orphan', 2);
  now += 60 * 60_000;
  expect(receiver.store.maintainNotifications()).toEqual({ deleted: 1 });
  expect(receiver.store.maintainNotifications()).toEqual({ deleted: 0 });
  expect(
    (await call(`/records/active?browserId=${code.browserId}`)).status,
  ).toBe(200);
  expect(
    (await call('/snapshots', { jws: await manifest(2, [active]) })).status,
  ).toBe(409);
  const renewal = await manifest(3, [active]);
  expect((await call('/snapshots', { jws: renewal })).body.acceptedAt).toBe(
    now,
  );
  const renewedAt = now;
  now = firstSync + 24 * 60 * 60_000;
  expect(receiver.store.maintainNotifications()).toEqual({ deleted: 0 });
  now = renewedAt + 24 * 60 * 60_000 - 1;
  expect(
    (await call(`/records/active?browserId=${code.browserId}`)).status,
  ).toBe(200);
  expect(receiver.store.maintainNotifications()).toEqual({ deleted: 0 });
  now++;
  expect(
    (await call(`/records/active?browserId=${code.browserId}`)).status,
  ).toBe(410);
  // Fresh staging must survive expiry of a different, formerly active publication.
  const fresh = await record('fresh', 4);
  const fault = new DatabaseSync(join(directory, 'receiver.sqlite'));
  try {
    fault.exec(
      "CREATE TRIGGER maintenance_failure BEFORE DELETE ON notification_records WHEN OLD.id='active' BEGIN SELECT RAISE(ABORT, 'Synthetic deletion failure'); END;",
    );
    expect(() => receiver.store.maintainNotifications()).toThrow(
      'Synthetic deletion failure',
    );
    expect(
      fault.prepare('SELECT count(*) AS count FROM notification_records').get()
        ?.count,
    ).toBe(2);
    fault.exec('DROP TRIGGER maintenance_failure');
  } finally {
    fault.close();
  }
  expect(receiver.store.maintainNotifications()).toEqual({ deleted: 1 });
  const inspection = new DatabaseSync(join(directory, 'receiver.sqlite'), {
    readOnly: true,
  });
  try {
    expect(
      inspection.prepare('SELECT id FROM notification_records').all(),
    ).toEqual([{ id: 'fresh' }]);
  } finally {
    inspection.close();
  }
  expect((await call('/snapshots', { jws: renewal })).body.acceptedAt).toBe(
    renewedAt,
  );
  expect(
    (await call('/snapshots', { jws: await manifest(4, [active]) })).status,
  ).toBe(409);
  expect(
    (await call('/snapshots', { jws: await manifest(4, [fresh]) })).status,
  ).toBe(200);
  expect(receiver.store.maintainNotifications()).toEqual({ deleted: 0 });
  expect(
    (await call(`/records/fresh?browserId=${code.browserId}`)).status,
  ).toBe(200);
  const empty = await manifest(5, []);
  now++;
  expect((await call('/snapshots', { jws: empty })).body.acceptedAt).toBe(now);
});

test('incremental manifests reuse immutable records without writes and expose only complete current state', async () => {
  await enroll();
  const { profile, code } = await pending();
  await call('/approvals', await approval(code));
  await call('/confirmations', {
    requestId: code.requestId,
    token: profile.confirmationToken,
  });
  const context = {
    protocol,
    origin,
    owner,
    installation: phone.installation,
    epoch: 1,
  };
  const { CompactEncrypt } = await import('jose');
  const encrypted = await new CompactEncrypt(
    new TextEncoder().encode('synthetic encrypted fixture'),
  )
    .setProtectedHeader({
      alg: 'ECDH-ES+A128KW',
      enc: 'A128GCM',
      kid: code.browserId,
    })
    .encrypt(await importJWK(code.publicKey, 'ECDH-ES+A128KW'));
  const record = async (id: string, revision: number) => {
    const jws = await phone.sign({
      ...context,
      revision,
      type: 'notification-record',
      id,
      envelopes: [{ browserId: code.browserId, jwe: encrypted }],
    });
    expect((await call('/records', { jws })).status).toBe(200);
    return { id, revision, hash: digest(jws) };
  };
  const manifest = async (revision: number, records: unknown[]) =>
    phone.sign({
      ...context,
      revision,
      type: 'notification-snapshot',
      state: 'synced',
      records,
    });
  const first = await record('opaque-first', 1);
  const second = await record('opaque-second', 1);
  const initial = await manifest(1, [first, second]);
  expect((await call('/snapshots', { jws: initial })).status).toBe(200);
  now += 1000;
  const changed = await record('opaque-first', 2);
  const next = await manifest(2, [changed, second]);
  expect(
    (await call(`/snapshots?browserId=${code.browserId}`)).body.snapshot.jws,
  ).toBe(initial);
  expect((await call('/snapshots', { jws: next })).status).toBe(200);
  const unchanged = await manifest(3, [changed, second]);
  now += 1000;
  expect((await call('/snapshots', { jws: unchanged })).body.acceptedAt).toBe(
    now,
  );
  const db = new DatabaseSync(join(directory, 'receiver.sqlite'), {
    readOnly: true,
  });
  try {
    expect(
      db
        .prepare('SELECT revision, id FROM notification_records ORDER BY id')
        .all(),
    ).toEqual([
      { revision: 2, id: 'opaque-first' },
      { revision: 1, id: 'opaque-second' },
    ]);
  } finally {
    db.close();
  }
  expect(
    (await call(`/records/opaque-second?browserId=${code.browserId}`)).status,
  ).toBe(200);
  const substituted = await manifest(4, [{ ...second, revision: 2 }]);
  expect((await call('/snapshots', { jws: substituted })).status).toBe(409);
  expect(
    (await call(`/snapshots?browserId=${code.browserId}`)).body.snapshot.jws,
  ).toBe(unchanged);
  await record('abandoned', 4);
  expect((await call('/session')).body).toMatchObject({
    notificationRevision: 4,
    snapshotRevision: 3,
  });
  expect(
    (await call(`/snapshots?browserId=${code.browserId}`)).body.revision,
  ).toBe(3);
  const replacement = await record('opaque-first', 5);
  expect(
    (await call(`/records/abandoned?browserId=${code.browserId}`)).status,
  ).toBe(404);
  const abandoned = await manifest(4, [changed, second]);
  expect((await call('/snapshots', { jws: abandoned })).status).toBe(409);
  const replacementManifest = await manifest(5, [replacement, second]);
  expect((await call('/session')).body.snapshotRevision).toBe(3);
  expect((await call('/snapshots', { jws: replacementManifest })).status).toBe(
    200,
  );
  expect((await call('/session')).body.snapshotRevision).toBe(5);
  now += 1000;
  expect(
    (await call('/snapshots', { jws: replacementManifest })).body.acceptedAt,
  ).toBe(now - 1000);
  await record('orphan', 6);
  now += 60 * 60_000;
  expect(receiver.store.maintainNotifications()).toEqual({ deleted: 1 });
  expect(receiver.store.maintainNotifications()).toEqual({ deleted: 0 });
  const inspection = new DatabaseSync(join(directory, 'receiver.sqlite'), {
    readOnly: true,
  });
  try {
    expect(
      inspection
        .prepare('SELECT count(*) AS count FROM notification_records')
        .get()?.count,
    ).toBe(2);
    expect(
      inspection
        .prepare("SELECT id FROM notification_records WHERE id='orphan'")
        .get(),
    ).toBeUndefined();
  } finally {
    inspection.close();
  }
  expect(
    (await call(`/snapshots?browserId=${code.browserId}`)).body.snapshot.jws,
  ).toBe(replacementManifest);
  expect(
    (
      await call('/snapshots', {
        jws: await manifest(6, [replacement, second]),
      })
    ).status,
  ).toBe(409);
  await record('new-orphan', 7);
  expect(receiver.store.maintainNotifications()).toEqual({ deleted: 0 });
  for (let index = 0; index < 199; index++) await record(`bounded-${index}`, 7);
  const overLimit = await phone.sign({
    ...context,
    revision: 7,
    type: 'notification-record',
    id: 'record-201',
    envelopes: [{ browserId: code.browserId, jwe: encrypted }],
  });
  expect((await call('/records', { jws: overLimit })).status).toBe(413);
  const boundedInspection = new DatabaseSync(
    join(directory, 'receiver.sqlite'),
    { readOnly: true },
  );
  try {
    expect(
      boundedInspection
        .prepare('SELECT count(*) AS count FROM notification_records')
        .get()?.count,
    ).toBe(202);
  } finally {
    boundedInspection.close();
  }
  const replacementPhone = await softwarePhone();
  expect(
    (
      await call(
        '/enroll',
        await enrollment(
          receiver.store.issueEnrollment(phone.installation),
          replacementPhone,
        ),
      )
    ).status,
  ).toBe(200);
  const replacedInspection = new DatabaseSync(
    join(directory, 'receiver.sqlite'),
    { readOnly: true },
  );
  try {
    expect(
      replacedInspection
        .prepare('SELECT count(*) AS count FROM notification_records')
        .get()?.count,
    ).toBe(0);
  } finally {
    replacedInspection.close();
  }
});

test('browser keys and proof cannot approve themselves without the enrolled phone signature', async () => {
  await enroll();
  const { code } = await pending();
  const impostor = await softwarePhone();
  const original = phone;
  phone = impostor;
  const data = await approval(code);
  phone = original;
  expect((await call('/approvals', data)).status).toBe(401);
  expect(receiver.store.recipients()).toEqual([]);
});

test('only the enrolled phone can revoke a browser and exact retries survive restart without reviving confirmation', async () => {
  await enroll();
  const first = await pending();
  await call('/approvals', await approval(first.code));
  const confirmation = {
    requestId: first.code.requestId,
    token: first.profile.confirmationToken,
  };
  expect((await call('/confirmations', confirmation)).status).toBe(200);
  const second = await pending();
  await call('/approvals', await approval(second.code));
  await call('/confirmations', {
    requestId: second.code.requestId,
    token: second.profile.confirmationToken,
  });
  const data = await phone.revoke(first.code.browserId);
  expect((await call('/revocations', data, null)).status).toBe(401);
  expect((await call('/revocations', data, 'someone@example.com')).status).toBe(
    403,
  );
  expect(
    (await call('/revocations', { browserId: first.code.browserId })).status,
  ).toBe(401);
  expect(
    (
      await call(
        '/revocations',
        await (await softwarePhone()).revoke(first.code.browserId, {
          installation: phone.installation,
        }),
      )
    ).status,
  ).toBe(401);
  const result = await call('/revocations', data);
  expect(result.status).toBe(200);
  expect((await call('/session')).body).toMatchObject({
    phone: { sequence: 3, epoch: 3 },
    recipients: [{ browserId: second.code.browserId }],
  });
  expect(
    (await call('/snapshots?browserId=' + first.code.browserId)).status,
  ).toBe(403);
  expect((await call('/confirmations', confirmation)).status).toBe(409);
  await stop();
  await start();
  expect((await call('/revocations', data)).body).toEqual(result.body);
  expect((await call('/session')).body.recipients).toHaveLength(1);
  expect(
    (
      await call(
        '/revocations',
        // The used counters again: a replay for another browser.
        await phone.revoke(second.code.browserId, { sequence: 3, epoch: 3 }),
      )
    ).status,
  ).toBe(409);
  const third = await pending();
  expect((await call('/approvals', await approval(third.code))).status).toBe(
    200,
  );
  expect(
    (
      await call('/confirmations', {
        requestId: third.code.requestId,
        token: third.profile.confirmationToken,
      })
    ).status,
  ).toBe(200);
  expect((await call('/revocations', data)).body).toEqual(result.body);
  expect((await call('/session')).body).toMatchObject({
    phone: { sequence: 4, epoch: 4 },
  });
  expect((await call('/session')).body.recipients).toHaveLength(2);
});

test('revocation validates signed context and serializes competing recipient changes without partial mutation', async () => {
  await enroll();
  const browsers = [];
  for (let index = 0; index < 2; index++) {
    const browser = await pending();
    await call('/approvals', await approval(browser.code));
    await call('/confirmations', {
      requestId: browser.code.requestId,
      token: browser.profile.confirmationToken,
    });
    browsers.push(browser);
  }
  const before = (await call('/session')).body;
  for (const override of [
    { protocol: 'wrong' },
    { origin: 'https://wrong.example.ts.net' },
    { owner: 'non-owner' },
    { installation: 'other' },
    { type: 'approve-browser' },
    { browserId: 'invalid/key' },
    { browserId: 'not-paired' },
    { sequence: 2 },
    { sequence: 4 },
    { sequence: 0 },
    { epoch: 2 },
    { epoch: 4 },
    { epoch: Number.MAX_SAFE_INTEGER + 1 },
    { epoch: '3' },
    { privateText: 'must not be accepted' },
  ]) {
    expect(
      (
        await call(
          '/revocations',
          await phone.revoke(browsers[0]!.code.browserId, override),
        )
      ).status,
    ).not.toBe(200);
    expect((await call('/session')).body).toEqual(before);
  }
  const signed = await Promise.all(
    browsers.map((browser) => phone.revoke(browser.code.browserId)),
  );
  const competing = await Promise.all(
    signed.map((data) => call('/revocations', data)),
  );
  expect(competing.map((result) => result.status).sort()).toEqual([200, 409]);
  const after = (await call('/session')).body;
  expect(after.phone).toMatchObject({ sequence: 3, epoch: 3 });
  expect(after.recipients).toHaveLength(1);
});

test('revocation fences concurrent staging, cancels unconfirmed authority, and final removal clears all content without rewinding publication', async () => {
  await enroll();
  const paired = await pending();
  const approved = await approval(paired.code);
  await call('/approvals', approved);
  const confirmation = {
    requestId: paired.code.requestId,
    token: paired.profile.confirmationToken,
  };
  await call('/confirmations', confirmation);
  const context = {
    protocol,
    origin,
    owner,
    installation: phone.installation,
    epoch: 1,
    revision: 1,
  };
  const jwe = await new CompactEncrypt(
    new TextEncoder().encode('Synthetic encrypted content'),
  )
    .setProtectedHeader({
      alg: 'ECDH-ES+A128KW',
      enc: 'A128GCM',
      kid: paired.code.browserId,
    })
    .encrypt(await importJWK(paired.code.publicKey, 'ECDH-ES+A128KW'));
  const record = await phone.sign({
    ...context,
    type: 'notification-record',
    id: 'opaque',
    envelopes: [{ browserId: paired.code.browserId, jwe }],
  });
  expect((await call('/records', { jws: record })).status).toBe(200);
  const manifest = await phone.sign({
    ...context,
    type: 'notification-snapshot',
    state: 'synced',
    records: [{ id: 'opaque', hash: digest(record) }],
  });
  expect((await call('/snapshots', { jws: manifest })).status).toBe(200);
  const staged = await phone.sign({
    ...context,
    revision: 2,
    type: 'notification-record',
    id: 'inflight',
    envelopes: [{ browserId: paired.code.browserId, jwe }],
  });
  expect((await call('/records', { jws: staged })).status).toBe(200);
  const next = await pending();
  const unconfirmed = await approval(next.code);
  expect((await call('/approvals', unconfirmed)).status).toBe(200);
  const revoke = {
    jws: await phone.sign({
      ...context,
      type: 'revoke-browser',
      revision: undefined,
      browserId: paired.code.browserId,
      sequence: 3,
      epoch: 3,
    }),
  };
  // Both operations are in flight; either serialization is safe, and all old work is fenced after acknowledgement.
  const [cutover] = await Promise.all([
    call('/revocations', revoke),
    call('/records', { jws: staged }),
  ]);
  expect(cutover.status).toBe(200);
  expect(
    (
      await call('/confirmations', {
        requestId: next.code.requestId,
        token: next.profile.confirmationToken,
      })
    ).status,
  ).toBe(409);
  expect((await call('/approvals', unconfirmed)).status).toBe(409);
  expect((await call('/approvals', approved)).status).toBe(409);
  for (const [path, jws] of [
    ['/records', staged],
    ['/snapshots', manifest],
  ])
    expect((await call(path!, { jws })).status).toBe(409);
  expect((await call('/session')).body).toMatchObject({
    recipients: [],
    notificationRevision: 2,
    phone: { sequence: 3, epoch: 3 },
  });
  const db = new DatabaseSync(join(directory, 'receiver.sqlite'), {
    readOnly: true,
  });
  try {
    expect(
      db.prepare('SELECT count(*) AS count FROM notification_records').get()
        ?.count,
    ).toBe(0);
    expect(
      db.prepare('SELECT count(*) AS count FROM notification_snapshot').get()
        ?.count,
    ).toBe(0);
  } finally {
    db.close();
  }
  await stop();
  await start();
  expect((await call('/revocations', revoke)).body).toEqual(cutover.body);
  expect(
    (
      await call('/pairings', {
        browserId: paired.code.browserId,
        publicKey: paired.code.publicKey,
        commitment: paired.profile.commitment,
        confirmationCommitment: paired.profile.confirmationCommitment,
      })
    ).status,
  ).toBe(409);
  const fresh = await pending();
  expect((await call('/approvals', await approval(fresh.code))).status).toBe(
    200,
  );
  expect(
    (
      await call('/confirmations', {
        requestId: fresh.code.requestId,
        token: fresh.profile.confirmationToken,
      })
    ).status,
  ).toBe(200);
  const synced = await phone.sign({
    ...context,
    epoch: 4,
    revision: 3,
    type: 'notification-snapshot',
    state: 'synced',
    records: [],
  });
  expect((await call('/snapshots', { jws: synced })).status).toBe(200);
  const replacement = await softwarePhone();
  await call(
    '/enroll',
    await enrollment(
      receiver.store.issueEnrollment(phone.installation),
      replacement,
    ),
  );
  expect((await call('/revocations', revoke)).status).toBe(401);
});

test('notification stop, recipient cutover, conflicts, restart and installation replacement fence old publications', async () => {
  await enroll();
  const first = await pending();
  await call('/approvals', await approval(first.code));
  await call('/confirmations', {
    requestId: first.code.requestId,
    token: first.profile.confirmationToken,
  });
  const context = {
    protocol,
    origin,
    owner,
    installation: phone.installation,
    epoch: 1,
    revision: 1,
    type: 'notification-snapshot',
    state: 'synced',
    records: [],
  };
  const signed = await phone.sign(context);
  expect((await call('/snapshots', { jws: signed })).status).toBe(200);
  expect(
    (await call('/snapshots', { jws: signed.slice(0, -8) + 'AAAAAAAA' }))
      .status,
  ).toBe(401);
  expect(
    (
      await call('/snapshots', {
        jws: await phone.sign({ ...context, state: 'stopped' }),
      })
    ).status,
  ).toBe(409);
  expect(
    (
      await call('/snapshots', {
        jws: await phone.sign({
          ...context,
          revision: 2,
          appName: 'clear leak',
        }),
      })
    ).status,
  ).toBe(400);
  const next = await pending();
  await call('/approvals', await approval(next.code));
  expect(
    (
      await call('/snapshots', {
        jws: await phone.sign({ ...context, revision: 2, epoch: 2 }),
      })
    ).status,
  ).toBe(409);
  await call('/confirmations', {
    requestId: next.code.requestId,
    token: next.profile.confirmationToken,
  });
  expect(
    (
      await call('/snapshots', {
        jws: await phone.sign({ ...context, revision: 2 }),
      })
    ).status,
  ).toBe(409);
  const stopped = await phone.sign({
    ...context,
    revision: 2,
    epoch: 2,
    state: 'stopped',
  });
  expect((await call('/snapshots', { jws: stopped })).status).toBe(200);
  expect((await call('/snapshots', { jws: signed })).status).toBe(409);
  await stop();
  await start();
  expect(
    (await call(`/snapshots?browserId=${first.code.browserId}`)).body.snapshot
      .jws,
  ).toBe(stopped);
  expect((await call('/snapshots?browserId=unpaired')).status).toBe(403);
  const code = receiver.store.issueEnrollment(phone.installation);
  const replacement = await softwarePhone();
  await call('/enroll', await enrollment(code, replacement));
  expect((await call('/snapshots', { jws: stopped })).status).toBe(401);
  expect(receiver.store.snapshotRevision()).toBe(0);
  expect(
    (await call(`/records/opaque-record?browserId=${first.code.browserId}`))
      .status,
  ).toBe(403);
});

for (const nativeFixture of [
  {
    file: process.env.RICH_LISTENER_INTEROP_FILE,
    title:
      'Android listener content survives encryption in grouped and combined Chromium views',
    listener: true,
    bodies: [
      [
        'Summary preview',
        'Second',
        '',
        '',
        'Matching preview',
        'Matching preview',
      ],
    ],
  },
  {
    file: process.env.RICH_INTEROP_FILE,
    title:
      '[interop:rich] framework-extracted rich fields and encrypted grouping survive bounded native publication and real browser presentation',
    rich: true,
    bodies: [
      [
        'Short chat preview',
        'Short chat preview',
        'Short chat preview',
        'Short news preview',
        'Inbox preview',
        '😀'.repeat(15_970),
        '',
        '',
        'Read https://example.com/pushed 😀',
        'Chosen for this browser',
        '',
      ],
    ],
  },
  {
    file: process.env.NOTIFICATION_INTEROP_FILE,
    title:
      '[interop:publication] actual native Nimbus post/update/removal travels through owner JWT storage and real browser verification/rendering',
    bodies: [['Test body 😀'], ['Updated body 😀'], []],
  },
  {
    file: process.env.ANDROID_RANKING_INTEROP_FILE,
    title:
      'Android ranking changes under DND reconcile an active notification in Chromium without reposting',
    bodies: [
      ['Default fixture'],
      [],
      ['Default fixture'],
      ['Default fixture', 'Active Min fixture'],
    ],
  },
  {
    file: process.env.SILENT_INTEROP_FILE,
    title:
      '[interop:silent] native importance filtering removes and restores current records through encrypted receiver storage and a real browser list',
    bodies: [
      [
        'Low sample',
        'Min sample',
        'Default DND sample',
        'High muted sample',
        'Unknown ranking sample',
      ],
      ['Default DND sample', 'High muted sample', 'Unknown ranking sample'],
      ['Low sample', 'High muted sample', 'Unknown ranking sample'],
      [
        'Low sample',
        'Default DND sample',
        'High muted sample',
        'Unknown ranking sample',
      ],
    ],
  },
]) {
  test.skipIf(!nativeFixture.file)(nativeFixture.title, async () => {
    const rich = 'rich' in nativeFixture;
    const fixture = JSON.parse(await readFile(nativeFixture.file!, 'utf8'));
    expect(fixture.publications).toHaveLength(nativeFixture.bodies.length);
    const nativePrivate = await importJWK(fixture.phonePrivateKey, 'ES256');
    phone = await createSoftwarePhone({ origin, owner }, () => receiver.store, {
      key: fixture.phoneKey,
      installation: 'test-phone',
      privateKey: nativePrivate as CryptoKey,
    });
    await enroll();
    const { d: _private, ...browserKey } = fixture.browserPrivateKey;
    void _private;
    const publicKey = {
      kty: browserKey.kty,
      crv: browserKey.crv,
      x: browserKey.x,
      y: browserKey.y,
      kid: browserKey.kid,
    } as PublicKey;
    const { profile, code } = await pending(publicKey);
    const approved = await call('/approvals', await approval(code));
    expect(approved.status).toBe(200);
    const vite = await createViteServer({
      configFile: false,
      root: process.cwd(),
      logLevel: 'silent',
      plugins: [
        {
          name: 'native-notification-fixture',
          resolveId(id) {
            if (id === '/notification-fixture.ts') return id;
          },
          load(id) {
            if (id === '/notification-fixture.ts')
              return "import '/src/web/theme.css'; import '/src/web/style.css'; export {default as React} from 'react'; export {createRoot} from 'react-dom/client'; export {Dashboard} from '/src/web/Dashboard.tsx'; export {mirroringRequest} from '/src/web/mirroringRequest.ts';";
          },
        },
      ],
      server: { host: '127.0.0.1', port: 0 },
    });
    await vite.listen();
    const address = vite.httpServer!.address();
    if (!address || typeof address === 'string')
      throw new Error('Fixture did not listen');
    const browser = await chromium.launch({ headless: true });
    try {
      const page = await browser.newPage();
      await page.clock.setFixedTime(new Date(now));
      // The login Tailscale Serve attaches to this browser's requests.
      let serveLogin = token;
      await page.route(`${origin}/**`, async (route) => {
        const url = new URL(route.request().url());
        if (url.pathname.startsWith('/api/mirroring/')) {
          const auth = serveLogin;
          const result = await call(
            url.pathname.slice('/api/mirroring'.length) + url.search,
            route.request().method() === 'POST'
              ? route.request().postDataJSON()
              : undefined,
            auth,
          );
          return route.fulfill({
            status: result.status,
            contentType: 'application/json',
            body: JSON.stringify(result.body),
          });
        }
        if (url.pathname === '/')
          return route.fulfill({
            contentType: 'text/html',
            body: '<!doctype html><main id="root"></main>',
          });
        const result = await route.fetch({
          url: `http://127.0.0.1:${address.port}${url.pathname}${url.search}`,
        });
        return route.fulfill({ response: result });
      });
      await page.goto(origin);
      const { privateKey: _key, ...pendingData } = profile;
      void _key;
      const modules = await page.evaluateHandle<{
        pairing: typeof import('../../src/web/mirroringPairing.js');
        vault: typeof import('../../src/web/mirroringPairingVault.js');
        client: typeof import('../../src/web/mirroringLifetime.js');
        ui: {
          mirroringRequest: typeof import('../../src/web/mirroringRequest.js').mirroringRequest;
          React: typeof import('react');
          createRoot: typeof import('react-dom/client').createRoot;
          Dashboard: typeof import('../../src/web/Dashboard.js').Dashboard;
        };
      }>(
        "Promise.all([import('/src/web/mirroringPairing.ts'), import('/src/web/mirroringPairingVault.ts'), import('/src/web/mirroringLifetime.ts'), import('/notification-fixture.ts')]).then(([pairing, vault, client, ui]) => ({pairing, vault, client, ui}))",
      );
      const client = await page.evaluateHandle(
        async ({ fixture, pendingData, approved, modules }) => {
          const {
            pairing,
            vault: { BrowserPairingVault },
            client: { MirroringLifetime },
            ui: { Dashboard, React, createRoot, mirroringRequest },
          } = modules;
          const key = await crypto.subtle.importKey(
            'jwk',
            fixture.browserPrivateKey,
            { name: 'ECDH', namedCurve: 'P-256' },
            false,
            ['deriveBits'],
          );
          const paired = await pairing.acceptPhoneApproval(
            { ...pendingData, privateKey: key },
            approved,
          );
          const request = mirroringRequest(() => true);
          await request('/confirmations', {
            requestId: pendingData.request.requestId,
            token: pendingData.confirmationToken,
          });
          const vault = new BrowserPairingVault();
          await vault.save(paired.owner, 0, paired);
          const root = createRoot(document.getElementById('root')!);
          const state = {
            view: null as
              | import('../../src/web/mirroringLifetime.js').NotificationView
              | null,
          };
          const client = new MirroringLifetime(
            paired.owner,
            paired.origin,
            () => vault,
            request,
            () => true,
          );
          client.subscribe(() => {
            state.view = client.getSnapshot().notifications;
          });
          root.render(React.createElement(Dashboard, { owner: client }));
          return { client, vault, state };
        },
        { fixture, pendingData, approved: approved.body, token, modules },
      );
      /** The one newest-first list shows every record except group summaries whose group is listed and texts for another browser. */
      async function expectListedRecords(
        records: NotificationView['records'],
        folded: number,
      ) {
        await expect
          .poll(() => page.locator('li').count())
          .toBe(records.length - folded);
        expect(
          await client.evaluate(({ state }) => state.view!.records),
        ).toEqual(records);
      }
      if (rich) {
        const second = await pending(fixture.otherBrowserKey);
        expect(
          (await call('/approvals', await approval(second.code))).status,
        ).toBe(200);
        expect(
          (
            await call('/confirmations', {
              requestId: second.profile.request.requestId,
              token: second.profile.confirmationToken,
            })
          ).status,
        ).toBe(200);
      }
      for (const [index, publication] of fixture.publications.entries()) {
        for (const jws of publication.recordJwses ??
          (publication.recordJws ? [publication.recordJws] : []))
          expect((await call('/records', { jws })).status).toBe(200);
        expect(
          (await call('/snapshots', { jws: publication.manifestJws })).status,
        ).toBe(200);
        await client.evaluate(async ({ client }) => client.check());
        const expected = nativeFixture.bodies[index]!;
        for (const body of expected.filter(Boolean))
          await page.getByText(body, { exact: true }).last().waitFor();
        if (expected.length === 0)
          await page.getByText('No notifications', { exact: true }).waitFor();
        await expect
          .poll(() => page.locator('li').count())
          .toBe(
            expected.length - (rich ? 3 : 'listener' in nativeFixture ? 2 : 0),
          );
        if (index === 0)
          await page.screenshot({
            path: rich
              ? join(artifactDirectory, 'notification-rich-synthetic.png')
              : join(artifactDirectory, 'notification-mirroring-synthetic.png'),
            fullPage: !rich,
          });
        expect(
          await client.evaluate(({ state }) =>
            state.view?.records.map((record) => record.body),
          ),
        ).toEqual(expected);
        if ('listener' in nativeFixture) {
          const group = page.getByRole('region', { name: 'Notifications' });
          for (const text of [
            'Expanded 😀',
            'Fixture conversation',
            'Alice: First 😀 Bob: Second',
            'Title only',
            'Content unavailable',
          ]) {
            await group.getByText(text, { exact: false }).first().waitFor();
          }
          const records = await client.evaluate(
            ({ state }) => state.view!.records,
          );
          expect(records[1]).toMatchObject({
            sender: 'Bob',
            conversation: 'Fixture conversation',
            lines: ['Alice: First 😀', 'Bob: Second'],
            groupId: records[0]!.groupId,
          });
          expect(records[0]).toMatchObject({
            groupSummary: true,
            summaryText: 'Distinct summary',
          });
          await expectListedRecords(records, 2);
          expect(await group.getByText('Distinct summary').count()).toBe(0);
          const rows = await page.locator('li').allTextContents();
          expect(rows).toHaveLength(4);
          for (const [i, text] of [
            'Fixture conversation',
            'Title only',
            'Content unavailable',
            'Matching preview',
          ].entries())
            expect(rows[i]).toContain(text);
        }
        if (rich) {
          const records = await client.evaluate(
            ({ state }) => state.view!.records,
          );
          const appId = digest('synthetic-chat');
          const groupId = digest('synthetic-group');
          expect(
            records.find((record) => record.id === 'rich-message'),
          ).toMatchObject({
            appName: 'Synthetic chat',
            title: 'Chat title',
            body: 'Short chat preview',
            expandedText: '',
            sender: 'Bob',
            conversation: 'Project chat',
            lines: ['Alice: First 😀', 'Bob: Second 🚀'],
            appId,
            groupId,
            groupSummary: false,
            notificationTime: 80,
            truncated: false,
          });
          expect(
            records.find((record) => record.id === 'rich-duplicate'),
          ).toMatchObject({ appId, groupId, groupSummary: true });
          // The phone's drawn PNG icon on the chat app's records; none on the news app's.
          const chatIcon = records.find(
            (record) => record.id === 'rich-message',
          )!.appIcon;
          expect(chatIcon).toMatch(/^iVBORw0KGgo/);
          for (const id of ['rich-duplicate', 'rich-distinct'])
            expect(records.find((record) => record.id === id)!.appIcon).toBe(
              chatIcon,
            );
          for (const id of [
            'rich-expanded',
            'rich-inbox',
            'rich-partial',
            'rich-unavailable',
            'rich-bounded',
          ])
            expect(
              records.find((record) => record.id === id),
            ).not.toHaveProperty('appIcon');
          const chatImage = page
            .locator('li')
            .filter({ hasText: 'Short chat preview' })
            .first()
            .getByTestId('app-icon');
          await expect
            .poll(() =>
              chatImage.evaluate((image: HTMLImageElement) =>
                image.complete ? image.naturalWidth : 0,
              ),
            )
            .toBe(48);
          expect(
            await chatImage.evaluate((image: HTMLImageElement) => [
              image.tagName,
              image.naturalHeight,
              image.getBoundingClientRect().width,
              image.alt,
            ]),
          ).toEqual(['IMG', 48, 40, '']);
          expect(
            await page
              .locator('li')
              .filter({ hasText: 'Complete news details 😀' })
              .getByTestId('app-icon')
              .evaluate((element) => element.tagName),
          ).toBe('SPAN');
          expect(
            records.find((record) => record.id === 'rich-distinct'),
          ).toMatchObject({
            expandedText: 'Distinct summary detail',
            groupSummary: true,
          });
          expect(
            records.find((record) => record.id === 'rich-expanded'),
          ).toMatchObject({
            appName: 'Synthetic news',
            title: 'Expanded title',
            body: 'Short news preview',
            expandedText: 'Complete news details 😀',
            expandedTitle: 'Expanded news heading',
            summaryText: 'Distinct news summary',
            sender: '',
            conversation: '',
            lines: [],
            groupId: null,
            groupSummary: false,
            notificationTime: 70,
            truncated: false,
          });
          expect(
            records.find((record) => record.id === 'rich-inbox'),
          ).toMatchObject({ lines: ['Inbox line A', 'Inbox line B'] });
          expect(
            records.find((record) => record.id === 'rich-partial'),
          ).toMatchObject({ title: 'Title only', body: '' });
          expect(
            records.find((record) => record.id === 'rich-unavailable'),
          ).toMatchObject({
            title: '',
            body: '',
            expandedText: '',
            sender: '',
            conversation: '',
            lines: [],
          });
          expect(
            records.find((record) => record.id === 'rich-bounded'),
          ).toMatchObject({
            appName: '🛰',
            title: '📬',
            body: '😀'.repeat(15_970),
            expandedText: 'Expanded',
            sender: 'Sender',
            conversation: 'Thread',
            lines: ['🚀'.repeat(8)],
            notificationTime: 50,
            truncated: true,
          });
          expect(
            records.find((record) => record.id === 'rich-pushed'),
          ).toMatchObject({ pushedText: true, appName: '', title: '' });
          expect(
            records.find((record) => record.id === 'rich-message'),
          ).not.toHaveProperty('pushedText');
          const pushed = page
            .getByRole('list', { name: 'Pushed texts' })
            .locator('li');
          expect(await pushed.count()).toBe(2);
          await pushed.getByText('Chosen for this browser').waitFor();
          // The phone never sent this browser the text meant for the second one.
          expect(
            records.find((record) => record.id === 'rich-elsewhere'),
          ).toMatchObject({
            otherBrowser: true,
            body: '',
            notificationTime: 0,
          });
          expect(JSON.stringify(records)).not.toContain('second browser');
          expect(await pushed.getByRole('link').getAttribute('href')).toBe(
            'https://example.com/pushed',
          );
          await page
            .getByText('Complete news details 😀', { exact: true })
            .waitFor();
          await page
            .getByText('Content unavailable', { exact: true })
            .waitFor();
          expect(await page.getByText('Distinct summary detail').count()).toBe(
            0,
          );
          await page.setViewportSize({ width: 360, height: 780 });
          await page.evaluate(() => {
            document.documentElement.dataset.theme = 'dark';
          });
          expect(
            await page.evaluate(
              () => document.documentElement.scrollWidth <= innerWidth,
            ),
          ).toBe(true);
          await page.screenshot({
            path: join(artifactDirectory, 'notification-rich-mobile-dark.png'),
          });
          await expectListedRecords(records, 3);
          expect(
            JSON.stringify(
              await client.evaluate(async ({ vault }) =>
                vault.load('configured-owner'),
              ),
            ),
          ).not.toMatch(
            /Project chat|First 😀|Inbox line A|Complete news details/,
          );
        }
        if (index === 0) {
          serveLogin = 'someone@example.com';
          await client.evaluate((fixture) => fixture.client.check());
          await page
            .getByRole('status')
            .filter({ hasText: 'Not your Tailscale login' })
            .waitFor();
          expect(
            await page
              .getByText(nativeFixture.bodies[0]![0]!, { exact: true })
              .count(),
          ).toBe(0);
          serveLogin = token;
        }
      }
      expect(
        await page.evaluate(() => ({
          local: JSON.stringify(localStorage),
          session: JSON.stringify(sessionStorage),
        })),
      ).toEqual({ local: '{}', session: '{}' });
      await client.evaluate(async ({ client, vault }) => {
        client.close();
        await vault.close();
      });
    } finally {
      await browser.close();
      await vite.close();
    }
  });
}

test.skipIf(!process.env.BOUNDED_INTEROP_DIRECTORY)(
  '[interop:bounded] maximum native Unicode fixture passes two real profiles, recipient cutover, retained pairing and final-browser removal',
  async () => {
    const fixtureDirectory = process.env.BOUNDED_INTEROP_DIRECTORY!;
    const fixture = JSON.parse(
      await readFile(join(fixtureDirectory, 'keys.json'), 'utf8'),
    ) as {
      phone: PublicKey & { d: string };
      browsers: (PublicKey & JsonWebKey)[];
    };
    const nativePrivate = await importJWK(fixture.phone, 'ES256');
    phone = await createSoftwarePhone({ origin, owner }, () => receiver.store, {
      installation: 'load-phone',
      key: {
        kty: 'EC',
        crv: 'P-256',
        kid: fixture.phone.kid,
        x: fixture.phone.x,
        y: fixture.phone.y,
      },
      privateKey: nativePrivate as CryptoKey,
    });
    await enroll();
    const vite = await createViteServer({
      configFile: false,
      root: process.cwd(),
      logLevel: 'silent',
      server: { host: '127.0.0.1', port: 0 },
    });
    await vite.listen();
    const address = vite.httpServer!.address();
    if (!address || typeof address === 'string')
      throw new Error('Fixture did not listen');
    const browser = await chromium.launch({ headless: true });
    const profiles = [];
    const browserTraffic = { requests: 0, recordReads: 0, responseBytes: 0 };
    try {
      for (const key of fixture.browsers) {
        const publicKey = {
          kty: 'EC',
          crv: 'P-256',
          kid: key.kid,
          x: key.x,
          y: key.y,
        } as PublicKey;
        const { profile, code } = await pending(publicKey);
        const approved = await call('/approvals', await approval(code));
        expect(approved.status).toBe(200);
        const context = await browser.newContext();
        const page = await context.newPage();
        await page.route(`${origin}/**`, async (route) => {
          const url = new URL(route.request().url());
          if (url.pathname.startsWith('/api/mirroring/')) {
            const result = await call(
              url.pathname.slice('/api/mirroring'.length) + url.search,
              route.request().method() === 'POST'
                ? route.request().postDataJSON()
                : undefined,
              token,
            );
            const body = JSON.stringify(result.body);
            browserTraffic.requests++;
            browserTraffic.responseBytes += Buffer.byteLength(body);
            if (url.pathname.startsWith('/api/mirroring/records/'))
              browserTraffic.recordReads++;
            return route.fulfill({
              status: result.status,
              contentType: 'application/json',
              body,
            });
          }
          if (url.pathname === '/')
            return route.fulfill({
              contentType: 'text/html',
              body: '<!doctype html><main id="root"></main>',
            });
          return route.fulfill({
            response: await route.fetch({
              url: `http://127.0.0.1:${address.port}${url.pathname}${url.search}`,
            }),
          });
        });
        await page.goto(origin);
        const module = await page.evaluateHandle<
          typeof import('./boundedBrowser.js')
        >("import('/tests/tailnet/boundedBrowser.ts')");
        const { privateKey: _private, ...data } = profile;
        void _private;
        const client = await module.evaluateHandle(
          (module, input) => module.open(input),
          { profile: data, key, approved: approved.body },
        );
        profiles.push({ page, client });
      }
      const inspection = new DatabaseSync(join(directory, 'receiver.sqlite'));
      inspection.exec(
        `CREATE TABLE test_operation_counts(kind TEXT);
         CREATE TRIGGER count_record_insert AFTER INSERT ON notification_records BEGIN INSERT INTO test_operation_counts VALUES('record'); END;
         CREATE TRIGGER count_record_update AFTER UPDATE ON notification_records BEGIN INSERT INTO test_operation_counts VALUES('record'); END;
         CREATE TRIGGER count_manifest_write AFTER INSERT ON notification_snapshot BEGIN INSERT INTO test_operation_counts VALUES('manifest'); END;
         CREATE TRIGGER count_control_insert AFTER INSERT ON notification_publication BEGIN INSERT INTO test_operation_counts VALUES('control'); END;
         CREATE TRIGGER count_control_update AFTER UPDATE ON notification_publication BEGIN INSERT INTO test_operation_counts VALUES('control'); END;`,
      );
      const operations = (kind: string) =>
        Number(
          inspection
            .prepare(
              'SELECT count(*) AS count FROM test_operation_counts WHERE kind=?',
            )
            .get(kind)?.count,
        );
      const evidence = [];
      try {
        for (let phase = 1; phase <= 4; phase++) {
          if (phase === 4) {
            const revoke = JSON.parse(
              await readFile(
                join(fixtureDirectory, 'revocation-1.json'),
                'utf8',
              ),
            );
            const cutover = await call('/revocations', revoke);
            expect(cutover.status).toBe(200);
            await stop();
            await start();
            expect((await call('/revocations', revoke)).body).toEqual(
              cutover.body,
            );
            expect(
              (await call(`/snapshots?browserId=${fixture.browsers[0]!.kid}`))
                .status,
            ).toBe(403);
          }
          now += 100;
          const started = performance.now();
          let recordRequests = 0;
          const before = {
            record: operations('record'),
            manifest: operations('manifest'),
            control: operations('control'),
            traffic: { ...browserTraffic },
          };
          let maximumRequestBytes = 0;
          let manifestBytes = 0;
          for await (const line of createInterface({
            input: createReadStream(
              join(fixtureDirectory, `publication-${phase}.jsonl`),
            ),
            crlfDelay: Infinity,
          })) {
            const operation = JSON.parse(line) as {
              path: string;
              body: { jws: string };
            };
            const bytes = Buffer.byteLength(JSON.stringify(operation.body));
            maximumRequestBytes = Math.max(maximumRequestBytes, bytes);
            expect(bytes).toBeLessThanOrEqual(524_288);
            const result = await call(operation.path, operation.body);
            expect(result.status).toBe(200);
            if (operation.path === '/records') {
              recordRequests++;
              if (recordRequests === 1)
                expect(
                  (await call(operation.path, operation.body)).status,
                ).toBe(200);
              if (phase === 1 && recordRequests === 100) {
                expect(
                  (
                    await call(
                      `/snapshots?browserId=${fixture.browsers[0]!.kid}`,
                    )
                  ).body.snapshot,
                ).toBeNull();
                await stop();
                await start();
              }
              if (phase === 4 && recordRequests === 1) {
                const content = JSON.parse(
                  Buffer.from(
                    operation.body.jws.split('.')[1]!,
                    'base64url',
                  ).toString('utf8'),
                );
                expect(
                  content.envelopes.map(
                    (entry: { browserId: string }) => entry.browserId,
                  ),
                ).toEqual([fixture.browsers[1]!.kid]);
                expect(
                  await profiles[0]!.client.evaluate(
                    (fixture, jwe) => fixture.cannotDecrypt(jwe),
                    content.envelopes[0].jwe,
                  ),
                ).toBe(true);
              }
            } else {
              manifestBytes = bytes;
              const retried = await call(operation.path, operation.body);
              expect(retried.body).toEqual(result.body);
            }
          }
          expect(recordRequests).toBe([200, 0, 1, 200][phase - 1]);
          expect(
            inspection
              .prepare(
                "SELECT count(*) AS count FROM test_operation_counts WHERE kind='record'",
              )
              .get()?.count,
          ).toBe(phase === 4 ? 401 : phase === 3 ? 201 : 200);
          expect(
            inspection
              .prepare('SELECT count(*) AS count FROM notification_records')
              .get()?.count,
          ).toBe(200);
          expect(
            Number(
              inspection
                .prepare(
                  'SELECT max(length(jws)) AS bytes FROM notification_records',
                )
                .get()?.bytes,
            ),
          ).toBeLessThan(524_288);
          const browserStarted = performance.now();
          await Promise.all(
            profiles.map(({ client }) =>
              client.evaluate(async (fixture) => fixture.client.check()),
            ),
          );
          const browserReadMs = Math.round(performance.now() - browserStarted);
          // Warm profiles reuse only previously verified immutable records.
          expect(browserTraffic.recordReads - before.traffic.recordReads).toBe(
            [400, 0, 2, 200][phase - 1],
          );
          for (const { page, client } of phase === 4
            ? profiles.slice(1)
            : profiles) {
            expect(
              await client.evaluate(
                (fixture, phase) => fixture.verify(phase),
                phase,
              ),
            ).toBe(true);
            await page
              .getByText('1 notification omitted', { exact: false })
              .waitFor();
            if (phase === 1 && page === profiles[0]!.page)
              await page.screenshot({
                path: join(
                  artifactDirectory,
                  'bounded-notification-snapshot.png',
                ),
              });
            expect(
              await page.evaluate(() => [
                localStorage.length,
                sessionStorage.length,
              ]),
            ).toEqual([0, 0]);
          }
          evidence.push({
            phase,
            uniqueRecordRequests: recordRequests,
            recordRetryRequests: recordRequests > 0 ? 1 : 0,
            recordWrites: operations('record') - before.record,
            manifestRequests: 2,
            manifestWrites: operations('manifest') - before.manifest,
            controlWrites: operations('control') - before.control,
            retainedCiphertextBytes: Number(
              inspection
                .prepare(
                  'SELECT sum(length(jws)) AS bytes FROM notification_records',
                )
                .get()?.bytes,
            ),
            manifestBytes,
            maximumRequestBytes,
            browserProfilesReading: phase === 4 ? 1 : 2,
            browserRequests: browserTraffic.requests - before.traffic.requests,
            browserRecordReads:
              browserTraffic.recordReads - before.traffic.recordReads,
            browserResponseBytes:
              browserTraffic.responseBytes - before.traffic.responseBytes,
            browserReadMs,
            testWorkerPeakRssBytes: process.resourceUsage().maxRSS * 1024,
            databaseFileBytes: (await stat(join(directory, 'receiver.sqlite')))
              .size,
            walFileBytes: (await stat(join(directory, 'receiver.sqlite-wal')))
              .size,
            receiverAndTwoBrowserMs: Math.round(performance.now() - started),
          });
          if (phase === 2) {
            const traffic = { ...browserTraffic };
            const started = performance.now();
            await Promise.all(
              profiles.map(({ client }) =>
                client.evaluate(async (fixture) => fixture.client.check()),
              ),
            );
            expect(browserTraffic.recordReads - traffic.recordReads).toBe(0);
            // Each profile reads the session and manifest; saving its own replay head does not trigger another read.
            expect(browserTraffic.requests - traffic.requests).toBe(
              2 * profiles.length,
            );
            evidence.push({
              observation: 'same-revision browser poll without phone renewal',
              browserRequests: browserTraffic.requests - traffic.requests,
              browserRecordReads:
                browserTraffic.recordReads - traffic.recordReads,
              browserResponseBytes:
                browserTraffic.responseBytes - traffic.responseBytes,
              browserReadMs: Math.round(performance.now() - started),
            });
          }
          if (phase === 3) {
            const traffic = { ...browserTraffic };
            const started = performance.now();
            const survivor = profiles[1]!;
            await survivor.client.evaluate((fixture) => fixture.close());
            await survivor.page.reload();
            const module = await survivor.page.evaluateHandle<
              typeof import('./boundedBrowser.js')
            >("import('/tests/tailnet/boundedBrowser.ts')");
            survivor.client = await module.evaluateHandle((module) =>
              module.resume(),
            );
            await survivor.client.evaluate((fixture) => fixture.client.check());
            expect(
              await survivor.client.evaluate((fixture) => fixture.verify(3)),
            ).toBe(true);
            expect(browserTraffic.recordReads - traffic.recordReads).toBe(200);
            evidence.push({
              observation: 'cold browser reload after one changed record',
              browserRequests: browserTraffic.requests - traffic.requests,
              browserRecordReads:
                browserTraffic.recordReads - traffic.recordReads,
              browserResponseBytes:
                browserTraffic.responseBytes - traffic.responseBytes,
              browserReadMs: Math.round(performance.now() - started),
            });
          }
        }
        const finalRevocation = JSON.parse(
          await readFile(join(fixtureDirectory, 'revocation-2.json'), 'utf8'),
        );
        expect((await call('/revocations', finalRevocation)).status).toBe(200);
        expect(
          inspection
            .prepare('SELECT count(*) AS count FROM notification_records')
            .get()?.count,
        ).toBe(0);
        for (const { page, client } of profiles) {
          await client.evaluate(async (fixture) => fixture.client.check());
          await page
            .getByRole('status')
            .filter({ hasText: 'Pair this browser' })
            .waitFor();
          await client.evaluate(async (fixture) => fixture.close());
        }
        await (await import('node:fs/promises')).writeFile(
          join(artifactDirectory, 'bounded-receiver-evidence.json'),
          JSON.stringify(evidence, null, 2),
        );
      } finally {
        inspection.close();
      }
    } finally {
      await browser.close();
      await vite.close();
    }
  },
  120_000,
);

test('approval binds every context field and rolls back all recipient/sequence state on rejection', async () => {
  await enroll();
  const { code } = await pending();
  const another = await newBrowserIdentity(owner, origin);
  for (const override of [
    { owner: 'other' },
    { origin: 'https://other.example.ts.net' },
    { installation: randomUUID() },
    { requestId: randomUUID() },
    { browserId: randomUUID() },
    { publicKey: another.publicKey },
    { commitment: '0'.repeat(64) },
    { confirmationCommitment: '0'.repeat(64) },
    { expiresAt: code.expiresAt + 1 },
    { sequence: 2 },
    { epoch: 0 },
  ]) {
    expect(
      (await call('/approvals', await approval(code, override))).status,
    ).not.toBe(200);
    expect(receiver.store.recipients()).toEqual([]);
    expect(receiver.store.phone()).toMatchObject({ sequence: 0, epoch: 0 });
  }
});

test('browser rejects relay-substituted keys, mismatched secrets and forged phone identity', async () => {
  await enroll();
  const { profile, code } = await pending();
  const other = await newBrowserIdentity(owner, origin);
  expect(() =>
    browserPairingCode(profile, {
      ...code,
      status: 'pending',
      serverNow: now,
      approvalJws: null,
      publicKey: other.publicKey,
    }),
  ).toThrow();
  const wrongProof = await call(
    '/approvals',
    await approval(code, {}, { secret: 'not-the-QR-secret' }),
  );
  expect(wrongProof.status).toBe(200); // Only the browser knows the secret; phone signatures authorize the server.
  await expect(acceptPhoneApproval(profile, wrongProof.body)).rejects.toThrow();
  expect(receiver.store.recipients()).toEqual([]);
  await call(`/pairings/${code.requestId}/cancel`, {});
  const { profile: second, code: secondCode } = await pending();
  const falseKey = (await softwarePhone()).key;
  const wrongPhone = await call(
    '/approvals',
    await approval(secondCode, {}, { phoneKey: falseKey }),
  );
  await expect(acceptPhoneApproval(second, wrongPhone.body)).rejects.toThrow();
  expect(receiver.store.recipients()).toEqual([]);
});

test('cancelled and expired pairing requests cannot approve, while exact committed retries remain safe', async () => {
  await enroll();
  const cancelled = await pending();
  expect(
    (await call(`/pairings/${cancelled.code.requestId}/cancel`, {})).status,
  ).toBe(200);
  expect(
    (await call('/approvals', await approval(cancelled.code))).status,
  ).toBe(409);
  const expired = await pending();
  const data = await approval(expired.code);
  now += 300_000;
  expect((await call('/approvals', data)).status).toBe(409);
  expect((await call(`/pairings/${expired.code.requestId}`)).status).toBe(410);
  const valid = await pending();
  const approved = await approval(valid.code);
  expect((await call('/approvals', approved)).status).toBe(200);
  expect(
    (
      await call('/confirmations', {
        requestId: valid.code.requestId,
        token: valid.profile.confirmationToken,
      })
    ).status,
  ).toBe(200);
  now += 300_000;
  expect((await call('/approvals', approved)).status).toBe(200);
  expect(
    (await call(`/pairings/${valid.code.requestId}/cancel`, {})).status,
  ).toBe(409);
  expect(receiver.store.recipients()).toHaveLength(1);
});

test('pairing survives receiver restart, exact retries do not duplicate recipients, and replacement fences old operations', async () => {
  await enroll();
  const first = await pending();
  const firstApproval = await approval(first.code);
  expect((await call('/approvals', firstApproval)).status).toBe(200);
  expect(
    (
      await call('/confirmations', {
        requestId: first.code.requestId,
        token: first.profile.confirmationToken,
      })
    ).status,
  ).toBe(200);
  const second = await pending();
  const secondApproval = await approval(second.code);
  expect((await call('/approvals', secondApproval)).status).toBe(200);
  expect(
    (
      await call('/confirmations', {
        requestId: second.code.requestId,
        token: second.profile.confirmationToken,
      })
    ).status,
  ).toBe(200);
  await stop();
  await start();
  expect(receiver.store.recipients()).toHaveLength(2);
  expect((await call('/approvals', firstApproval)).status).toBe(200);
  await expect(
    acceptPhoneApproval(
      first.profile,
      (await call(`/pairings/${first.code.requestId}`)).body,
    ),
  ).resolves.toMatchObject({ phoneKey: phone.key });
  const code = receiver.store.issueEnrollment(phone.installation);
  const nextPhone = await softwarePhone();
  expect(
    (await call('/enroll', await enrollment(code, nextPhone))).status,
  ).toBe(200);
  expect(receiver.store.recipients()).toEqual([]);
  expect((await call('/approvals', firstApproval)).status).not.toBe(200);
  expect((await call(`/pairings/${first.code.requestId}`)).status).toBe(404);
});

test('concurrent distinct approvals cannot commit an obsolete recipient generation', async () => {
  await enroll();
  const first = await pending(),
    second = await pending();
  const commands = await Promise.all([
    approval(first.code),
    approval(second.code),
  ]);
  const results = await Promise.all(
    commands.map((command) => call('/approvals', command)),
  );
  expect(results.map((result) => result.status).sort()).toEqual([200, 409]);
  expect(receiver.store.recipients()).toHaveLength(0);
  expect(receiver.store.phone()).toMatchObject({ sequence: 1, epoch: 1 });
});

test('malformed/private/off-curve keys and oversized input fail without state changes', async () => {
  await enroll();
  const browser = await newBrowserIdentity(owner, origin);
  // Complete bodies, so only the key itself can be refused.
  for (const [publicKey, error] of [
    [{ ...browser.publicKey, d: 'private' }, 'Public P-256 key required'],
    [
      { ...browser.publicKey, x: 'A'.repeat(43), y: 'A'.repeat(43) },
      'Invalid public key',
    ],
    [{ ...browser.publicKey, crv: 'P-384' }, 'Public P-256 key required'],
  ] as const) {
    expect(
      await call('/pairings', {
        browserId: browser.browserId,
        publicKey,
        commitment: browser.commitment,
        confirmationCommitment: browser.confirmationCommitment,
      }),
    ).toMatchObject({ status: 400, body: { error } });
  }
  expect(
    (await call('/pairings', { padding: 'a'.repeat(40_000) })).status,
  ).toBe(413);
  expect(receiver.store.recipients()).toEqual([]);
});

test('pending creation is idempotent and storage rejects a changed owner or origin', async () => {
  await enroll();
  const first = await pending();
  const data = {
    browserId: first.code.browserId,
    publicKey: first.code.publicKey,
    commitment: first.code.commitment,
    confirmationCommitment: first.code.confirmationCommitment,
  };
  expect((await call('/pairings', data)).body.requestId).toBe(
    first.code.requestId,
  );
  expect(
    (await call('/pairings', { ...data, commitment: '0'.repeat(64) })).status,
  ).toBe(409);
  expect(
    () => new PairingStore(join(directory, 'receiver.sqlite'), origin, 'other'),
  ).toThrow('another origin or owner');
});

test('browser confirmation cannot activate an unapproved, expired, cancelled or wrong-token request', async () => {
  await enroll();
  const { code, profile } = await pending();
  const confirmation = {
    requestId: code.requestId,
    token: profile.confirmationToken,
  };
  expect((await call('/confirmations', confirmation)).status).toBe(409);
  expect((await call('/approvals', await approval(code))).status).toBe(200);
  expect(
    (await call('/confirmations', { ...confirmation, token: 'A'.repeat(43) }))
      .status,
  ).toBe(403);
  now += 300_000;
  expect((await call('/confirmations', confirmation)).status).toBe(409);
  expect(receiver.store.recipients()).toEqual([]);
  const next = await pending();
  expect((await call('/approvals', await approval(next.code))).status).toBe(
    200,
  );
  expect(
    (await call(`/pairings/${next.code.requestId}/cancel`, {})).status,
  ).toBe(200);
  expect(
    (
      await call('/confirmations', {
        requestId: next.code.requestId,
        token: next.profile.confirmationToken,
      })
    ).status,
  ).toBe(409);
  expect(receiver.store.recipients()).toEqual([]);
});

test('HTTP origin/host/content-type defenses, no-store headers and absent debug/publish routes are enforced', async () => {
  expect(
    (
      await call('/session', undefined, token, {
        origin: 'https://evil.invalid',
      })
    ).status,
  ).toBe(403);
  expect(
    (await call('/session', undefined, token, { host: 'evil.invalid' })).status,
  ).toBe(403);
  expect(
    (await call('/enroll', {}, token, { 'content-type': 'text/plain' })).status,
  ).toBe(415);
  const valid = await call('/session');
  expect(valid.headers.get('cross-origin-opener-policy')).toBe('same-origin');
  expect(valid.headers.get('cross-origin-resource-policy')).toBe('same-origin');
  expect(valid.headers.get('cache-control')).toBe('no-store');
  expect(valid.headers.get('content-security-policy')).toContain(
    "frame-ancestors 'none'",
  );
  expect((await call('/snapshots', {})).status).toBe(401);
  for (const path of ['/publish', '/bootstrap', '/expire', '/cleanup'])
    expect((await call(path, {})).status).toBe(404);
});

test('another site’s page can’t use the API, though it may link to the dashboard', async () => {
  const from = (site: string) => ({ 'sec-fetch-site': site });
  // A page's plain GET names no origin, and Tailscale adds the owner's login to it.
  for (const site of ['cross-site', 'same-site', 'none'])
    for (const path of ['/session', '/texts?after=unchanged'])
      expect((await call(path, undefined, token, from(site))).status).toBe(403);
  expect(
    (await call('/session', undefined, token, from('same-origin'))).status,
  ).toBe(200);
  const page = await new Promise<number>((resolve, reject) => {
    httpRequest(
      endpoint,
      { headers: { host: new URL(origin).host, ...from('cross-site') } },
      (response) => {
        response.resume();
        resolve(response.statusCode!);
      },
    )
      .on('error', reject)
      .end();
  });
  expect(page).toBe(200);
});

async function pairedBrowser() {
  const { profile, code } = await pending();
  await call('/approvals', await approval(code));
  await call('/confirmations', {
    requestId: code.requestId,
    token: profile.confirmationToken,
  });
  return code;
}

test("browser-scoped sessions expose only that browser's recipient entry and pairing request", async () => {
  await enroll();
  const first = await pairedBrowser();
  const second = await pairedBrowser();
  const waiting = (await pending()).code;
  const scoped = await call(`/session?browserId=${first.browserId}`);
  expect(scoped.status).toBe(200);
  expect(scoped.body).toMatchObject({
    protocol,
    origin,
    owner,
    phone: { installation: phone.installation },
    recipients: [{ browserId: first.browserId }],
    pairing: { requestId: first.requestId, status: 'paired' },
    snapshotRevision: 0,
  });
  expect(scoped.body.version).toMatch(/^[\w-]{43}$/);
  expect(scoped.body).not.toHaveProperty('notificationRevision');
  expect(
    (await call(`/session?browserId=${waiting.browserId}`)).body,
  ).toMatchObject({
    recipients: [],
    pairing: { requestId: waiting.requestId, status: 'pending' },
  });
  const anonymous = (await call('/session?browserId=')).body;
  expect(anonymous).toMatchObject({ recipients: [], pairing: null });
  expect(anonymous.version).not.toBe(scoped.body.version);
  // The phone's unscoped session is unchanged and still lists every recipient.
  const full = (await call('/session')).body;
  expect(
    full.recipients.map((entry: { browserId: string }) => entry.browserId),
  ).toEqual([first.browserId, second.browserId].sort());
  expect(full).toHaveProperty('notificationRevision');
  expect(full).not.toHaveProperty('version');
  expect((await call('/session?browserId=not%20valid')).status).toBe(400);
  expect((await call(`/session?after=${scoped.body.version}`)).status).toBe(
    400,
  );
  expect(
    (await call(`/session?browserId=${first.browserId}&after=bad%20version`))
      .status,
  ).toBe(400);
});

test('held browser sessions ignore unrelated writes, wake on a visible change and time out unchanged', async () => {
  await stop();
  await start({ wait: { holdMs: 1500 } });
  await enroll();
  const browser = await pairedBrowser();
  const path = `/session?browserId=${browser.browserId}`;
  const version = (await call(path)).body.version;
  let settled = false;
  const held = call(`${path}&after=${version}`).then((result) => {
    settled = true;
    return result;
  });
  // Another browser's pending request is invisible to this browser's session.
  const other = await pending();
  await new Promise((resolve) => setTimeout(resolve, 200));
  expect(settled).toBe(false);
  const startedAt = performance.now();
  await call('/approvals', await approval(other.code));
  const woken = await held;
  expect(performance.now() - startedAt).toBeLessThan(1000);
  expect(woken.status).toBe(200);
  expect(woken.body.version).not.toBe(version);
  expect(woken.body.phone.sequence).toBeGreaterThan(0);

  const unchanged = woken.body.version;
  const waitedFrom = performance.now();
  const timedOut = await call(`${path}&after=${unchanged}`);
  expect(performance.now() - waitedFrom).toBeGreaterThanOrEqual(1400);
  expect(timedOut.body.version).toBe(unchanged);
  // A version from another state answers immediately.
  const answeredFrom = performance.now();
  expect((await call(`${path}&after=stale`)).body.version).toBe(unchanged);
  expect(performance.now() - answeredFrom).toBeLessThan(1000);
});

test("the phone's session tells when each browser was paired and last seen", async () => {
  await enroll();
  const pairedAt = now;
  const browser = await pairedBrowser();
  const phoneSession = async () => (await call('/session')).body;
  const before = await phoneSession();
  // The recipient list keeps its exact shape: the phone hashes it into publication reuse.
  expect(before.recipients).toEqual([
    { browserId: browser.browserId, publicKey: browser.publicKey },
  ]);
  expect(before.recipientTimes).toEqual({
    [browser.browserId]: { pairedAt },
  });

  now += 5_000;
  const seen = now;
  const scoped = (await call(`/session?browserId=${browser.browserId}`)).body;
  expect((await phoneSession()).recipientTimes).toEqual({
    [browser.browserId]: { pairedAt, lastSeenAt: seen },
  });
  // The browser's own session carries no times, so its change marker holds.
  expect(scoped).not.toHaveProperty('recipientTimes');
  now += 59_000;
  const again = (await call(`/session?browserId=${browser.browserId}`)).body;
  expect(again.version).toBe(scoped.version);
  expect(
    (await phoneSession()).recipientTimes[browser.browserId].lastSeenAt,
  ).toBe(seen);
  now += 2_000;
  await call(`/session?browserId=${browser.browserId}`);
  expect(
    (await phoneSession()).recipientTimes[browser.browserId].lastSeenAt,
  ).toBe(now);

  // Reading the notifications alone counts too.
  for (const path of ['/snapshots', '/records/none']) {
    now += 61_000;
    await call(`${path}?browserId=${browser.browserId}`);
    expect(
      (await phoneSession()).recipientTimes[browser.browserId].lastSeenAt,
    ).toBe(now);
  }

  // A browser that is not a recipient leaves nothing behind.
  const waiting = (await pending()).code;
  await call(`/session?browserId=${waiting.browserId}`);
  expect(Object.keys((await phoneSession()).recipientTimes)).toEqual([
    browser.browserId,
  ]);
});

test('recipients stored before pairing times were recorded keep working without them', async () => {
  await enroll();
  const browser = await pairedBrowser();
  await stop();
  const db = new DatabaseSync(join(directory, 'receiver.sqlite'));
  db.exec(
    'ALTER TABLE recipients DROP COLUMN paired_at; ALTER TABLE recipients DROP COLUMN last_seen_at;',
  );
  db.close();
  await start();
  const migrated = (await call('/session')).body;
  expect(migrated.recipients).toEqual([
    { browserId: browser.browserId, publicKey: browser.publicKey },
  ]);
  expect(migrated.recipientTimes).toEqual({ [browser.browserId]: {} });
  await call(`/session?browserId=${browser.browserId}`);
  expect((await call('/session')).body.recipientTimes).toEqual({
    [browser.browserId]: { lastSeenAt: now },
  });
});

test('a receiver started on a database from before the battery split drops the battery tables and keeps its pairings', async () => {
  await enroll();
  const browser = await pairedBrowser();
  await stop();
  const db = new DatabaseSync(join(directory, 'receiver.sqlite'));
  db.exec(`
    CREATE TABLE IF NOT EXISTS battery_registration (
      id INTEGER PRIMARY KEY CHECK(id=1), installation TEXT NOT NULL REFERENCES phones(id),
      name TEXT NOT NULL, token TEXT NOT NULL, urgent INTEGER NOT NULL, revision INTEGER NOT NULL
    );
    CREATE TABLE IF NOT EXISTS battery_requests (
      id TEXT PRIMARY KEY, installation TEXT NOT NULL REFERENCES phones(id),
      created_at INTEGER NOT NULL, deadline INTEGER NOT NULL, status TEXT NOT NULL,
      ended_at INTEGER, error TEXT, percentage INTEGER, measured_at INTEGER, received_at INTEGER,
      finished INTEGER, urgent_requested_at INTEGER, urgent_status TEXT,
      urgent_finished_at INTEGER, urgent_error TEXT
    );
    CREATE TABLE IF NOT EXISTS battery_latest (
      id INTEGER PRIMARY KEY CHECK(id=1), percentage INTEGER NOT NULL,
      measured_at INTEGER NOT NULL, received_at INTEGER NOT NULL
    );
    INSERT INTO battery_latest VALUES(1, 80, 0, 0);
  `);
  db.close();
  await start();
  expect((await call('/session')).body.recipients).toEqual([
    { browserId: browser.browserId, publicKey: browser.publicKey },
  ]);
  await stop();
  const inspection = new DatabaseSync(join(directory, 'receiver.sqlite'), {
    readOnly: true,
  });
  expect(
    inspection
      .prepare("SELECT name FROM sqlite_master WHERE name LIKE 'battery_%'")
      .all(),
  ).toEqual([]);
  inspection.close();
  await start();
});

test('a committed write wakes held sessions even when its client disconnects first', async () => {
  await stop();
  await start({ wait: { holdMs: 3000 } });
  await enroll();
  const browser = await pairedBrowser();
  const path = `/session?browserId=${browser.browserId}`;
  const version = (await call(path)).body.version;
  const held = call(`${path}&after=${version}`);
  const other = await pending();
  // The connection drops once the body is read, while the approval is still
  // being validated, so the write commits but its response never finishes.
  receiver.server.on('request', (request) => {
    if (request.url === '/api/mirroring/approvals')
      request.on('end', () => request.socket.destroy());
  });
  const startedAt = performance.now();
  await call('/approvals', await approval(other.code)).catch(() => null);
  const woken = await held;
  expect(woken.body.version).not.toBe(version);
  expect(performance.now() - startedAt).toBeLessThan(1500);
});

test('held browser sessions are capped and answered immediately beyond the cap, and leave the phone its own places', async () => {
  await stop();
  await start({ wait: { holdMs: 5000, heldLimit: 2 } });
  const path = '/session?browserId=';
  const version = (await call(path)).body.version;
  const holds = [1, 2].map(() =>
    call(`${path}&after=${version}`).catch(() => null),
  );
  await new Promise((resolve) => setTimeout(resolve, 200));
  const startedAt = performance.now();
  const beyond = await call(`${path}&after=${version}`);
  expect(performance.now() - startedAt).toBeLessThan(1000);
  expect(beyond.body.version).toBe(version);
  // The phone's wait has room of its own.
  let answered = false;
  const { version: listing } = (await call('/texts')).body;
  const phoneWaits = call(`/texts?after=${listing}`)
    .catch(() => null)
    .finally(() => {
      answered = true;
    });
  await new Promise((resolve) => setTimeout(resolve, 300));
  expect(answered).toBe(false);
  await stop();
  await Promise.all([...holds, phoneWaits]);
  await start();
});
