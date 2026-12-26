import { execFileSync, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  copyFile,
  lstat,
  mkdir,
  mkdtemp,
  readdir,
  readFile,
  rm,
  stat,
  symlink,
  writeFile,
} from 'node:fs/promises';
import { request } from 'node:http';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { afterAll, beforeAll, expect, test } from 'vitest';

// Builds the app package the way the workstation does, builds the runtime image
// from it the way the receiver host does, and runs it the way the deployment
// does: read-only root, no capabilities, private mounts and a loopback-only
// published port.
const host = 'receiver.example.ts.net';
// A commit no real deploy has, so its release and image tag stay apart.
const commit = 'f'.repeat(40);
const tag = commit.slice(0, 7);
const container = `phone-relay-receiver-test-${process.pid}`;
const engine = chooseEngine();
// Podman runs the host's own build (remote.sh); Docker builds the same Containerfile.
const image =
  engine === 'podman'
    ? `localhost/phone-relay-receiver:${tag}`
    : 'phone-relay-receiver:test';
const uid = process.getuid!();
const gid = process.getgid!();
// Rootless Podman maps the invoking user; Docker runs as that user explicitly.
const identity =
  engine === 'podman' ? ['--userns=keep-id'] : ['--user', `${uid}:${gid}`];
let directory = '';
let archive = '';
let release = '';
let hostBuild = '';
let packageDirectory = '';
let manifest: Manifest;
let configDirectory = '';
let dataDirectory = '';
let port = 0;

function chooseEngine() {
  if (process.env.CONTAINER_ENGINE) return process.env.CONTAINER_ENGINE;
  const podman = spawnSync('podman', ['--version'], { stdio: 'ignore' });
  return podman.status === 0 ? 'podman' : 'docker';
}

function run(args: string[], options: { allowFailure?: boolean } = {}) {
  const result = spawnSync(engine, args, { encoding: 'utf8' });
  if (result.status !== 0 && !options.allowFailure)
    throw new Error(`${engine} ${args[0]} failed:\n${result.stderr}`);
  return result;
}

async function freePort() {
  const probe = createServer();
  await new Promise<void>((done) => probe.listen(0, '127.0.0.1', done));
  const { port } = probe.address() as { port: number };
  await new Promise((done) => probe.close(done));
  return port;
}

/** Runs the receiver host's half of scripts/receiver against a temporary data directory. */
function onHost(args: string[]) {
  return spawnSync('bash', ['src/tailnet/deploy/remote.sh', ...args], {
    encoding: 'utf8',
    env: {
      ...process.env,
      RECEIVER_DATA_DIR: join(directory, 'host'),
      RECEIVER_ORIGIN: `https://${host}`,
      RECEIVER_PORT: '3000',
      RECEIVER_SMOKE_PORT: '3100',
      RECEIVER_UNIT: 'phone-relay-image-test',
    },
  });
}

/** Sends a package to the host's release directory and builds it there. */
async function hostBuildFrom(file: string) {
  const received = onHost(['receive', tag]);
  expect(received.status).toBe(0);
  release = received.stdout.trim();
  await copyFile(file, join(release, `phone-relay-receiver-${tag}.tar.gz`));
  const sha = createHash('sha256')
    .update(await readFile(file))
    .digest('hex');
  return onHost(['build', tag, sha]);
}

type Manifest = {
  commit: string;
  epoch: string;
  base: string;
  files: Map<string, string>;
};

function parseManifest(text: string): Manifest {
  const fields = new Map<string, string>();
  const files = new Map<string, string>();
  for (const line of text.trimEnd().split('\n')) {
    const file = /^file ([0-9a-f]{64}) {2}(\S+)$/.exec(line);
    if (file) files.set(file[2]!, file[1]!);
    else {
      const [key, value] = line.split(' ');
      fields.set(key!, value!);
    }
  }
  return {
    commit: fields.get('commit')!,
    epoch: fields.get('epoch')!,
    base: fields.get('base')!,
    files,
  };
}

