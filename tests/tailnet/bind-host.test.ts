import { spawn, type ChildProcess } from 'node:child_process';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { request } from 'node:http';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { afterEach, expect, test } from 'vitest';

// Exercises the built receiver entry point (`npm run test:pairing` builds it first).
const entry = resolve('src/tailnet/lib/server.js');
const cleanups: (() => Promise<void>)[] = [];

afterEach(async () => {
  for (const cleanup of cleanups.splice(0).reverse()) await cleanup();
});

async function freePort() {
  const probe = createServer();
  await new Promise<void>((done) => probe.listen(0, '127.0.0.1', done));
  const { port } = probe.address() as { port: number };
  await new Promise((done) => probe.close(done));
  return port;
}

function reach(host: string, port: number) {
  return new Promise<'answered' | 'refused'>((done, fail) => {
    request({ host, port, path: '/', timeout: 2_000 }, (response) => {
      response.resume();
      done('answered');
    })
      .on('error', (error: NodeJS.ErrnoException) =>
        error.code === 'ECONNREFUSED' ? done('refused') : fail(error),
      )
      .end();
  });
}

async function startReceiver(bindHost: string | undefined) {
  const directory = await mkdtemp(join(tmpdir(), 'phone-relay-bind-'));
  const port = await freePort();
  const config = join(directory, 'config.json');
  await writeFile(
    config,
    JSON.stringify({
      origin: 'https://receiver.example.ts.net',
      ownerId: 'test-owner',
      ownerLogin: 'owner@example.com',
      databaseFile: join(directory, 'state', 'receiver.sqlite'),
      port,
    }),
    { mode: 0o600 },
  );
  const env: NodeJS.ProcessEnv = { ...process.env, MIRROR_CONFIG: config };
  delete env.MIRROR_BIND_HOST;
  if (bindHost !== undefined) env.MIRROR_BIND_HOST = bindHost;
  const child: ChildProcess = spawn(process.execPath, [entry], {
    env,
    stdio: 'ignore',
  });
  cleanups.push(async () => {
    if (child.exitCode === null) {
      const exited = new Promise((done) => child.once('exit', done));
      child.kill('SIGTERM');
      await exited;
    }
    await rm(directory, { recursive: true, force: true });
  });
  return { child, port };
}

async function waitForListener(
  host: string,
  port: number,
  child: ChildProcess,
) {
  const deadline = Date.now() + 10_000;
  while (Date.now() < deadline) {
    expect(child.exitCode, 'receiver exited before listening').toBeNull();
    if ((await reach(host, port)) === 'answered') return;
    await new Promise((done) => setTimeout(done, 100));
  }
  throw new Error(`Receiver did not listen on ${host}:${port}`);
}

test('receiver binds only IPv4 loopback when no bind host is set', async () => {
  const { child, port } = await startReceiver(undefined);
  await waitForListener('127.0.0.1', port, child);
  expect(await reach('127.0.0.2', port)).toBe('refused');
});

test('receiver treats an empty bind host as unset', async () => {
  const { child, port } = await startReceiver('');
  await waitForListener('127.0.0.1', port, child);
  expect(await reach('127.0.0.2', port)).toBe('refused');
});

test('receiver binds the configured bind host instead of the default', async () => {
  const { child, port } = await startReceiver('127.0.0.2');
  await waitForListener('127.0.0.2', port, child);
  expect(await reach('127.0.0.1', port)).toBe('refused');
});
