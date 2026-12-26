import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { mkdtemp, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { once } from 'node:events';
import { request as httpRequest } from 'node:http';
import { createPairingReceiver } from '../../src/tailnet/server.js';
import { digest } from '../../src/tailnet/validation.js';
import { createHash, randomUUID } from 'node:crypto';
import { compactDecrypt, CompactEncrypt } from 'jose';
import type { PairingResult } from '../../src/tailnet/contracts.js';
import {
  acceptPhoneApproval,
  browserPairingCode,
  newBrowserIdentity,
} from '../../src/web/mirroringPairing.js';
import type { PairedBrowser } from '../../src/web/mirroringPairing.js';
import { listedItems } from '../../src/web/listedItems.js';
import { MirroringLifetime } from '../../src/web/mirroringLifetime.js';
import { ReceiverError } from '../../src/web/mirroringRequest.js';
import {
  sealDismissal,
  sealMute,
  sealText,
} from '../../src/web/textToPhone.js';
import type { BrowserPairingVault } from '../../src/web/mirroringPairingVault.js';
import type { SentText, SentTextStore } from '../../src/web/sentTexts.js';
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
    { type: 'notification-snapshot' },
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
  const refused = await call('/texts', texts[20]);
  expect(refused.status).toBe(409);
  expect(refused.body.error).toBe('20 texts already wait for the phone.');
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

/** The browser's database of sent texts, which outlives a tab. */
function sentTextStore() {
  const rows = new Map<string, SentText>();
  const store: SentTextStore = {
    load: async () => [...rows.values()],
    save: async (text, current) => {
      if (current()) rows.set(text.id, text);
    },
    remove: async (ids) => {
      for (const id of ids) rows.delete(id);
    },
    clear: async () => rows.clear(),
  };
  return { rows, store };
}

/** A dashboard tab of this paired browser, talking to the real receiver; `through` can hold or lose a request. */
function dashboard(
  paired: PairedBrowser,
  through: <T>(path: string, send: () => Promise<T>) => Promise<T> = (
    _path,
    send,
  ) => send(),
  sentTexts: SentTextStore = sentTextStore().store,
  onChange: BrowserPairingVault['onChange'] = () => () => {},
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
      forget: async () => ({ deleted: true, notified: true }),
      announceRevocation: () => {},
      onChange,
    }),
    <T>(path: string, body?: unknown) =>
      through(path, async () => {
        const response = await call(path, body);
        if (response.status !== 200) throw new Error(response.body.error);
        return response.body as T;
      }),
    () => true,
    false,
    sentTexts,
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

test('a pushed text reaches the phone readable and bound to its browser, and reads as delivered once collected', async () => {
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
  expect(tab.getSnapshot().texts.items).toEqual([{ ...item, delivered: true }]);
  tab.close();
  reloaded.close();
});

/** A synced tab, its phone, and the browser's own database of sent texts. */
async function pushing() {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await sync(phone, browser);
  const { rows, store } = sentTextStore();
  const open = (through?: Parameters<typeof dashboard>[1]) =>
    dashboard(browser, through, store);
  const tab = open();
  await tab.check();
  return { phone, browser, rows, store, open, tab };
}
const items = (tab: MirroringLifetime) => tab.getSnapshot().texts.items;
const collect = async (phone: SoftwarePhone, ...ids: string[]) =>
  call('/texts/collected', await phone.collected(ids));

test('a delivered text is still there after a reload, and only its sealed form is stored', async () => {
  const { phone, rows, open, tab } = await pushing();
  const id = randomUUID();
  await tab.pushText(id, 'synthetic secret');
  expect(items(tab)).toMatchObject([{ id, text: 'synthetic secret' }]);
  await collect(phone, id);
  tab.close();
  const reloaded = open();
  await reloaded.check();
  expect(items(reloaded)).toEqual([
    {
      id,
      sentAt: expect.any(Number),
      expired: false,
      text: 'synthetic secret',
      delivered: true,
    },
  ]);
  const stored = JSON.stringify([...rows.values()]);
  expect(stored).not.toContain('synthetic secret');
  expect(stored).not.toContain(textKey);
  reloaded.close();
});