/** Every entry under a directory, as relative paths; directories end in `/`. */
async function entries(root: string, prefix = ''): Promise<string[]> {
  const found: string[] = [];
  for (const entry of await readdir(join(root, prefix), {
    withFileTypes: true,
  })) {
    const path = prefix + entry.name;
    if (entry.isDirectory())
      found.push(path + '/', ...(await entries(root, path + '/')));
    else found.push(path);
  }
  return found.sort();
}

type Reply = {
  status: number;
  headers: Record<string, string | string[] | undefined>;
  body: string;
};

function get(
  path: string,
  options: { host?: string; address?: string; login?: string } = {},
) {
  return new Promise<Reply>((done, fail) => {
    request(
      {
        host: options.address ?? '127.0.0.1',
        port,
        path,
        headers: {
          Host: options.host ?? host,
          ...(options.login ? { 'Tailscale-User-Login': options.login } : {}),
        },
        timeout: 5_000,
      },
      (response) => {
        let body = '';
        response.setEncoding('utf8');
        response.on('data', (chunk: string) => (body += chunk));
        response.on('end', () =>
          done({
            status: response.statusCode!,
            headers: response.headers,
            body,
          }),
        );
      },
    )
      .on('error', fail)
      .end();
  });
}

async function waitForReceiver() {
  const deadline = Date.now() + 30_000;
  while (Date.now() < deadline) {
    try {
      return await get('/');
    } catch {
      await new Promise((done) => setTimeout(done, 250));
    }
  }
  const logs = run(['logs', container], { allowFailure: true });
  throw new Error(`Receiver did not answer:\n${logs.stdout}${logs.stderr}`);
}

beforeAll(async () => {
  directory = await mkdtemp(join(tmpdir(), 'phone-relay-image-'));
  archive = join(directory, 'package.tar.gz');
  execFileSync(
    'src/tailnet/deploy/package.sh',
    ['.', archive, commit, '1700000000'],
    {
      stdio: ['ignore', 'ignore', 'inherit'],
      env: { ...process.env, CONTAINER_ENGINE: engine },
    },
  );
  packageDirectory = join(directory, 'package');
  await mkdir(packageDirectory, { mode: 0o700 });
  execFileSync('tar', ['-xzf', archive, '-C', packageDirectory]);
  manifest = parseManifest(
    await readFile(join(packageDirectory, 'manifest'), 'utf8'),
  );
  if (engine === 'podman') {
    const built = await hostBuildFrom(archive);
    if (built.status !== 0)
      throw new Error(`Host build failed:\n${built.stderr}`);
    hostBuild = built.stdout;
  } else
    execFileSync(
      engine,
      [
        'build',
        '--build-arg',
        `BASE_IMAGE=${manifest.base}`,
        '--file',
        join(packageDirectory, 'Containerfile'),
        '--tag',
        image,
        packageDirectory,
      ],
      { stdio: ['ignore', 'ignore', 'inherit'] },
    );
  configDirectory = join(directory, 'config');
  dataDirectory = join(directory, 'data');
  await mkdir(configDirectory, { mode: 0o700 });
  await mkdir(dataDirectory, { mode: 0o700 });
  await writeFile(
    join(configDirectory, 'config.json'),
    JSON.stringify({
      origin: `https://${host}`,
      ownerId: 'test-owner',
      ownerLogin: 'owner@example.com',
      databaseFile: '/data/receiver.sqlite',
      webDirectory: '/app/web',
      port: 3000,
    }),
    { mode: 0o600 },
  );
  port = await freePort();
  run([
    'run',
    '--detach',
    '--name',
    container,
    '--read-only',
    '--tmpfs',
    '/tmp',
    '--cap-drop=all',
    '--security-opt',
    'no-new-privileges',
    ...identity,
    '--volume',
    `${join(configDirectory, 'config.json')}:/config/config.json:ro,Z`,
    '--volume',
    `${dataDirectory}:/data:Z`,
    '--publish',
    `127.0.0.1:${port}:3000`,
    image,
  ]);
  await waitForReceiver();
}, 900_000);

