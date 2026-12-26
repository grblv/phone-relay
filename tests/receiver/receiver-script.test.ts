import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { cp, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, expect, test } from 'vitest';

// Runs a copy of the script, with settings of its own, against a stand-in for ssh that
// answers every command with the tags a test gives it.
let directory = '';
const checkout = () => join(directory, 'checkout');

function run(command: string, args: string[], tags = {}) {
  return spawnSync(command, args, {
    cwd: directory,
    encoding: 'utf8',
    env: {
      PATH: `${join(directory, 'bin')}:${process.env.PATH}`,
      HOME: directory,
      TMPDIR: directory,
      GIT_CONFIG_NOSYSTEM: '1',
      // Here [0-9a-f] matches letters such as é too.
      LANG: 'en_GB.UTF-8',
      current_tag: 'abc1234',
      previous_tag: 'def5678',
      ...tags,
    },
  });
}
const receiver = (args: string, tags = {}) =>
  run(join(checkout(), 'scripts/receiver'), args.split(' '), tags);

beforeEach(async () => {
  directory = await mkdtemp(join(tmpdir(), 'receiver-script-'));
  await mkdir(join(directory, 'bin'));
  await writeFile(
    join(directory, 'bin/ssh'),
    `#!/bin/sh
cat >/dev/null
echo "container_config=600"
echo "current_tag=$current_tag"
echo "previous_tag=$previous_tag"
`,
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