test('a revocation announced after pairing again leaves the stored texts alone', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await sync(phone, browser);
  const { store } = sentTextStore();
  const id = randomUUID();
  const tab = dashboard(browser, undefined, store);
  await tab.check();
  await tab.pushText(id, 'pushed since');
  await collect(phone, id);
  await tab.check();

  let announce!: Parameters<BrowserPairingVault['onChange']>[0];
  const waiting = dashboard(browser, undefined, store, (listener) => {
    announce = listener;
    return () => {};
  });
  await waiting.check();
  announce({ owner, type: 'revoked' });
  expect(waiting.getSnapshot().texts.items).toEqual([]);
  await waiting.check();
  expect(waiting.getSnapshot().texts.items).toEqual([
    expect.objectContaining({ id, delivered: true }),
  ]);
});

test('a read begun before the receiver took the text never makes it delivered', async () => {
  const { browser, store } = await pushing();
  let hold: Promise<void> | undefined;
  let answered = () => {};
  const tab = dashboard(
    browser,
    async (path, send) => {
      const answer = await send();
      if (path.startsWith('/session') && hold) {
        answered();
        await hold;
      }
      return answer;
    },
    store,
  );
  await tab.check();
  let release = () => {};
  hold = new Promise((done) => {
    release = done;
  });
  const early = new Promise<void>((done) => {
    answered = done;
  });
  const reading = tab.check();
  await early;
  hold = undefined;
  const id = randomUUID();
  await tab.pushText(id, 'synthetic');
  release();
  await reading;
  expect(items(tab)).toEqual([
    { id, sentAt: expect.any(Number), expired: false, text: 'synthetic' },
  ]);
  tab.close();
});

test('a text that never reached the receiver is neither listed nor stored', async () => {
  const { browser, rows, store } = await pushing();
  const tab = dashboard(
    browser,
    async (path, send) => {
      if (path === '/texts')
        throw new ReceiverError('Synthetic offline', false);
      return send();
    },
    store,
  );
  await tab.check();
  await expect(tab.pushText(randomUUID(), 'synthetic')).rejects.toThrow();
  await tab.check();
  expect(items(tab)).toEqual([]);
  expect(rows.size).toBe(0);
  tab.close();
});

test('a withdrawn text never reads as delivered, also when the tab closed halfway', async () => {
  const { browser, rows, store, open, tab } = await pushing();
  const id = randomUUID();
  await tab.pushText(id, 'synthetic');
  await tab.removeText(id);
  await tab.check();
  expect(items(tab)).toEqual([]);

  const halfway = randomUUID();
  const lossy = dashboard(
    browser,
    async (path, send) => {
      if (path.endsWith('/remove')) throw new Error('Synthetic close');
      return send();
    },
    store,
  );
  await lossy.check();
  await lossy.pushText(halfway, 'synthetic');
  await expect(lossy.removeText(halfway)).rejects.toThrow('Synthetic close');
  expect(rows.size).toBe(0);
  // The receiver still has it, so it shows, and goes without a word once it is gone.
  const reloaded = open();
  await reloaded.check();
  expect(items(reloaded)).toMatchObject([{ id: halfway }]);
  await call(`/texts/${halfway}/remove`, { browserId: browser.browserId });
  await reloaded.check();
  expect(items(reloaded)).toEqual([]);
  for (const each of [tab, lossy, reloaded]) each.close();
});

test('a text withdrawn before its push was answered never reads as delivered', async () => {
  const { browser, rows, store } = await pushing();
  let taken = () => {};
  const accepted = new Promise<void>((resolve) => {
    taken = resolve;
  });
  let answer = () => {};
  const held = new Promise<void>((resolve) => {
    answer = resolve;
  });
  const tab = dashboard(
    browser,
    async (path, send) => {
      const response = await send();
      if (path === '/texts') {
        taken();
        await held;
      }
      return response;
    },
    store,
  );
  await tab.check();
  const id = randomUUID();
  const push = tab.pushText(id, 'synthetic');
  await accepted;
  await tab.check();
  expect(items(tab)).toMatchObject([{ id }]);
  await tab.removeText(id);
  answer();
  await push;
  await tab.check();
  expect(items(tab)).toEqual([]);
  expect(rows.size).toBe(0);
  tab.close();
});

test('a text whose stored copy can’t be removed is not withdrawn', async () => {
  const { browser, store, tab } = await pushing();
  const id = randomUUID();
  await tab.pushText(id, 'synthetic');
  const failing = () => Promise.reject(new Error('Synthetic storage'));
  const later = dashboard(browser, undefined, {
    ...store,
    load: failing,
    remove: failing,
  });
  await later.check();
  await expect(later.removeText(id)).rejects.toThrow('Synthetic storage');
  expect((await call(`/texts/${id}`)).status).toBe(200);
  tab.close();
  later.close();
});