afterAll(async () => {
  run(['rm', '--force', container], { allowFailure: true });
  if (engine === 'podman')
    run(['rmi', '--force', image], { allowFailure: true });
  if (directory) await rm(directory, { recursive: true, force: true });
});

test('the app package holds only the receiver, provisioning, dashboard and runtime Containerfile, each hashed in its manifest', async () => {
  const found = await entries(packageDirectory);
  const files = found.filter((path) => !path.endsWith('/'));
  for (const path of found)
    expect(path).toMatch(
      /^(Containerfile|manifest|provision\.mjs|receiver\.mjs|web\/(assets\/)?([\w.-]+)?)$/,
    );
  expect(files).toEqual(
    expect.arrayContaining([
      'Containerfile',
      'manifest',
      'provision.mjs',
      'receiver.mjs',
      'web/index.html',
    ]),
  );
  expect(files.some((path) => /^web\/assets\/.+\.js$/.test(path))).toBe(true);
  for (const path of found)
    expect((await lstat(join(packageDirectory, path))).isSymbolicLink()).toBe(
      false,
    );
  expect(manifest.commit).toBe(commit);
  expect(manifest.epoch).toBe('1700000000');
  expect(manifest.base).toBe(
    (await readFile('src/tailnet/deploy/base-image', 'utf8')).trim(),
  );
  expect(manifest.base).toMatch(/@sha256:[0-9a-f]{64}$/);
  expect([...manifest.files.keys()].sort()).toEqual(
    files.filter((path) => path !== 'manifest'),
  );
  for (const [path, hash] of manifest.files)
    expect(
      createHash('sha256')
        .update(await readFile(join(packageDirectory, path)))
        .digest('hex'),
    ).toBe(hash);
  expect(await readFile(join(packageDirectory, 'Containerfile'), 'utf8')).toBe(
    await readFile('src/tailnet/deploy/runtime.Containerfile', 'utf8'),
  );
});

test('image runs Node 24.12 or newer', () => {
  const version = run([
    'run',
    '--rm',
    '--entrypoint',
    'node',
    image,
    '--print',
    'process.versions.node',
  ]).stdout.trim();
  const [major, minor] = version.split('.').map(Number);
  expect(major).toBe(24);
  expect(minor).toBeGreaterThanOrEqual(12);
});

test('receiver process does not run as root', () => {
  expect(run(['exec', container, 'id', '-u']).stdout.trim()).not.toBe('0');
});

test('dashboard is served with a per-response style nonce and no caching', async () => {
  const page = await get('/');
  expect(page.status).toBe(200);
  expect(page.headers['content-type']).toBe('text/html');
  expect(page.headers['cache-control']).toBe('no-store');
  const nonce = /<meta name="style-nonce" content="([^"]+)">/.exec(
    page.body,
  )?.[1];
  expect(nonce).toBeTruthy();
  expect(page.headers['content-security-policy']).toContain(`'nonce-${nonce}'`);
  const script = /<script[^>]+src="(\/assets\/[^"]+\.js)"/.exec(page.body)?.[1];
  expect(script).toBeTruthy();
  const asset = await get(script!);
  expect(asset.status).toBe(200);
  expect(asset.headers['content-type']).toBe('text/javascript');
});

test('dashboard bundle carries no Firebase client or emulator connections', async () => {
  const page = await get('/');
  const script = /<script[^>]+src="(\/assets\/[^"]+\.js)"/.exec(page.body)![1]!;
  const { body } = await get(script);
  expect(body).toContain('/api/mirroring');
  expect(body).not.toMatch(/identitytoolkit|firebaseapp|127\.0\.0\.1:9099/);
});

