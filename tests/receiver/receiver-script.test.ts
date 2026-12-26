import { spawn, spawnSync } from 'node:child_process';
import { once } from 'node:events';
import { existsSync, readFileSync } from 'node:fs';
import { cp, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';

// Runs a copy of the script, with settings of its own, against a stand-in for ssh that
// answers with the tags and database snapshot a test gives it, and for xdg-open and sleep.
let directory = '';
const checkout = () => join(directory, 'checkout');

const options = (answers = {}) => ({
  cwd: directory,
  env: {
    PATH: `${join(directory, 'bin')}:${process.env.PATH}`,
    HOME: directory,
    TMPDIR: directory,
    GIT_CONFIG_NOSYSTEM: '1',
    // Here [0-9a-f] matches letters such as é too.
    LANG: 'en_GB.UTF-8',
    current_tag: 'abc1234',
    previous_tag: 'def5678',
    snapshot: '{"phone":null}',
    enroll_status: '0',
    ...answers,
  },
});
const run = (command: string, args: string[], answers = {}) =>
  spawnSync(command, args, { encoding: 'utf8', ...options(answers) });
const script = () => join(checkout(), 'scripts/receiver');
const receiver = (args: string, answers = {}) =>
  run(script(), args.split(' '), answers);

beforeEach(async () => {
  directory = await mkdtemp(join(tmpdir(), 'receiver-script-'));
  await mkdir(join(directory, 'bin'));
  await writeFile(
    join(directory, 'bin/ssh'),
    `#!/bin/sh
cat >/dev/null
case "$*" in
*' snapshot '*) echo "snapshot=$snapshot" ;;
*' enroll '*)
  echo "$*" >enroll-command
  printf 'QR code'
  exit "$enroll_status"
  ;;
*)
  echo "container_config=600"
  echo "current_tag=$current_tag"
  echo "previous_tag=$previous_tag"
  ;;
esac
`,
    { mode: 0o755 },
  );
  await writeFile(
    join(directory, 'bin/xdg-open'),
    '#!/bin/sh\ncp "$1" shown\nprintf %s "$1" >shown-path\n',
    { mode: 0o755 },
  );
  await writeFile(
    join(directory, 'bin/sleep'),
    '#!/bin/sh\nprintf %s "$1" >slept\n',
    { mode: 0o755 },
  );
  for (const path of ['scripts/receiver', 'src/tailnet/deploy'])
    await cp(path, join(checkout(), path), { recursive: true });
  await writeFile(
    join(checkout(), 'deploy.env'),
    `RECEIVER_SSH=user@receiver.invalid
RECEIVER_DATA_DIR=/data
RECEIVER_ORIGIN=https://receiver.example-tailnet.ts.net
`,
  );
});

afterEach(() => rm(directory, { recursive: true, force: true }));

test.each([
  ['status', 'current_tag'],
  ['rollback --yes', 'current_tag'],
  ['rollback --yes', 'previous_tag'],
])('%s refuses a %s that holds a command, and does not run it', (args, tag) => {
  const { status, stderr } = receiver(args, {
    [tag]: 'x; touch marker; : #e',
  });

  expect(existsSync(join(directory, 'marker'))).toBe(false);
  expect(stderr).toContain(tag);
  expect(status).toBe(1);
});

test('deploy refuses a current_tag that is not a commit before it builds anything', () => {
  for (const args of [
    ['init', '-q'],
    ['remote', 'add', 'origin', '.'],
    ['add', 'scripts'],
    ['-c', 'user.name=a', '-c', 'user.email=a@b', 'commit', '-qm', 'one'],
  ])
    expect(run('git', ['-C', checkout(), ...args]).stderr).toBe('');

  const { status, stdout, stderr } = receiver('deploy --dry-run', {
    current_tag: 'x; touch marker; : #e',
  });

  expect(stdout).not.toContain('Building');
  expect(stderr).toContain('current_tag');
  expect(status).toBe(1);
});

test.each(['', 'abcdef0', 'a'.repeat(40)])(
  'status accepts the current_tag "%s"',
  (current_tag) => {
    const { status, stderr } = receiver('status', { current_tag });

    expect(stderr).toBe('');
    expect(status).toBe(0);
  },
);

test.each(['abcdef', 'a'.repeat(41), 'ABCDEF0', 'abcdefg', 'abcdéf0'])(
  'status refuses the current_tag "%s"',
  (current_tag) => {
    expect(receiver('status', { current_tag }).status).toBe(1);
  },
);

test('rollback plans the switch between two reported commits', () => {
  const { status, stdout } = receiver('rollback --dry-run');

  expect(stdout).toMatch(/current +abc1234\n +rollback +def5678 /);
  expect(status).toBe(0);
});

/** Whether a stand-in wrote `file`, and what it holds. */
const wrote = (file: string) => existsSync(join(directory, file));
const recorded = (file: string) => readFileSync(join(directory, file), 'utf8');

test('enroll shows the code until Enter is pressed, then deletes it', async () => {
  const enroll = spawn(script(), ['enroll'], options());
  let stdout = '';
  enroll.stdout.on('data', (chunk) => (stdout += chunk));
  // Pressed before the code shows, so it must not count.
  enroll.stdin.write('\n');
  await vi.waitFor(() => expect(wrote('shown-path')).toBe(true), 5_000);
  const image = recorded('shown-path');
  await new Promise((done) => setTimeout(done, 300));

  expect(recorded('shown')).toBe('QR code');
  expect(stdout).toContain(image);
  expect(existsSync(image)).toBe(true);

  enroll.stdin.write('\n');
  const [status] = await once(enroll, 'exit');

  expect(status).toBe(0);
  expect(existsSync(image)).toBe(false);
  expect(wrote('slept')).toBe(false);
});

test('enroll keeps the code while it is valid when nobody can press Enter', () => {
  expect(receiver('enroll').status).toBe(0);
  expect(recorded('slept')).toBe('600');
});

test('enroll asks before it lets a code replace the enrolled phone', () => {
  const phone = { snapshot: '{"phone":{"sequence":1,"epoch":1}}' };
  // Without a terminal nobody can agree.
  const { status, stdout } = run('setsid', ['-w', script(), 'enroll'], phone);

  expect(stdout).toContain('A phone is already enrolled');
  expect(status).toBe(1);
  expect(wrote('enroll-command')).toBe(false);

  expect(receiver('enroll --dry-run', phone).status).toBe(0);
  expect(wrote('enroll-command')).toBe(false);

  expect(receiver('enroll --yes', phone).status).toBe(0);
  expect(recorded('enroll-command')).toContain(' enroll abc1234 --replace ');
});

test.each([
  ['has no receiver', { current_tag: '' }, 'run deploy'],
  ['cannot read its database', { snapshot: '' }, 'database'],
])('enroll issues no code when the host %s', (_, answers, reason) => {
  const { status, stderr } = receiver('enroll', answers);

  expect(stderr).toContain(reason);
  expect(status).toBe(1);
  expect(wrote('enroll-command')).toBe(false);
});

test('enroll shows nothing when the host fails to issue a code', () => {
  expect(receiver('enroll', { enroll_status: '1' }).status).toBe(1);
  expect(wrote('shown')).toBe(false);
});