test.each([
  ['nothing else happened', false],
  ['the phone collected another text', true],
])(
  'delivered texts survive a sleep, and the tab checks again, when %s',
  async (_name, collected) => {
    vi.stubGlobal('window', new EventTarget());
    vi.stubGlobal(
      'document',
      Object.assign(new EventTarget(), { hidden: false }),
    );
    const { phone, rows, tab } = await pushing();
    const real = Date.now;
    let clock: { mockRestore(): void } | undefined;
    try {
      const [first, second] = [randomUUID(), randomUUID()];
      await tab.pushText(first, 'first');
      await collect(phone, first);
      await tab.pushText(second, 'second');
      tab.setActive(true);
      await vi.waitFor(() =>
        expect(items(tab)).toContainEqual(
          expect.objectContaining({ id: first, delivered: true }),
        ),
      );
      // Asleep, the page's monotonic clock stands still while the time of day moves on.
      clock = vi.spyOn(Date, 'now').mockImplementation(() => real() + 2 * hour);
      if (collected) await collect(phone, second);
      await new Promise((resolve) => setTimeout(resolve, 3_500));
      await vi.waitFor(
        () => {
          expect(tab.getSnapshot().notifications.status).toBe('synced');
          expect(items(tab)).toContainEqual(
            expect.objectContaining({ id: first, delivered: true }),
          );
        },
        { timeout: 5_000 },
      );
      expect(rows.size).toBe(2);
    } finally {
      clock?.mockRestore();
      tab.close();
      vi.unstubAllGlobals();
    }
  },
);

test('removing a delivered text deletes this browser’s copy without asking the receiver', async () => {
  const { phone, browser, rows, store, tab } = await pushing();
  const id = randomUUID();
  await tab.pushText(id, 'synthetic');
  await collect(phone, id);
  const paths: string[] = [];
  const later = dashboard(
    browser,
    (path, send) => {
      paths.push(path);
      return send();
    },
    store,
  );
  await later.check();
  await later.removeText(id);
  expect(items(later)).toEqual([]);
  expect(rows.size).toBe(0);
  expect(paths.filter((path) => path.includes('remove'))).toEqual([]);
  tab.close();
  later.close();
});

test('delivered texts go after 24 hours, and an expired one is not delivered', async () => {
  const { phone, rows, tab } = await pushing();
  const delivered = randomUUID();
  const never = randomUUID();
  await tab.pushText(delivered, 'collected');
  await collect(phone, delivered);
  await tab.pushText(never, 'never collected');
  await tab.check();
  expect(items(tab)).toHaveLength(2);
  ahead = 24 * hour + 60_000;
  await tab.check();
  expect(items(tab)).toEqual([
    {
      id: never,
      sentAt: expect.any(Number),
      expired: true,
      text: 'never collected',
    },
  ]);
  expect(rows.size).toBe(0);
  tab.close();
});

test('the 21st delivered text drops the oldest', async () => {
  const { phone, rows, tab } = await pushing();
  const ids = Array.from({ length: 21 }, () => randomUUID());
  for (const id of ids) {
    ahead += 1000;
    await tab.pushText(id, id);
    await collect(phone, id);
  }
  await tab.check();
  expect(items(tab).map(({ id }) => id)).toEqual(ids.slice(1).reverse());
  expect(rows.size).toBe(20);
  tab.close();
});

test('turning mirroring off erases delivered texts and keeps waiting ones', async () => {
  const { phone, browser, rows, tab } = await pushing();
  const [delivered, waits] = [randomUUID(), randomUUID()];
  await tab.pushText(delivered, 'collected');
  await collect(phone, delivered);
  await tab.pushText(waits, 'waits');
  await sync(phone, browser, undefined, 'stopped');
  await tab.check();
  expect(items(tab)).toMatchObject([{ id: waits, text: 'waits' }]);
  expect([...rows.keys()]).toEqual([waits]);
  tab.close();
});

test('a revoked browser’s texts are erased, not delivered', async () => {
  const { phone, browser, rows, tab } = await pushing();
  await tab.pushText(randomUUID(), 'synthetic');
  await call('/revocations', await phone.revoke(browser.browserId));
  await tab.check();
  expect(items(tab)).toEqual([]);
  await vi.waitFor(() => expect(rows.size).toBe(0));
  tab.close();
});

