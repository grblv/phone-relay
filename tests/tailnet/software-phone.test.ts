import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { once } from 'node:events';
import { request as httpRequest } from 'node:http';
import { createPairingReceiver } from '../../src/tailnet/server.js';
import { digest } from '../../src/tailnet/validation.js';
import { randomUUID } from 'node:crypto';
import { compactDecrypt, CompactEncrypt } from 'jose';
import type { PairingResult } from '../../src/tailnet/contracts.js';
import {
  acceptPhoneApproval,
  browserPairingCode,
  newBrowserIdentity,
} from '../../src/web/mirroringPairing.js';
import type { PairedBrowser } from '../../src/web/mirroringPairing.js';
import { MirroringLifetime } from '../../src/web/mirroringLifetime.js';
import { ReceiverError } from '../../src/web/mirroringRequest.js';
import { sealDismissal, sealText } from '../../src/web/textToPhone.js';
import { softwarePhone, type SoftwarePhone } from './softwarePhone.js';

// The software phone's commands, checked by the real receiver over HTTP.
const origin = 'https://skylab.example.ts.net';
const owner = 'configured-owner';
const ownerLogin = 'owner@example.com';
let directory: string;
let receiver: ReturnType<typeof createPairingReceiver>;
let endpoint: string;
/** How far the receiver's clock is ahead. */
let ahead = 0;

function call(path: string, data?: unknown, signedIn = true) {
  return new Promise<{ status: number; body: ReturnType<typeof JSON.parse> }>(
    (done, fail) => {
      const request = httpRequest(
        `${endpoint}/api/mirroring${path}`,
        {
          method: data === undefined ? 'GET' : 'POST',
          headers: {
            host: new URL(origin).host,
            ...(signedIn ? { 'tailscale-user-login': ownerLogin } : {}),
            'content-type': 'application/json',
          },
        },
        (response) => {
          const chunks: Buffer[] = [];
          response.on('data', (chunk) => chunks.push(chunk));
          response.on('end', () =>
            done({
              status: response.statusCode!,
              body: JSON.parse(Buffer.concat(chunks).toString('utf8')),
            }),
          );
          response.on('error', fail);
        },
      );
      request.on('error', fail);
      request.end(data === undefined ? undefined : JSON.stringify(data));
    },
  );
}

async function pending() {
  const browser = await newBrowserIdentity(owner, origin);
  const result = await call('/pairings', {
    browserId: browser.browserId,
    publicKey: browser.publicKey,
    commitment: browser.commitment,
    confirmationCommitment: browser.confirmationCommitment,
  });
  return browserPairingCode(browser, result.body as PairingResult);
}

async function pairBrowser(phone: SoftwarePhone) {
  const { code, profile } = await pending();
  const approved = await call('/approvals', await phone.approve(code));
  expect(approved.status).toBe(200);
  const paired = await acceptPhoneApproval(profile, approved.body);
  expect(
    (
      await call('/confirmations', {
        requestId: code.requestId,
        token: profile.confirmationToken,
      })
    ).status,
  ).toBe(200);
  return paired;
}

beforeEach(async () => {
  directory = await mkdtemp(join(resolve('/tmp'), 'software-phone-'));
  ahead = 0;
  receiver = createPairingReceiver(
    {
      origin,
      ownerId: owner,
      ownerLogin,
      databaseFile: join(directory, 'receiver.sqlite'),
      webDirectory: resolve('src/web/dist'),
    },
    { now: () => Date.now() + ahead },
  );
  receiver.server.listen(0, '127.0.0.1');
  await once(receiver.server, 'listening');
  const address = receiver.server.address();
  if (!address || typeof address === 'string')
    throw new Error('Test receiver did not start');
  endpoint = `http://127.0.0.1:${address.port}`;
});
afterEach(async () => {
  const closed = once(receiver.server, 'close');
  receiver.server.close();
  receiver.server.closeAllConnections();
  await closed;
  await rm(directory, { recursive: true, force: true });
});