test('session requests without the owner’s Tailscale login are rejected', async () => {
  const session = await get('/api/mirroring/session?browserId=anonymous');
  expect(session.status).toBe(401);
  const other = await get('/api/mirroring/session', {
    login: 'someone@example.com',
  });
  expect(other.status).toBe(403);
  const owner = await get('/api/mirroring/session', {
    login: 'owner@example.com',
  });
  expect(owner.status).toBe(200);
});

test.skipIf(engine !== 'podman')(
  'the receiver names its commit and when the host built it',
  async () => {
    const { body } = await get('/api/mirroring/session?browserId=', {
      login: 'owner@example.com',
    });
    const { build } = JSON.parse(body) as {
      build: { commit: string; builtAt: string };
    };
    expect(build.commit).toBe(commit);
    expect(build.builtAt).toMatch(/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$/);
    const age = Date.now() - Date.parse(build.builtAt);
    expect(age).toBeGreaterThanOrEqual(0);
    expect(age).toBeLessThan(900_000);
  },
);

test('requests for another host are rejected', async () => {
  expect((await get('/', { host: 'attacker.example' })).status).toBe(403);
});

test('configuration next to the dashboard is not served', async () => {
  expect((await get('/config.json')).status).toBe(404);
  expect((await get('/../../config/config.json')).status).toBe(404);
});

test('published port is reachable only on host loopback', async () => {
  await expect(get('/', { address: '127.0.0.2' })).rejects.toMatchObject({
    code: 'ECONNREFUSED',
  });
});

test('database is created privately and owned by the invoking user', async () => {
  const database = await stat(join(dataDirectory, 'receiver.sqlite'));
  expect(database.uid).toBe(uid);
  expect(database.mode & 0o777).toBe(0o600);
});

test('provisioning writes private enrollment outputs beside the configuration', async () => {
  run([
    'run',
    '--rm',
    '--read-only',
    '--cap-drop=all',
    '--security-opt',
    'no-new-privileges',
    ...identity,
    '--volume',
    `${configDirectory}:/config:Z`,
    '--volume',
    `${dataDirectory}:/data:Z`,
    '--entrypoint',
    'node',
    image,
    '/app/provision.mjs',
    '/config/config.json',
  ]);
  // Check presence, ownership and format only; never read out the payload.
  for (const name of ['enrollment-code.json', 'enrollment-code.png']) {
    const output = await stat(join(configDirectory, name));
    expect(output.uid).toBe(uid);
    expect(output.mode & 0o777).toBe(0o600);
    expect(output.size).toBeGreaterThan(0);
  }
  const png = await readFile(join(configDirectory, 'enrollment-code.png'));
  expect(png.subarray(0, 8)).toEqual(
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
  );
});

test.skipIf(engine !== 'podman')(
  'the host issues an enrollment code without keeping it, and replaces a phone only when told to',
  async () => {
    const data = join(directory, 'host');
    await mkdir(join(data, 'state'), { mode: 0o700 });
    await copyFile(
      join(configDirectory, 'config.json'),
      join(data, 'container-config.json'),
    );
    // Left behind by hand, it would block the next code.
    await writeFile(join(data, 'enrollment-code.png'), 'old');
    const enroll = (...args: string[]) => {
      const { status, stdout, stderr } = onHost(['enroll', tag, ...args]);
      // Check the format only; never print the payload.
      return { status, png: stdout.slice(1, 4) === 'PNG', stderr };
    };
    const kept = async () =>
      (await readdir(data)).filter((name) => name.startsWith('enrollment'));

    expect(enroll()).toMatchObject({ status: 0, png: true });
    expect(await kept()).toEqual([]);

    const database = new DatabaseSync(join(data, 'state/receiver.sqlite'));
    database.exec("INSERT INTO phones(id, key, active) VALUES('a', '{}', 1)");
    database.close();

    const refused = enroll();
    expect(refused).toMatchObject({ status: 1, png: false });
    expect(refused.stderr).toContain('Explicit current installation required');
    expect(await kept()).toEqual([]);

    expect(enroll('--replace')).toMatchObject({ status: 0, png: true });
    expect(await kept()).toEqual([]);
  },
  60_000,
);