test('forgetting the browser, or pairing it again, erases its texts', async () => {
  const { phone, browser, rows, store, tab } = await pushing();
  await tab.pushText(randomUUID(), 'synthetic');
  const kept = [...rows.values()];
  await tab.forget();
  expect(rows.size).toBe(0);
  for (const text of kept) rows.set(text.id, text);
  await call('/revocations', await phone.revoke(browser.browserId));
  const again = await pairBrowser(phone);
  await sync(phone, again);
  const next = dashboard(again, undefined, store);
  await next.check();
  expect(items(next)).toEqual([]);
  expect(rows.size).toBe(0);
  tab.close();
  next.close();
});

test('a copy the phone’s current key can’t open is dropped', async () => {
  const { phone, browser, rows, open, tab } = await pushing();
  const id = randomUUID();
  await tab.pushText(id, 'synthetic');
  await collect(phone, id);
  tab.close();
  await sync(phone, browser, Buffer.alloc(32, 9).toString('base64url'));
  const reloaded = open();
  await reloaded.check();
  expect(items(reloaded)).toEqual([]);
  expect(rows.size).toBe(0);
  reloaded.close();
});

test('without storage a push still counts, and its text stays until the tab reloads', async () => {
  const { phone, browser } = await pushing();
  const failing = () => Promise.reject(new Error('Synthetic storage'));
  const broken: SentTextStore = {
    load: failing,
    save: failing,
    remove: failing,
    clear: failing,
  };
  const tab = dashboard(browser, undefined, broken);
  await tab.check();
  const [id, withdrawn] = [randomUUID(), randomUUID()];
  await tab.pushText(id, 'synthetic');
  await tab.pushText(withdrawn, 'withdrawn');
  await tab.removeText(withdrawn);
  await collect(phone, id);
  await tab.check();
  expect(items(tab)).toMatchObject([{ id, delivered: true }]);
  await tab.removeText(id);
  expect(items(tab)).toEqual([]);
  tab.close();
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
      { record: 'chat', revision: 4, hash: 'f'.repeat(64) },
      Date.now(),
    );
    const mute = await sealMute(
      profile,
      textKey,
      'mute',
      'chat-app',
      Date.now(),
    );
    await writeFile(
      process.env.TEXT_INTEROP_FILE!,
      JSON.stringify({
        origin,
        owner,
        browserId,
        textKey,
        jwe,
        dismissal,
        mute,
      }),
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
  // The browser reads back what it dismissed from the sealed part.
  expect(await listedDismissals(browserId)).toEqual([
    { id: sent.id, jwe: sent.jwe },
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
  const sent = await dismissal(browserId);
  await call('/dismissals', sent);
  ahead = 24 * hour;
  expect(await waitingDismissals()).toEqual([]);
  expect(await listedDismissals(browserId)).toEqual([]);
  // Nothing of it is left, so it counts as new.
  await call('/dismissals', sent);
  expect(await waitingDismissals()).toEqual([sent]);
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

const waitingMutes = async () => (await call('/texts')).body.mutes as unknown[];
const listedMutes = async (browserId: string) =>
  (await call(`/session?browserId=${browserId}`)).body.mutes;

test('a mute waits for the phone until the phone acknowledges it', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const other = await pairBrowser(phone);
  const sent = await sealed(browserId);
  expect((await call('/mutes', sent)).status).toBe(200);
  // A lost answer makes the browser send again.
  expect((await call('/mutes', sent)).status).toBe(200);

  expect(await waitingMutes()).toEqual([sent]);
  // The browser reads back which app it muted from the sealed part.
  expect(await listedMutes(browserId)).toEqual([
    { id: sent.id, jwe: sent.jwe },
  ]);
  expect(await listedMutes(other.browserId)).toEqual([]);

  const stranger = await softwarePhone({ origin, owner });
  expect(
    (await call('/texts/collected', await stranger.collected([sent.id])))
      .status,
  ).toBeGreaterThanOrEqual(400);
  expect(await waitingMutes()).toEqual([sent]);
  await call('/texts/collected', await phone.collected([sent.id]));
  expect(await waitingMutes()).toEqual([]);
  expect(await listedMutes(browserId)).toEqual([]);
});

test('only a paired browser leaves a well-formed mute, at most 200 at once', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const other = await pairBrowser(phone);
  expect((await call('/mutes', await sealed('stranger'))).status).toBe(403);
  const sent = await sealed(browserId);
  expect((await call('/mutes', sent, false)).status).toBe(401);
  for (const changes of [
    { jwe: 'a.b.c' },
    { jwe: sent.jwe.repeat(10) },
    { id: '../x' },
  ])
    expect((await call('/mutes', { ...sent, ...changes })).status).toBe(400);
  for (let index = 0; index < 200; index++)
    expect((await call('/mutes', await sealed(browserId))).status).toBe(200);
  const refused = await call('/mutes', sent);
  expect(refused.status).toBe(409);
  expect(refused.body.error).toBe('200 mutes already wait for the phone.');
  expect((await call('/mutes', await sealed(other.browserId))).status).toBe(
    200,
  );
});

test('a mute the phone never collected goes after a day', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const sent = await sealed(browserId);
  await call('/mutes', sent);
  ahead = 24 * hour;
  expect(await waitingMutes()).toEqual([]);
  expect(await listedMutes(browserId)).toEqual([]);
  // Nothing of it is left, so it counts as new.
  await call('/mutes', sent);
  expect(await waitingMutes()).toEqual([sent]);
});

test('daily maintenance deletes what the phone never collected, also when nobody asks for it', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const text = await sealed(browserId);
  await call('/texts', text);
  await call('/dismissals', await dismissal(browserId));
  await call('/mutes', await sealed(browserId));
  ahead = 24 * hour;
  receiver.store.maintainNotifications();
  // Back to when nothing was too old to list, so only what was deleted is missing.
  ahead = 0;
  const { dismissals, mutes } = (await call('/texts')).body;
  expect({ dismissals, mutes }).toEqual({ dismissals: [], mutes: [] });
  expect((await call(`/texts/${text.id}`)).body.jwe).not.toBe(text.jwe);
});