test('the receiver accepts every command a software phone builds, from enrollment to reset', async () => {
  const phone = await softwarePhone({ origin, owner }, () => receiver.store);
  expect(
    (
      await call(
        '/enroll',
        await phone.enroll(receiver.store.issueEnrollment()),
      )
    ).status,
  ).toBe(200);
  const browser = await pairBrowser(phone);
  expect(browser.phoneKey).toEqual(phone.key);

  const { records, snapshot } = await phone.publish(
    [
      {
        id: 'message',
        appName: 'Synthetic',
        title: 'Hello',
        body: 'Synthetic private body',
        notificationTime: 1,
        truncated: false,
      },
    ],
    [browser],
  );
  for (const record of records)
    expect((await call('/records', record)).status).toBe(200);
  expect((await call('/snapshots', snapshot)).status).toBe(200);
  expect(
    (await call(`/snapshots?browserId=${browser.browserId}`)).body.snapshot.jws,
  ).toBe(snapshot.jws);
  expect(digest(records[0]!.jws)).toHaveLength(64);

  expect(
    (await call('/revocations', await phone.revoke(browser.browserId))).status,
  ).toBe(200);
  expect((await call('/reset', await phone.reset(), false)).status).toBe(200);
  expect(receiver.store.phone()).toBeNull();
});

test('a command the receiver refused leaves the software phone in step for the next one', async () => {
  const phone = await softwarePhone({ origin, owner }, () => receiver.store);
  await call('/enroll', await phone.enroll(receiver.store.issueEnrollment()));
  expect(
    (
      await call(
        '/approvals',
        await phone.approve((await pending()).code, {
          commitment: 'a'.repeat(64),
        }),
      )
    ).status,
  ).not.toBe(200);
  await pairBrowser(phone);
  await pairBrowser(phone);
  expect(receiver.store.phone()).toMatchObject({ sequence: 2, epoch: 2 });
});

const hour = 60 * 60_000;

/** A text as the dashboard sends it; the receiver can't tell what it holds. */
async function sealed(browserId: string, text = 'synthetic') {
  return {
    browserId,
    id: randomUUID(),
    jwe: await new CompactEncrypt(new TextEncoder().encode(text))
      .setProtectedHeader({ alg: 'dir', enc: 'A256GCM', kid: browserId })
      .encrypt(new Uint8Array(32)),
  };
}

async function enrolledPhone() {
  const phone = await softwarePhone({ origin, owner }, () => receiver.store);
  await call('/enroll', await phone.enroll(receiver.store.issueEnrollment()));
  return phone;
}

const waiting = async () =>
  (await call('/texts')).body.texts as { id: string; browserId: string }[];
const listed = async (browserId: string) =>
  (await call(`/session?browserId=${browserId}`)).body.texts;

test('a text waits for the phone until the phone acknowledges it', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const other = await pairBrowser(phone);
  const text = await sealed(browserId);
  expect((await call('/texts', text)).status).toBe(200);
  // A lost answer makes the browser send again.
  expect((await call('/texts', text)).status).toBe(200);

  expect(await waiting()).toEqual([{ id: text.id, browserId }]);
  expect((await call(`/texts/${text.id}`)).body).toEqual({ jwe: text.jwe });
  expect(await listed(browserId)).toEqual([
    { id: text.id, sentAt: expect.any(Number), expired: false },
  ]);
  expect(await listed(other.browserId)).toEqual([]);

  const collected = await phone.collected([text.id]);
  expect((await call('/texts/collected', collected)).status).toBe(200);
  expect(await waiting()).toEqual([]);
  expect(await listed(browserId)).toEqual([]);
  expect((await call(`/texts/${text.id}`)).status).toBe(404);
  expect((await call('/texts/collected', collected)).status).toBe(200);
});