test.skipIf(engine !== 'podman')(
  'the host build reports the image ID and the hashes of what the image runs',
  () => {
    const id = /^image_id=([0-9a-f]{64})$/m.exec(hostBuild)?.[1];
    expect(id).toBe(
      run(['image', 'inspect', '--format', '{{.Id}}', image]).stdout.trim(),
    );
    for (const file of ['receiver.mjs', 'provision.mjs'])
      expect(hostBuild).toContain(`image ${manifest.files.get(file)}  ${file}`);
    expect(hostBuild).toMatch(/^image v24\.\d+\.\d+$/m);
    expect(
      run([
        'image',
        'inspect',
        '--format',
        '{{index .Labels "dev.phonerelay.commit"}}',
        image,
      ]).stdout.trim(),
    ).toBe(commit);
  },
);

test.skipIf(engine !== 'podman')(
  'rollback rebuilds a missing image from its kept package with the same ID',
  () => {
    const id = run(['image', 'inspect', '--format', '{{.Id}}', image]).stdout;
    run(['untag', image, image]);
    const rebuilt = onHost(['ensure-image', tag]);
    expect(rebuilt.status).toBe(0);
    expect(rebuilt.stdout).toContain('from its release package');
    expect(run(['image', 'inspect', '--format', '{{.Id}}', image]).stdout).toBe(
      id,
    );
  },
);

test.skipIf(engine !== 'podman')(
  'the host refuses a package that differs from what was sent or from its manifest, before building',
  async () => {
    const id = run(['image', 'inspect', '--format', '{{.Id}}', image]).stdout;
    const tampered = join(directory, 'tampered');
    async function variant(change: (dir: string) => Promise<void>) {
      await rm(tampered, { recursive: true, force: true });
      await mkdir(tampered, { mode: 0o700 });
      execFileSync('tar', ['-xzf', archive, '-C', tampered]);
      await change(tampered);
      const file = join(directory, 'tampered.tar.gz');
      execFileSync('tar', ['-czf', file, '-C', tampered, '.']);
      return hostBuildFrom(file);
    }
    const received = onHost(['receive', tag]);
    await copyFile(
      archive,
      join(received.stdout.trim(), `phone-relay-receiver-${tag}.tar.gz`),
    );
    expect(onHost(['build', tag, '0'.repeat(64)]).stderr).toContain(
      'package hash mismatch',
    );
    expect(
      (
        await variant((dir) =>
          writeFile(join(dir, 'web', 'extra.js'), 'alert(1)'),
        )
      ).stderr,
    ).toContain('package files differ from its manifest');
    expect(
      (
        await variant((dir) =>
          writeFile(join(dir, 'receiver.mjs'), 'process.exit(0)'),
        )
      ).stderr,
    ).toContain('package file hash mismatch');
    expect(
      (await variant((dir) => symlink('/etc/passwd', join(dir, 'web', 'link'))))
        .stderr,
    ).toContain('links or special files');
    expect(
      (
        await variant(async (dir) => {
          const file = join(dir, 'manifest');
          await writeFile(
            file,
            (await readFile(file, 'utf8')).replace(
              /^base .*$/m,
              'base docker.io/library/node:24-slim',
            ),
          );
        })
      ).stderr,
    ).toContain('not pinned by digest');
    expect(run(['image', 'inspect', '--format', '{{.Id}}', image]).stdout).toBe(
      id,
    );
  },
);

test('receiver stops promptly on SIGTERM', () => {
  const started = Date.now();
  run(['stop', '--time', '10', container]);
  expect(Date.now() - started).toBeLessThan(5_000);
  const state = run([
    'inspect',
    '--format',
    '{{.State.ExitCode}}',
    container,
  ]).stdout.trim();
  expect(state).toBe('0');
});