test('a browser can’t replace what another browser left under the same ID', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const other = await pairBrowser(phone);
  for (const path of ['/texts', '/dismissals', '/mutes']) {
    const sent = await dismissal(browserId);
    const taken = { ...(await dismissal(other.browserId)), id: sent.id };
    expect((await call(path, sent)).status).toBe(200);
    expect((await call(path, taken)).status).toBe(409);
  }
  const { texts, dismissals, mutes } = (await call('/texts')).body;
  for (const left of [texts, dismissals, mutes])
    expect(left).toEqual([expect.objectContaining({ browserId })]);
});

test('the phone and the browser can read their listings, and the phone acknowledge its own, however much waits', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const { jwe } = await sealed(browserId, 'x'.repeat(1_300));
  const left = Array.from({ length: 400 }, (_, index) =>
    `${index}-`.padEnd(100, 'x'),
  );
  for (const [index, id] of left.entries())
    expect(
      (
        await call(index < 200 ? '/dismissals' : '/mutes', {
          browserId,
          id,
          jwe,
          record: `r${index}`,
          revision: 1,
        })
      ).status,
    ).toBe(200);

  // The dashboard refuses a longer answer too.
  const session = await call(`/session?browserId=${browserId}`);
  expect(JSON.stringify(session.body).length).toBeLessThanOrEqual(524_288);

  const collected: string[] = [];
  for (let round = 0; round < 4 && collected.length < left.length; round++) {
    const { body } = await call('/texts');
    // The phone refuses a longer answer.
    expect(JSON.stringify(body).length).toBeLessThanOrEqual(524_288);
    const ids = [...body.dismissals, ...body.mutes].map(({ id }) => id);
    expect(
      (await call('/texts/collected', await phone.collected(ids))).status,
    ).toBe(200);
    collected.push(...ids);
  }
  expect(collected).toEqual(left);
});

test('the phone can acknowledge 800 items at once', async () => {
  const phone = await enrolledPhone();
  const ids = Array.from({ length: 800 }, () => randomUUID());
  expect(
    (await call('/texts/collected', await phone.collected(ids))).status,
  ).toBe(200);
});

test('a held phone request answers when a mute arrives, and a held browser when it is collected', async () => {
  const phone = await enrolledPhone();
  const { browserId } = await pairBrowser(phone);
  const { version } = (await call('/texts')).body;
  const held = call(`/texts?after=${version}`);
  const sent = await sealed(browserId);
  await call('/mutes', sent);
  expect((await held).body.mutes).toEqual([sent]);

  const session = (await call(`/session?browserId=${browserId}`)).body;
  const waiting = call(
    `/session?browserId=${browserId}&after=${session.version}`,
  );
  await call('/texts/collected', await phone.collected([sent.id]));
  expect((await waiting).body.mutes).toEqual([]);
});