test('only a paired browser leaves a text, and only the enrolled phone collects one', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  expect((await call('/texts', await sealed('stranger'))).status).toBe(403);
  const text = await sealed(browserId);
  expect((await call('/texts', text, false)).status).toBe(401);
  for (const jwe of ['', 'a.b.c', `${text.jwe}.x`, text.jwe.repeat(2_000)])
    expect((await call('/texts', { ...text, jwe })).status).toBe(400);
  // Encrypted to a browser, not with the browser's key for the phone.
  const header = Buffer.from(
    JSON.stringify({ alg: 'ECDH-ES+A128KW', enc: 'A128GCM', kid: browserId }),
  ).toString('base64url');
  expect(
    (await call('/texts', { ...text, jwe: `${header}.a.a.a.a` })).status,
  ).toBe(400);
  await call('/texts', text);

  const impostor = await softwarePhone({ origin, owner });
  expect(
    (await call('/texts/collected', await impostor.collected([text.id])))
      .status,
  ).toBe(401);
  for (const overrides of [
    { type: 'notification-cleanup' },
    { installation: 'another' },
    { ids: 'all' },
    { ids: ['../x'] },
    { extra: true },
  ])
    expect(
      (
        await call(
          '/texts/collected',
          await phone.collected([text.id], overrides),
        )
      ).status,
    ).toBeGreaterThanOrEqual(400);
  expect(await waiting()).toHaveLength(1);
});

test('one browser has at most 20 texts waiting, and can remove one', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const other = await pairBrowser(phone);
  const texts = await Promise.all(
    Array.from({ length: 21 }, () => sealed(browserId)),
  );
  for (const text of texts.slice(0, 20))
    expect((await call('/texts', text)).status).toBe(200);
  expect((await call('/texts', texts[20])).status).toBe(409);
  expect((await call('/texts', await sealed(other.browserId))).status).toBe(
    200,
  );
  const { id } = texts[0]!;
  // Another browser's removal leaves it alone.
  await call(`/texts/${id}/remove`, { browserId: other.browserId });
  expect(await listed(browserId)).toHaveLength(20);
  expect((await call(`/texts/${id}/remove`, { browserId })).status).toBe(200);
  expect(await listed(browserId)).toHaveLength(19);
  expect((await call('/texts', texts[20])).status).toBe(200);
});

test('an uncollected text is deleted after a day and its marker after a week', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const text = await sealed(browserId);
  await call('/texts', text);
  ahead = 24 * hour;
  expect(await waiting()).toEqual([]);
  expect((await call(`/texts/${text.id}`)).status).toBe(404);
  expect(await listed(browserId)).toEqual([
    { id: text.id, sentAt: expect.any(Number), expired: true },
  ]);
  // An expired text no longer counts as waiting.
  for (let sent = 0; sent < 20; sent++)
    expect((await call('/texts', await sealed(browserId))).status).toBe(200);
  ahead = 7 * 24 * hour;
  receiver.store.maintainNotifications();
  expect(
    (await listed(browserId)).some(({ id }: { id: string }) => id === text.id),
  ).toBe(false);
});

test('a held phone request answers when a text arrives, and a held browser when it is collected', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const { version } = (await call('/texts')).body;
  const held = call(`/texts?after=${version}`);
  const text = await sealed(browserId);
  await call('/texts', text);
  expect((await held).body.texts).toEqual([{ id: text.id, browserId }]);

  const session = (await call(`/session?browserId=${browserId}`)).body;
  const heldSession = call(
    `/session?browserId=${browserId}&after=${session.version}`,
  );
  await call('/texts/collected', await phone.collected([text.id]));
  expect((await heldSession).body.texts).toEqual([]);
});

test('revoking a browser deletes its texts, and resetting the phone deletes all', async () => {
  const phone = await enrolledPhone();
  const revoked = await pairBrowser(phone);
  const kept = await pairBrowser(phone);
  await call('/texts', await sealed(revoked.browserId));
  const text = await sealed(kept.browserId);
  await call('/texts', text);
  await call('/revocations', await phone.revoke(revoked.browserId));
  expect(await waiting()).toEqual([{ id: text.id, browserId: kept.browserId }]);
  expect((await call('/texts', await sealed(revoked.browserId))).status).toBe(
    403,
  );
  await call('/reset', await phone.reset(), false);
  await enrolledPhone();
  expect(await waiting()).toEqual([]);
});

