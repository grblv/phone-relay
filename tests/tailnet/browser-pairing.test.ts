import { afterEach, expect, test } from 'vitest';
import { chromium, firefox, type BrowserContext } from 'playwright';
import { createServer, type ViteDevServer } from 'vite';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import {
  protocol,
  type BrowserCode,
  type PairingResult,
} from '../../src/tailnet/contracts.js';
import { softwarePhone } from './softwarePhone.js';

type BrowserModules = {
  crypto: typeof import('../../src/web/mirroringPairing.js');
  BrowserPairingVault: typeof import('../../src/web/mirroringPairingVault.js').BrowserPairingVault;
};

let context: BrowserContext | undefined;
let vite: ViteDevServer | undefined;
let directory: string | undefined;
afterEach(async () => {
  await context?.close();
  context = undefined;
  await vite?.close();
  vite = undefined;
  if (directory) await rm(directory, { recursive: true, force: true });
  directory = undefined;
});

async function vaultBrowser() {
  vite = await createServer({
    configFile: false,
    root: process.cwd(),
    logLevel: 'silent',
    plugins: [
      {
        name: 'guarded-storage-fixture',
        configureServer(server) {
          server.middlewares.use(
            '/guarded-pairing-fixture',
            (_request, response) => {
              response.setHeader('Content-Type', 'text/html');
              response.end(
                '<!doctype html><title>Guarded pairing storage fixture</title>',
              );
            },
          );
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
  directory = await mkdtemp(join(tmpdir(), 'guarded-pairing-'));
  const engine = process.env.PAIRING_BROWSER === 'firefox' ? firefox : chromium;
  context = await engine.launchPersistentContext(directory, { headless: true });
  const page = await context.newPage();
  await page.goto(`${origin}/guarded-pairing-fixture`);
  const modules = await page.evaluateHandle<BrowserModules>(
    "Promise.all([import('/src/web/mirroringPairing.ts'), import('/src/web/mirroringPairingVault.ts')]).then(([crypto, vault]) => ({ crypto, BrowserPairingVault: vault.BrowserPairingVault }))",
  );
  return { page, modules };
}

test('unavailable messaging still permits destruction and post-commit notification failure is not deletion failure', async () => {
  const { page, modules } = await vaultBrowser();
  const result = await page.evaluate(async (modules) => {
    const { BrowserPairingVault } = modules;
    const original = new BrowserPairingVault();
    const pending = await modules.crypto.newBrowserIdentity(
      'owner',
      location.origin,
    );
    await original.save('owner', 0, pending);
    const NativeChannel = BroadcastChannel;
    Reflect.set(
      globalThis,
      'BroadcastChannel',
      class {
        constructor() {
          throw new Error('Synthetic missing messaging');
        }
      },
    );
    const unavailable = new BrowserPairingVault();
    let loadRejected = false;
    try {
      await unavailable.load('owner');
    } catch {
      loadRejected = true;
    }
    const first = await unavailable.forget('owner', 0);
    await unavailable.close();
    Reflect.set(globalThis, 'BroadcastChannel', NativeChannel);
    const working = new BrowserPairingVault();
    const fresh = await modules.crypto.newBrowserIdentity(
      'owner',
      location.origin,
    );
    await working.save('owner', 1, fresh);
    const post = NativeChannel.prototype.postMessage;
    NativeChannel.prototype.postMessage = () => {
      throw new Error('Synthetic post-commit failure');
    };
    let second;
    try {
      second = await working.forget('owner', 1);
    } finally {
      NativeChannel.prototype.postMessage = post;
    }
    const restored = new BrowserPairingVault();
    const row = await restored.load('owner');
    await Promise.all([original.close(), working.close(), restored.close()]);
    return {
      loadRejected,
      first,
      second,
      generation: row.generation,
      profile: row.profile,
    };
  }, modules);
  expect(result).toEqual({
    loadRejected: true,
    first: { deleted: true, notified: false },
    second: { deleted: true, notified: false },
    generation: 2,
    profile: null,
  });
});

test('concurrent completion and replay writes preserve the newer head without no-op notification storms', async () => {
  const { page, modules } = await vaultBrowser();
  const result = await page.evaluate(async (modules) => {
    const left = new modules.BrowserPairingVault();
    const right = new modules.BrowserPairingVault();
    const identity = await modules.crypto.newBrowserIdentity(
      'owner',
      location.origin,
    );
    const paired = {
      owner: identity.owner,
      origin: identity.origin,
      browserId: identity.browserId,
      privateKey: identity.privateKey,
      publicKey: identity.publicKey,
      installation: 'phone',
      phoneKey: { ...identity.publicKey, kid: 'phone' },
      approvalEpoch: 1,
    };
    await left.save('owner', 0, paired);
    const replay = { revision: 5, hash: '5'.repeat(64), acceptedAt: 500 };
    const outcomes = await Promise.all([
      left.save('owner', 0, { ...paired, notificationReplay: replay }),
      right.save('owner', 0, paired),
    ]);
    const before = (await left.load('owner')).profile;
    let posts = 0;
    const post = BroadcastChannel.prototype.postMessage;
    BroadcastChannel.prototype.postMessage = function (message) {
      posts++;
      return post.call(this, message);
    };
    try {
      for (let index = 0; index < 10; index++)
        await right.save('owner', 0, { ...paired, notificationReplay: replay });
    } finally {
      BroadcastChannel.prototype.postMessage = post;
    }
    await Promise.all([left.close(), right.close()]);
    return {
      outcomes,
      replay: before && 'phoneKey' in before ? before.notificationReplay : null,
      posts,
    };
  }, modules);
  expect(result).toEqual({
    outcomes: [true, true],
    replay: { revision: 5, hash: '5'.repeat(64), acceptedAt: 500 },
    posts: 0,
  });
});

test('corrupt profiles are not replaced silently and failed IndexedDB deletion leaves the lifetime blocked', async () => {
  const { page, modules } = await vaultBrowser();
  const owners = await page.evaluateHandle<
    typeof import('../../src/web/mirroringLifetime.js')
  >("import('/src/web/mirroringLifetime.ts')");
  const result = await page.evaluate(
    async ({ modules, owners }) => {
      const vault = new modules.BrowserPairingVault();
      const profile = await modules.crypto.newBrowserIdentity(
        'owner',
        location.origin,
      );
      await vault.save('owner', 0, profile);
      const database = await new Promise<IDBDatabase>((resolve) => {
        const request = indexedDB.open('phone-relay-pairing', 2);
        request.onsuccess = () => resolve(request.result);
      });
      await new Promise<void>((resolve) => {
        const tx = database.transaction('profiles', 'readwrite');
        tx.objectStore('profiles').put(
          { generation: 0, profile: { ...profile, owner: 'other' } },
          'owner',
        );
        tx.oncomplete = () => resolve();
      });
      const owner = new owners.MirroringLifetime(
        'owner',
        location.origin,
        () => vault,
        async () => {
          throw new Error('Corrupt storage must not reach the network');
        },
        () => true,
      );
      await owner.check();
      const corruptView = owner.getSnapshot().pairing.status;
      const transaction = IDBDatabase.prototype.transaction;
      IDBDatabase.prototype.transaction = function (...args) {
        if (args[1] === 'readwrite')
          throw new DOMException('Synthetic denial', 'SecurityError');
        return transaction.apply(this, args);
      };
      let failed;
      try {
        failed = await owner.forget();
      } finally {
        IDBDatabase.prototype.transaction = transaction;
      }
      const untouched = await vault.load('owner', true);
      const blockedView = owner.getSnapshot().pairing.status;
      const deleted = await owner.forget();
      const final = await vault.load('owner', true);
      owner.close();
      database.close();
      await vault.close();
      return {
        corruptView,
        failed,
        untouched: untouched.profile?.owner,
        blockedView,
        deleted,
        final,
      };
    },
    { modules, owners },
  );
  expect(result).toMatchObject({
    corruptView: 'unavailable',
    failed: { deleted: false, notified: false },
    untouched: 'other',
    blockedView: 'unavailable',
    deleted: { deleted: true, notified: true },
    final: { generation: 1, profile: null },
  });
});

test('a future database upgrade invalidates a live owner instead of leaving its connection active', async () => {
  const { page, modules } = await vaultBrowser();
  const owners = await page.evaluateHandle<
    typeof import('../../src/web/mirroringLifetime.js')
  >("import('/src/web/mirroringLifetime.ts')");
  const result = await page.evaluate(
    async ({ modules, owners }) => {
      const vault = new modules.BrowserPairingVault();
      let requests = 0;
      const owner = new owners.MirroringLifetime(
        'owner',
        location.origin,
        () => vault,
        async <T>() => {
          requests++;
          return {
            protocol: 'phone-relay-pairing/1',
            owner: 'owner',
            origin: location.origin,
            phone: null,
            recipients: [],
            captureAvailable: true,
          } as T;
        },
        () => true,
      );
      await owner.check();
      const before = requests;
      await new Promise<void>((resolve, reject) => {
        const request = indexedDB.open('phone-relay-pairing', 3);
        request.onsuccess = () => {
          request.result.close();
          resolve();
        };
        request.onerror = () => reject(request.error);
      });
      await owner.check();
      const snapshot = owner.getSnapshot();
      owner.close();
      await vault.close();
      return {
        before,
        after: requests,
        pairing: snapshot.pairing.status,
        records: snapshot.notifications.records,
      };
    },
    { modules, owners },
  );
  expect(result.before).toBeGreaterThan(0);
  expect(result.after).toBe(result.before);
  expect(result.pairing).toBe('unavailable');
  expect(result.records).toEqual([]);
});

test('site-data loss retires old connections and unsupported crypto never regenerates or exports pairing keys', async () => {
  const { page, modules } = await vaultBrowser();
  const owners = await page.evaluateHandle<
    typeof import('../../src/web/mirroringLifetime.js')
  >("import('/src/web/mirroringLifetime.ts')");
  const result = await page.evaluate(
    async ({ modules, owners }) => {
      const vault = new modules.BrowserPairingVault();
      const identity = await modules.crypto.newBrowserIdentity(
        'owner',
        location.origin,
      );
      await vault.save('owner', 0, identity);
      const request = async <T>() =>
        ({
          protocol: 'phone-relay-pairing/1',
          owner: 'owner',
          origin: location.origin,
          captureAvailable: true,
          recipients: [],
          phone: {
            installation: 'phone',
            publicKey: { ...identity.publicKey, kid: 'phone' },
            epoch: 0,
            sequence: 0,
          },
        }) as T;
      const old = new owners.MirroringLifetime(
        'owner',
        location.origin,
        () => vault,
        request,
        () => true,
      );
      // Only load local state; the retained draft would otherwise need a request response fixture.
      await old.check();
      await new Promise<void>((resolve, reject) => {
        const deletion = indexedDB.deleteDatabase('phone-relay-pairing');
        deletion.onsuccess = () => resolve();
        deletion.onerror = () => reject(deletion.error);
      });
      let oldWriteRejected = false;
      try {
        await vault.save('owner', 0, identity);
      } catch {
        oldWriteRejected = true;
      }
      const fresh = new modules.BrowserPairingVault();
      const replacement = new owners.MirroringLifetime(
        'owner',
        location.origin,
        () => fresh,
        request,
        () => true,
      );
      await replacement.check();
      const missing = await fresh.load('owner');
      const descriptor = Object.getOwnPropertyDescriptor(crypto, 'subtle');
      Object.defineProperty(crypto, 'subtle', {
        configurable: true,
        value: undefined,
      });
      try {
        await replacement.check(true);
      } finally {
        if (descriptor) Object.defineProperty(crypto, 'subtle', descriptor);
        else Reflect.deleteProperty(crypto, 'subtle');
      }
      const final = await fresh.load('owner');
      const status = replacement.getSnapshot().pairing.status;
      old.close();
      replacement.close();
      await Promise.all([vault.close(), fresh.close()]);
      return {
        oldWriteRejected,
        missing: missing.profile,
        final: final.profile,
        status,
        extractable: identity.privateKey.extractable,
      };
    },
    { modules, owners },
  );
  expect(result).toEqual({
    oldWriteRejected: true,
    missing: null,
    final: null,
    status: 'unavailable',
    extractable: false,
  });
});

test('guarded upgrade waits for old writers, preserves legacy keys and rejects version-one reopen', async () => {
  const { page, modules } = await vaultBrowser();
  const legacy = await page.evaluateHandle(async (modules) => {
    const pending = await modules.crypto.newBrowserIdentity(
      'owner',
      location.origin,
    );
    const database = await new Promise<IDBDatabase>((resolve, reject) => {
      const request = indexedDB.open('phone-relay-pairing', 1);
      request.onupgradeneeded = () =>
        request.result.createObjectStore('profiles');
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    });
    await new Promise<void>((resolve, reject) => {
      const transaction = database.transaction('profiles', 'readwrite');
      transaction
        .objectStore('profiles')
        .put({ generation: 4, profile: pending }, 'owner');
      transaction.oncomplete = () => resolve();
      transaction.onerror = () => reject(transaction.error);
    });
    return database;
  }, modules);
  const blocked = await page.evaluate(async (modules) => {
    const vault = new modules.BrowserPairingVault();
    try {
      await vault.load('owner');
      return '';
    } catch (error) {
      return String(error);
    } finally {
      await vault.close().catch(() => {});
    }
  }, modules);
  expect(blocked).toContain('Close other Phone Relay tabs');
  await legacy.evaluate((database) => database.close());
  const preserved = await page.evaluate(async (modules) => {
    const vault = new modules.BrowserPairingVault();
    try {
      const row = await vault.load('owner');
      const versionOne = await new Promise<string>((resolve) => {
        const request = indexedDB.open('phone-relay-pairing', 1);
        request.onerror = () => resolve(request.error?.name ?? '');
        request.onsuccess = () => {
          request.result.close();
          resolve('opened');
        };
      });
      let exportRejected = false;
      try {
        await crypto.subtle.exportKey('jwk', row.profile!.privateKey);
      } catch {
        exportRejected = true;
      }
      return {
        generation: row.generation,
        hasPending: !!row.profile && 'secret' in row.profile,
        extractable: row.profile?.privateKey.extractable,
        versionOne,
        exportRejected,
      };
    } finally {
      await vault.close();
    }
  }, modules);
  expect(preserved).toEqual({
    generation: 4,
    hasPending: true,
    extractable: false,
    versionOne: 'VersionError',
    exportRejected: true,
  });
});

test('atomic profile updates cannot regress replay or downgrade a paired profile', async () => {
  const { page, modules } = await vaultBrowser();
  const result = await page.evaluate(async (modules) => {
    const { BrowserPairingVault } = modules;
    const { newBrowserIdentity } = modules.crypto;
    const vault = new BrowserPairingVault();
    try {
      const pending = await newBrowserIdentity('owner', location.origin);
      const paired = {
        owner: pending.owner,
        origin: pending.origin,
        browserId: pending.browserId,
        privateKey: pending.privateKey,
        publicKey: pending.publicKey,
        installation: 'phone',
        phoneKey: { ...pending.publicKey, kid: 'phone' },
        approvalEpoch: 1,
      };
      const row = await vault.load('owner');
      await vault.save('owner', row.generation, paired);
      const replay = { revision: 3, hash: '3'.repeat(64), acceptedAt: 300 };
      await vault.save('owner', row.generation, {
        ...paired,
        notificationReplay: replay,
      });
      await vault.save('owner', row.generation, paired);
      const preserved = (await vault.load('owner')).profile;
      const rollback = await vault.save('owner', row.generation, {
        ...paired,
        notificationReplay: {
          revision: 2,
          hash: '2'.repeat(64),
          acceptedAt: 200,
        },
      });
      const conflict = await vault.save('owner', row.generation, {
        ...paired,
        notificationReplay: { ...replay, hash: '4'.repeat(64) },
      });
      const exact = await vault.save('owner', row.generation, {
        ...paired,
        notificationReplay: replay,
      });
      const afterClockStep = {
        revision: 4,
        hash: '4'.repeat(64),
        acceptedAt: 250,
      };
      await vault.save('owner', row.generation, {
        ...paired,
        notificationReplay: afterClockStep,
      });
      const advanced = (await vault.load('owner')).profile;
      const downgrade = await vault.save('owner', row.generation, pending);
      await vault.forget('owner', row.generation);
      const fresh = await newBrowserIdentity('owner', location.origin);
      const next = await vault.load('owner');
      await vault.save('owner', next.generation, fresh);
      const staleForget = await vault.forget('owner', row.generation);
      const replacement = (await vault.load('owner')).profile;
      return {
        preserved:
          preserved && 'notificationReplay' in preserved
            ? preserved.notificationReplay
            : null,
        rollback,
        conflict,
        exact,
        advanced:
          advanced && 'phoneKey' in advanced && advanced.notificationReplay,
        downgrade,
        staleDeleted: staleForget.deleted,
        replacementRetained: replacement?.browserId === fresh.browserId,
      };
    } finally {
      await vault.close();
    }
  }, modules);
  expect(result).toEqual({
    preserved: { revision: 3, hash: '3'.repeat(64), acceptedAt: 300 },
    rollback: false,
    conflict: false,
    exact: true,
    advanced: { revision: 4, hash: '4'.repeat(64), acceptedAt: 250 },
    downgrade: false,
    staleDeleted: false,
    replacementRetained: true,
  });
});

test('real browser persists pending and paired non-extractable keys across restart and fences cross-tab forget', async () => {
  const engine = process.env.PAIRING_BROWSER === 'firefox' ? firefox : chromium;
  vite = await createServer({
    configFile: false,
    root: process.cwd(),
    logLevel: 'silent',
    plugins: [
      {
        name: 'pairing-crypto-fixture',
        configureServer(server) {
          server.middlewares.use('/pairing-fixture', (_request, response) => {
            response.setHeader('Content-Type', 'text/html');
            response.end(
              '<!DOCTYPE html><title>Pairing cryptography fixture</title>',
            );
          });
        },
      },
    ],
    server: { host: '127.0.0.1', port: 0 },
  });
  await vite.listen();
  const address = vite.httpServer!.address();
  if (!address || typeof address === 'string')
    throw new Error('Browser fixture did not listen');
  const origin = `http://127.0.0.1:${address.port}`;
  directory = await mkdtemp(join(tmpdir(), 'pairing-browser-'));
  context = await engine.launchPersistentContext(directory, {
    headless: true,
  });
  let page = await context.newPage();
  expect((await page.goto(`${origin}/pairing-fixture`))!.status()).toBe(200);
  expect(await page.title()).toBe('Pairing cryptography fixture');
  const loadModules =
    "Promise.all([import('/src/web/mirroringPairing.ts'), import('/src/web/mirroringPairingVault.ts')]).then(([crypto, vault]) => ({ crypto, BrowserPairingVault: vault.BrowserPairingVault }))";
  let modules = await page.evaluateHandle<BrowserModules>(loadModules);
  const phone = await softwarePhone({ origin, owner: 'browser-test-owner' });
  const code = (await page.evaluate(
    async ({ origin, protocol, modules, installation }) => {
      const cryptoModule = modules.crypto;
      const { BrowserPairingVault } = modules;
      const browser = await cryptoModule.newBrowserIdentity(
        'browser-test-owner',
        origin,
      );
      const now = Date.now();
      const response = {
        protocol,
        origin,
        owner: browser.owner,
        installation,
        requestId: 'test-request',
        browserId: browser.browserId,
        publicKey: browser.publicKey,
        commitment: browser.commitment,
        confirmationCommitment: browser.confirmationCommitment,
        expiresAt: now + 300_000,
        status: 'pending' as const,
        approvalJws: null,
        serverNow: now,
      };
      const { profile, code } = cryptoModule.browserPairingCode(
        browser,
        response,
      );
      const vault = new BrowserPairingVault();
      const row = await vault.load(browser.owner);
      if (!(await vault.save(browser.owner, row.generation, profile)))
        throw new Error('Could not persist pending keys');
      await vault.close();
      return code;
    },
    { origin, protocol, modules, installation: phone.installation },
  )) as BrowserCode;
  // The QR suggests this browser's own name; the phone's proof returns the one the owner confirmed.
  expect(code.description).toMatch(/^(Chrome|Chromium|Firefox) on Linux$/);
  const approval = (await phone.approve(code, {}, { name: 'Laptop Chromium' }))
    .jws;
  const {
    secret: _secret,
    type: _type,
    description: _description,
    ...request
  } = code;
  void _secret;
  void _type;
  void _description;
  const result: PairingResult = {
    ...request,
    status: 'paired',
    approvalJws: approval,
    serverNow: Date.now(),
  };
  await context.close();
  context = undefined;
  context = await engine.launchPersistentContext(directory, {
    headless: true,
  });
  page = await context.newPage();
  await page.goto(`${origin}/pairing-fixture`);
  modules = await page.evaluateHandle<BrowserModules>(loadModules);
  const accepted = await page.evaluate(
    async ({ result, modules }) => {
      const { acceptPhoneApproval } = modules.crypto;
      const { BrowserPairingVault } = modules;
      const vault = new BrowserPairingVault();
      const row = await vault.load(result.owner);
      if (!row.profile || !('request' in row.profile))
        throw new Error('Pending browser key did not survive restart');
      const paired = await acceptPhoneApproval(row.profile, result);
      await vault.save(result.owner, row.generation, paired);
      let exportRejected = false;
      try {
        await crypto.subtle.exportKey('jwk', paired.privateKey);
      } catch {
        exportRejected = true;
      }
      const stored = (await vault.load(result.owner)).profile;
      await vault.close();
      return {
        extractable: paired.privateKey.extractable,
        exportRejected,
        hasSecret: stored !== null && 'secret' in stored,
        phoneKey: paired.phoneKey,
        name: stored !== null && 'name' in stored ? stored.name : undefined,
      };
    },
    { result, modules },
  );
  expect(accepted).toEqual({
    extractable: false,
    exportRejected: true,
    hasSecret: false,
    phoneKey: phone.key,
    name: 'Laptop Chromium',
  });
  await context.close();
  context = undefined;
  context = await engine.launchPersistentContext(directory, {
    headless: true,
  });
  page = await context.newPage();
  await page.goto(`${origin}/pairing-fixture`);
  modules = await page.evaluateHandle<BrowserModules>(loadModules);
  const restored = await page.evaluate(
    async ({ owner, modules }) => {
      const vault = new modules.BrowserPairingVault();
      try {
        const profile = (await vault.load(owner)).profile;
        return {
          paired: profile !== null && 'phoneKey' in profile,
          extractable: profile?.privateKey.extractable,
          hasSecret: profile !== null && 'secret' in profile,
          otherOwnerHasProfile:
            (await vault.load('another-owner')).profile !== null,
        };
      } finally {
        await vault.close();
      }
    },
    { owner: code.owner, modules },
  );
  expect(restored).toEqual({
    paired: true,
    extractable: false,
    hasSecret: false,
    otherOwnerHasProfile: false,
  });
  const other = await context.newPage();
  await other.goto(`${origin}/pairing-fixture`);
  // Begin a delayed old-session write in one tab, forget in another, then release.
  const delayed = await page.evaluateHandle(
    async ({ owner, modules }) => {
      const { BrowserPairingVault } = modules;
      const vault = new BrowserPairingVault();
      const previous = await vault.load(owner);
      const fixture = { vault, previous, forgotten: false };
      vault.onChange((change) => {
        if (change.type !== 'forgotten' || change.owner !== owner) return;
        fixture.forgotten = true;
      });
      return fixture;
    },
    { owner: code.owner, modules },
  );
  const otherModules = await other.evaluateHandle<BrowserModules>(loadModules);
  await other.evaluate(
    async ({ owner, modules }) => {
      const { BrowserPairingVault } = modules;
      const vault = new BrowserPairingVault();
      await vault.forget(owner, (await vault.load(owner)).generation);
      await vault.close();
    },
    { owner: code.owner, modules: otherModules },
  );
  await page.waitForFunction((fixture) => fixture.forgotten, delayed);
  const forgotten = await delayed.evaluate(async ({ vault, previous }) => {
    if (!previous.profile)
      throw new Error('Expected existing pairing before forget');
    const owner = previous.profile.owner;
    const staleSave = await vault.save(
      owner,
      previous.generation,
      previous.profile,
    );
    const current = await vault.load(owner);
    await vault.close();
    return {
      staleSave,
      hasProfile: current.profile !== null,
      generation: current.generation,
    };
  });
  expect(forgotten).toEqual({
    staleSave: false,
    hasProfile: false,
    generation: 1,
  });
});