test('revoking a browser deletes its mutes, and resetting or replacing the phone deletes all', async () => {
  const phone = await enrolledPhone();
  const revoked = await pairBrowser(phone);
  const kept = await pairBrowser(phone);
  await call('/mutes', await sealed(revoked.browserId));
  const sent = await sealed(kept.browserId);
  await call('/mutes', sent);
  await call('/revocations', await phone.revoke(revoked.browserId));
  expect(await waitingMutes()).toEqual([sent]);
  await call('/reset', await phone.reset(), false);
  expect(await waitingMutes()).toEqual([]);

  const next = await enrolledPhone();
  await call('/mutes', await sealed((await pairBrowser(next)).browserId));
  expect(await waitingMutes()).toHaveLength(1);
  const replacement = await softwarePhone(
    { origin, owner },
    () => receiver.store,
  );
  const code = receiver.store.issueEnrollment(next.installation);
  await call('/enroll', await replacement.enroll(code));
  expect(await waitingMutes()).toEqual([]);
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
    // The signed record the owner saw, which only the phone gets to know.
    hash: createHash('sha256').update(published.records[0]!.jws).digest('hex'),
    sentAt: expect.any(Number),
  });
  expect(waiting).not.toHaveProperty('hash');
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

test('a dismissed row stays hidden until the records without it are shown', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, [chat, mail]);
  const tab = dashboard(browser);
  await tab.check();
  const { id, revision } = tab
    .getSnapshot()
    .notifications.records.find((record) => record.id === 'chat')!;
  await tab.dismiss({ id, revision });
  await tab.check();
  const [waiting] = (await call('/texts')).body.dismissals;

  // The phone drops the record and acknowledges between two of the browser's reads.
  await syncs(phone, browser, [mail]);
  await call('/texts/collected', await phone.collected([waiting.id]));
  const shown = shownBy(tab);
  await tab.check();
  expect(tab.getSnapshot().dismissals).toEqual([]);
  expect(new Set(shown.flat())).toEqual(new Set(['mail']));
  tab.close();
});

test('dismissed and muted rows stay hidden while the owner forgets the pairing', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, [...noisy, mail]);
  const tab = dashboard(browser);
  await tab.check();
  const { id, revision } = tab
    .getSnapshot()
    .notifications.records.find((record) => record.id === 'mail')!;
  await tab.dismiss({ id, revision });
  await tab.mute('chat-app');
  const shown = shownBy(tab);
  await tab.forget();
  expect(shown).not.toEqual([]);
  expect(shown.flat()).toEqual([]);
  tab.close();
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

test('a notification that changed under the owner’s click is not dismissed', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, [chat]);
  const tab = dashboard(browser);
  await tab.check();
  const { id, revision } = tab.getSnapshot().notifications.records[0]!;
  await expect(tab.dismiss({ id, revision: revision - 1 })).rejects.toThrow(
    'It has changed or was removed.',
  );
  expect(await waitingDismissals()).toEqual([]);
  tab.close();
});

test('a dismissal whose answer was lost keeps the row hidden once the session lists it', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, [chat]);
  const tab: MirroringLifetime = dashboard(browser, async (path, send) => {
    const answer = await send();
    if (path !== '/dismissals') return answer;
    await tab.check();
    throw new Error('The answer was lost');
  });
  await tab.check();
  const { id, revision } = tab.getSnapshot().notifications.records[0]!;
  await tab.dismiss({ id, revision });
  expect(tab.getSnapshot().dismissals).toEqual([{ record: id, revision }]);
  expect(await waitingDismissals()).toHaveLength(1);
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

test('a dismissal that this browser didn’t seal within the last day hides nothing', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, [chat, mail]);
  const tab = dashboard(browser);
  await tab.check();
  const { revision } = tab.getSnapshot().notifications.records[0]!;
  // Any device with the owner's login can leave these two.
  await call(
    '/dismissals',
    await dismissal(browser.browserId, 'chat', revision),
  );
  await call(
    '/dismissals',
    await dismissal(browser.browserId, 'mail', revision),
  );
  await leaveSealed('dismissals', browser, { record: 'chat', revision });
  await leaveSealed(
    'dismissals',
    browser,
    { record: 'mail', revision },
    25 * hour,
  );
  await tab.check();
  expect(tab.getSnapshot().dismissals).toEqual([]);

  // The browser's own still counts beside them.
  await tab.dismiss({ id: 'mail', revision });
  const reloaded = dashboard(browser);
  const shown: string[] = [];
  reloaded.subscribe(() => {
    const { notifications, dismissals } = reloaded.getSnapshot();
    for (const { id } of notifications.records)
      if (!dismissals.some(({ record }) => record === id)) shown.push(id);
  });
  await reloaded.check();
  expect(new Set(shown)).toEqual(new Set(['chat']));
  for (const { getSnapshot } of [tab, reloaded])
    expect(getSnapshot().dismissals).toEqual([{ record: 'mail', revision }]);
  tab.close();
  reloaded.close();
});