const textKey = Buffer.alloc(32, 7).toString('base64url');

/** A dashboard tab of this paired browser, talking to the real receiver; `through` can hold or lose a request. */
function dashboard(
  paired: PairedBrowser,
  through: <T>(path: string, send: () => Promise<T>) => Promise<T> = (
    _path,
    send,
  ) => send(),
) {
  let profile = paired;
  return new MirroringLifetime(
    owner,
    origin,
    () => ({
      load: async () => ({ generation: 0, profile }),
      save: async (_owner, _generation, next) => {
        profile = next as PairedBrowser;
        return true;
      },
      forget: async () => ({ deleted: false, notified: false }),
      onChange: () => () => {},
    }),
    <T>(path: string, body?: unknown) =>
      through(path, async () => {
        const response = await call(path, body);
        if (response.status !== 200) throw new Error(response.body.error);
        return response.body as T;
      }),
    () => true,
  );
}

async function sync(
  phone: SoftwarePhone,
  browser: PairedBrowser,
  key: string | undefined = textKey,
  state = 'synced',
) {
  const { snapshot } = await phone.publish(
    [],
    [browser],
    { state },
    state === 'synced' && key ? { [browser.browserId]: key } : undefined,
  );
  expect((await call('/snapshots', snapshot)).status).toBe(200);
}

test('a pushed text reaches the phone readable and bound to its browser, and leaves the dashboard once collected', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await sync(phone, browser);
  const tab = dashboard(browser);
  await tab.check();
  expect(tab.getSnapshot().texts).toEqual({ canPush: true, items: [] });

  const id = randomUUID();
  const text = 'https://example.com/ür 😀\n second line ';
  await tab.pushText(id, text);
  const { jwe } = (await call(`/texts/${id}`)).body;
  const opened = await compactDecrypt(jwe, Buffer.from(textKey, 'base64url'));
  expect(JSON.parse(new TextDecoder().decode(opened.plaintext))).toEqual({
    protocol: 'phone-relay-pairing/1',
    type: 'text-to-phone',
    origin,
    owner,
    installation: phone.installation,
    browserId: browser.browserId,
    id,
    text,
    sentAt: expect.any(Number),
  });

  const item = { id, sentAt: expect.any(Number), expired: false, text };
  await tab.check();
  expect(tab.getSnapshot().texts.items).toEqual([item]);
  // After a reload the text comes back from the receiver.
  const reloaded = dashboard(browser);
  await reloaded.check();
  expect(reloaded.getSnapshot().texts.items).toEqual([item]);

  await call('/texts/collected', await phone.collected([id]));
  await tab.check();
  expect(tab.getSnapshot().texts.items).toEqual([]);
  tab.close();
  reloaded.close();
});

test('a pushed text carries the receiver’s time, not a wrong browser clock', async () => {
  // The browser's clock is two days behind the receiver's, which the phone shares.
  ahead = 48 * hour;
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await sync(phone, browser);
  const tab = dashboard(browser);
  await tab.check();
  const id = randomUUID();
  await tab.pushText(id, 'synthetic');
  const { jwe } = (await call(`/texts/${id}`)).body;
  const opened = await compactDecrypt(jwe, Buffer.from(textKey, 'base64url'));
  const { sentAt } = JSON.parse(new TextDecoder().decode(opened.plaintext));
  expect(Math.abs(sentAt - (Date.now() + ahead))).toBeLessThan(60_000);
  tab.close();
});

test('a text pushed after the computer slept carries the receiver’s time, and is not sent without it', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await sync(phone, browser);
  let offline = false;
  const tab = dashboard(browser, async (_path, send) => {
    if (offline) throw new ReceiverError('Synthetic offline', false);
    return send();
  });
  await tab.check();
  // Asleep, the page's monotonic clock stands still while the time of day moves on.
  const real = Date.now;
  let asleep = 2 * hour;
  const clock = vi.spyOn(Date, 'now').mockImplementation(() => real() + asleep);
  try {
    const id = randomUUID();
    // The check that waking starts is still running.
    const woke = tab.check();
    await tab.pushText(id, 'synthetic');
    await woke;
    const { jwe } = (await call(`/texts/${id}`)).body;
    const opened = await compactDecrypt(jwe, Buffer.from(textKey, 'base64url'));
    const { sentAt } = JSON.parse(new TextDecoder().decode(opened.plaintext));
    expect(Math.abs(sentAt - Date.now())).toBeLessThan(60_000);

    asleep = 4 * hour;
    offline = true;
    const lost = randomUUID();
    await expect(tab.pushText(lost, 'synthetic')).rejects.toThrow(
      'Synthetic offline',
    );
    offline = false;
    expect((await call(`/texts/${lost}`)).status).toBe(404);
    await tab.pushText(lost, 'synthetic');
    expect((await call(`/texts/${lost}`)).status).toBe(200);
  } finally {
    clock.mockRestore();
    tab.close();
  }
});

test('a waiting text can be removed, also while mirroring is off', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await sync(phone, browser);
  const tab = dashboard(browser);
  await tab.check();
  const id = randomUUID();
  await tab.pushText(id, 'synthetic');
  await sync(phone, browser, undefined, 'stopped');
  await tab.check();
  expect(tab.getSnapshot().notifications.status).toBe('stopped');
  expect(tab.getSnapshot().texts.items).toMatchObject([
    { id, text: 'synthetic' },
  ]);
  // A tab opened now has no key to read it with, but still lists it.
  const late = dashboard(browser);
  await late.check();
  expect(late.getSnapshot().texts.items).toEqual([
    { id, sentAt: expect.any(Number), expired: false },
  ]);
  await late.removeText(id);
  // At once, without waiting for the next read.
  expect(late.getSnapshot().texts.items).toEqual([]);
  await tab.check();
  expect(tab.getSnapshot().texts.items).toEqual([]);
  tab.close();
  late.close();
});

test('without a key from the phone the dashboard offers no push', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await sync(phone, browser, '');
  const tab = dashboard(browser);
  await tab.check();
  expect(tab.getSnapshot().notifications.status).toBe('synced');
  expect(tab.getSnapshot().texts.canPush).toBe(false);
  await expect(tab.pushText(randomUUID(), 'synthetic')).rejects.toThrow();
  tab.close();
});

// Written before the Android tests of the interop run, which open it.
test.runIf(process.env.TEXT_INTEROP_FILE)(
  '[interop:text] the dashboard seals a text for the Android app to open',
  async () => {
    const browserId = 'laptop';
    const profile = {
      ...(await newBrowserIdentity(owner, origin)),
      browserId,
      installation: 'phone',
      phoneKey: (await softwarePhone({ origin, owner })).key,
    };
    const jwe = await sealText(
      profile,
      textKey,
      'sealed',
      ' Zażółć 😀\n"https://example.com"\u0001 ',
      Date.now(),
    );
    const dismissal = await sealDismissal(
      profile,
      textKey,
      'dismissal',
      { record: 'chat', revision: 4 },
      Date.now(),
    );
    await writeFile(
      process.env.TEXT_INTEROP_FILE!,
      JSON.stringify({ origin, owner, browserId, textKey, jwe, dismissal }),
    );
  },
);

/** A dismissal as the dashboard sends it: the receiver sees which record, never who sealed it. */
async function dismissal(browserId: string, record = 'record', revision = 1) {
  return { ...(await sealed(browserId)), record, revision };
}
const waitingDismissals = async () =>
  (await call('/texts')).body.dismissals as unknown[];
const listedDismissals = async (browserId: string) =>
  (await call(`/session?browserId=${browserId}`)).body.dismissals;