const mail = { ...chat, id: 'mail', appName: 'Mail', appId: 'mail-app' };
const noisy = [
  { ...chat, appId: 'chat-app' },
  { ...chat, id: 'ongoing', appId: 'chat-app', dismissable: false },
];

/** The phone syncs these notifications, and says that it can mute. */
async function syncs(
  phone: SoftwarePhone,
  browser: PairedBrowser,
  notifications: Parameters<SoftwarePhone['publish']>[0],
  details: Record<string, unknown> = { mutes: true },
) {
  const { records, snapshot } = await phone.publish(
    notifications,
    [browser],
    {},
    { [browser.browserId]: textKey },
    details,
  );
  for (const record of records) await call('/records', record);
  expect((await call('/snapshots', snapshot)).status).toBe(200);
}

/** Leaves again what the browser itself sealed at another time. */
async function leaveSealed(
  kind: 'dismissals' | 'mutes',
  browser: PairedBrowser,
  content: { record: string; revision: number } | { appId: string },
  since = -24 * hour,
) {
  const id = randomUUID();
  const sentAt = Date.now() + since;
  const jwe = await ('appId' in content
    ? sealMute(browser, textKey, id, content.appId, sentAt)
    : sealDismissal(
        browser,
        textKey,
        id,
        { ...content, hash: 'f'.repeat(64) },
        sentAt,
      ));
  const { browserId } = browser;
  expect(
    (await call(`/${kind}`, { browserId, id, ...content, jwe })).status,
  ).toBe(200);
}

/** Every set of items the tab lists from now on. */
function shownBy(tab: MirroringLifetime) {
  const shown: string[][] = [];
  tab.subscribe(() => {
    const { notifications, dismissals, mutes } = tab.getSnapshot();
    const { items } = listedItems(notifications, dismissals, mutes);
    shown.push(items.map(({ id }) => id));
  });
  return shown;
}

test('a phone that can mute says so in what only the browser can read', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  const tab = dashboard(browser);
  for (const [details, canMute] of [
    [{}, false],
    [{ mutes: true }, true],
  ] as const) {
    await syncs(phone, browser, noisy, details);
    await tab.check();
    expect(tab.getSnapshot().notifications.canMute ?? false).toBe(canMute);
  }
  await syncs(phone, browser, noisy, { mutes: 'yes' });
  await tab.check();
  expect(tab.getSnapshot().notifications.status).toBe('unavailable');
  tab.close();
});

test('the dashboard seals a mute for the phone and hides the app, also over a reload, until the phone drops it', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, [...noisy, mail]);
  const requests: string[] = [];
  const tab = dashboard(browser, (path, send) => {
    requests.push(path);
    return send();
  });
  await tab.check();
  expect(tab.getSnapshot().mutes).toEqual([]);

  const muting = tab.mute('chat-app');
  // The cards go at once, before the receiver answers.
  expect(tab.getSnapshot().mutes).toEqual(['chat-app']);
  await muting;
  const [waiting] = (await call('/texts')).body.mutes;
  const opened = await compactDecrypt(
    waiting.jwe,
    Buffer.from(textKey, 'base64url'),
  );
  expect(JSON.parse(new TextDecoder().decode(opened.plaintext))).toEqual({
    protocol: 'phone-relay-pairing/1',
    type: 'mute',
    origin,
    owner,
    installation: phone.installation,
    browserId: browser.browserId,
    id: waiting.id,
    appId: 'chat-app',
    sentAt: expect.any(Number),
  });
  // Neither what waits at the receiver, a request to it nor its database names the app.
  const files = await Promise.all(
    (await readdir(directory)).map((file) =>
      readFile(join(directory, file), 'latin1'),
    ),
  );
  expect(files.join('')).toContain(waiting.id);
  const listed = await listedMutes(browser.browserId);
  expect(listed).toHaveLength(1);
  expect(JSON.stringify([waiting, listed, requests, files])).not.toContain(
    'chat-app',
  );
  await tab.check();
  expect(tab.getSnapshot().mutes).toEqual(['chat-app']);

  // Another of its notifications arrives before the phone has the mute.
  await syncs(phone, browser, [
    ...noisy,
    { ...chat, id: 'later', appId: 'chat-app' },
    mail,
  ]);
  const reloaded = dashboard(browser);
  const shown = shownBy(reloaded);
  await reloaded.check();
  expect(reloaded.getSnapshot().notifications.records).toHaveLength(4);
  expect(new Set(shown.flat())).toEqual(new Set(['mail']));

  await syncs(phone, browser, [mail]);
  await call('/texts/collected', await phone.collected([waiting.id]));
  await reloaded.check();
  expect(reloaded.getSnapshot().mutes).toEqual([]);
  expect(new Set(shown.flat())).toEqual(new Set(['mail']));
  tab.close();
  reloaded.close();
});