test('a dismissal waits for the phone until the phone acknowledges it', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const other = await pairBrowser(phone);
  const sent = await dismissal(browserId, 'chat', 4);
  expect((await call('/dismissals', sent)).status).toBe(200);
  // A lost answer makes the browser send again.
  expect((await call('/dismissals', sent)).status).toBe(200);

  expect(await waitingDismissals()).toEqual([sent]);
  expect(await listedDismissals(browserId)).toEqual([
    { record: 'chat', revision: 4 },
  ]);
  expect(await listedDismissals(other.browserId)).toEqual([]);

  const collected = await phone.collected([sent.id]);
  expect((await call('/texts/collected', collected)).status).toBe(200);
  expect(await waitingDismissals()).toEqual([]);
  expect(await listedDismissals(browserId)).toEqual([]);
});

test('only a paired browser leaves a well-formed dismissal, at most 200 at once', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  expect((await call('/dismissals', await dismissal('stranger'))).status).toBe(
    403,
  );
  const sent = await dismissal(browserId);
  expect((await call('/dismissals', sent, false)).status).toBe(401);
  for (const changes of [
    { jwe: 'a.b.c' },
    { jwe: sent.jwe.repeat(10) },
    { record: '../x' },
    { revision: 0 },
    { revision: 1.5 },
    { revision: '1' },
  ])
    expect((await call('/dismissals', { ...sent, ...changes })).status).toBe(
      400,
    );
  for (let index = 0; index < 200; index++)
    expect(
      (await call('/dismissals', await dismissal(browserId, `r${index}`)))
        .status,
    ).toBe(200);
  const refused = await call('/dismissals', sent);
  expect(refused.status).toBe(409);
  expect(refused.body.error).toBe('200 dismissals already wait for the phone.');
});

test('a dismissal the phone never collected goes after a day', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  await call('/dismissals', await dismissal(browserId));
  ahead = 24 * hour;
  expect(await waitingDismissals()).toEqual([]);
  expect(await listedDismissals(browserId)).toEqual([]);
});

test("the phone's listing is held on its own wait, far longer than a browser session's", async () => {
  receiver.server.close();
  receiver.server.closeAllConnections();
  receiver = createPairingReceiver(
    {
      origin,
      ownerId: owner,
      ownerLogin,
      databaseFile: join(directory, 'receiver.sqlite'),
    },
    { wait: { holdMs: 200 } },
  );
  receiver.server.listen(0, '127.0.0.1');
  await once(receiver.server, 'listening');
  endpoint = `http://127.0.0.1:${(receiver.server.address() as { port: number }).port}`;
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const session = (await call(`/session?browserId=${browserId}`)).body;
  const { version } = (await call('/texts')).body;
  let answered = false;
  const held = call(`/texts?after=${version}`).finally(() => {
    answered = true;
  });
  const startedAt = performance.now();
  await call(`/session?browserId=${browserId}&after=${session.version}`);
  expect(performance.now() - startedAt).toBeLessThan(1000);
  await new Promise((resolve) => setTimeout(resolve, 1500));
  expect(answered).toBe(false);
  const text = await sealed(browserId);
  await call('/texts', text);
  expect((await held).body.texts).toEqual([{ id: text.id, browserId }]);
});

test('a held phone request answers when a dismissal arrives', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const { version } = (await call('/texts')).body;
  const held = call(`/texts?after=${version}`);
  const sent = await dismissal(browserId);
  await call('/dismissals', sent);
  expect((await held).body.dismissals).toEqual([sent]);
});

test('revoking a browser deletes its dismissals, and resetting the phone deletes all', async () => {
  const phone = await enrolledPhone();
  const revoked = await pairBrowser(phone);
  const kept = await pairBrowser(phone);
  await call('/dismissals', await dismissal(revoked.browserId));
  const sent = await dismissal(kept.browserId);
  await call('/dismissals', sent);
  await call('/revocations', await phone.revoke(revoked.browserId));
  expect(await waitingDismissals()).toEqual([sent]);
  await call('/reset', await phone.reset(), false);
  await enrolledPhone();
  expect(await waitingDismissals()).toEqual([]);
});

const chat = {
  id: 'chat',
  appName: 'Chat',
  title: 'Ana',
  body: 'Lunch?',
  notificationTime: 1,
  truncated: false,
  dismissable: true,
};

test('the dashboard seals a dismissal for the phone and keeps the row hidden until the phone drops it', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  const published = await phone.publish(
    [chat],
    [browser],
    {},
    {
      [browser.browserId]: textKey,
    },
  );
  for (const record of published.records) await call('/records', record);
  await call('/snapshots', published.snapshot);
  const tab = dashboard(browser);
  await tab.check();
  const [record] = tab.getSnapshot().notifications.records;
  expect(tab.getSnapshot().dismissals).toEqual([]);

  const dismissing = tab.dismiss(record!);
  // The row goes at once, before the receiver answers.
  const hidden = [{ record: 'chat', revision: record!.revision }];
  expect(tab.getSnapshot().dismissals).toEqual(hidden);
  await dismissing;
  const [waiting] = (await call('/texts')).body.dismissals;
  expect(waiting).toMatchObject(hidden[0]!);
  const opened = await compactDecrypt(
    waiting.jwe,
    Buffer.from(textKey, 'base64url'),
  );
  expect(JSON.parse(new TextDecoder().decode(opened.plaintext))).toEqual({
    protocol: 'phone-relay-pairing/1',
    type: 'dismissal',
    origin,
    owner,
    installation: phone.installation,
    browserId: browser.browserId,
    id: waiting.id,
    record: 'chat',
    revision: record!.revision,
    sentAt: expect.any(Number),
  });
  await tab.check();
  expect(tab.getSnapshot().dismissals).toEqual(hidden);
  // After a reload the receiver still says it waits.
  const reloaded = dashboard(browser);
  await reloaded.check();
  expect(reloaded.getSnapshot().dismissals).toEqual(hidden);

  await sync(phone, browser);
  await call('/texts/collected', await phone.collected([waiting.id]));
  await tab.check();
  expect(tab.getSnapshot().dismissals).toEqual([]);
  tab.close();
  reloaded.close();
});

test('a dismissal the phone acknowledged without dropping the record shows its row again', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  const published = await phone.publish(
    [chat],
    [browser],
    {},
    { [browser.browserId]: textKey },
  );
  for (const record of published.records) await call('/records', record);
  await call('/snapshots', published.snapshot);
  let release = () => {};
  let hold: Promise<void> | undefined;
  const tab = dashboard(browser, async (path, send) => {
    const answer = await send();
    if (path.startsWith('/session')) await hold;
    return answer;
  });
  await tab.check();
  const [record] = tab.getSnapshot().notifications.records;

  // This session was read before the dismissal, so it can't tell that the phone has it.
  hold = new Promise((resolve) => {
    release = resolve;
  });
  const early = tab.check();
  await new Promise((resolve) => setTimeout(resolve, 100));
  await tab.dismiss(record!);
  const [waiting] = (await call('/texts')).body.dismissals;
  await call('/texts/collected', await phone.collected([waiting.id]));
  release();
  await early;
  expect(tab.getSnapshot().dismissals).toHaveLength(1);

  hold = undefined;
  await tab.check();
  expect(tab.getSnapshot().dismissals).toEqual([]);
  expect(tab.getSnapshot().notifications.records).toHaveLength(1);
  tab.close();
});

test('a refused dismissal brings the row back and gives the receiver’s reason', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  const published = await phone.publish(
    [chat],
    [browser],
    {},
    {
      [browser.browserId]: textKey,
    },
  );
  for (const record of published.records) await call('/records', record);
  await call('/snapshots', published.snapshot);
  for (let index = 0; index < 200; index++)
    await call('/dismissals', await dismissal(browser.browserId, `r${index}`));
  const tab = dashboard(browser);
  await tab.check();
  const [record] = tab.getSnapshot().notifications.records;
  await expect(tab.dismiss(record!)).rejects.toThrow(
    '200 dismissals already wait for the phone.',
  );
  expect(
    tab.getSnapshot().dismissals.some((waiting) => waiting.record === 'chat'),
  ).toBe(false);
  tab.close();
});