test('an app the phone still mirrors after acknowledging its mute is listed again', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, noisy);
  let release = () => {};
  let hold: Promise<void> | undefined;
  const tab = dashboard(browser, async (path, send) => {
    const answer = await send();
    if (path.startsWith('/session')) await hold;
    return answer;
  });
  await tab.check();

  // This session was read before the mute, so it can't tell that the phone has it.
  hold = new Promise((resolve) => {
    release = resolve;
  });
  const early = tab.check();
  await new Promise((resolve) => setTimeout(resolve, 100));
  await tab.mute('chat-app');
  const [waiting] = (await call('/texts')).body.mutes;
  await call('/texts/collected', await phone.collected([waiting.id]));
  release();
  await early;
  expect(tab.getSnapshot().mutes).toEqual(['chat-app']);

  hold = undefined;
  await tab.check();
  expect(tab.getSnapshot().mutes).toEqual([]);
  tab.close();
});

test('a mute the phone never got lets the app back after a day', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, noisy);
  const tab = dashboard(browser);
  await tab.check();
  await tab.mute('chat-app');
  await tab.check();
  expect(tab.getSnapshot().mutes).toEqual(['chat-app']);
  ahead = 24 * hour;
  await syncs(phone, browser, noisy);
  await tab.check();
  expect(tab.getSnapshot().mutes).toEqual([]);
  tab.close();
});

test('a dismissal left again as a mute hides nothing, also of an app without an identity', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, [chat]);
  const id = randomUUID();
  const content = { record: 'chat', revision: 1, hash: 'f'.repeat(64) };
  const jwe = await sealDismissal(browser, textKey, id, content, Date.now());
  const { browserId } = browser;
  expect((await call('/mutes', { browserId, id, jwe })).status).toBe(200);
  const tab = dashboard(browser);
  await tab.check();
  expect(tab.getSnapshot().mutes).toEqual([]);
  tab.close();
});

test('a mute sealed more than a day ago hides nothing when the receiver lists it again', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, noisy);
  await leaveSealed('mutes', browser, { appId: 'chat-app' });
  const tab = dashboard(browser);
  const shown = shownBy(tab);
  await tab.check();
  expect(tab.getSnapshot().mutes).toEqual([]);
  expect(shown.at(-1)).toHaveLength(2);
  tab.close();
});

test('a mute whose answer was lost stays hidden once the session lists it', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, noisy);
  const tab: MirroringLifetime = dashboard(browser, async (path, send) => {
    const answer = await send();
    if (path !== '/mutes') return answer;
    await tab.check();
    throw new Error('The answer was lost');
  });
  await tab.check();
  await tab.mute('chat-app');
  expect(tab.getSnapshot().mutes).toEqual(['chat-app']);
  expect(await waitingMutes()).toHaveLength(1);
  tab.close();
});

test('a refused mute brings the app back and gives the receiver’s reason', async () => {
  const phone = await enrolledPhone();
  const browser = await pairBrowser(phone);
  await syncs(phone, browser, noisy);
  for (let index = 0; index < 200; index++)
    await call('/mutes', await sealed(browser.browserId));
  const tab = dashboard(browser);
  await tab.check();
  // None of those can be opened, so they hide nothing.
  expect(tab.getSnapshot().mutes).toEqual([]);
  await expect(tab.mute('chat-app')).rejects.toThrow(
    '200 mutes already wait for the phone.',
  );
  expect(tab.getSnapshot().mutes).toEqual([]);
  tab.close();
});
