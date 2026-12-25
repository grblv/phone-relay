import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import {
  chmod,
  copyFile,
  mkdir,
  mkdtemp,
  readFile,
  rm,
  writeFile,
} from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { afterEach, beforeEach, expect, test } from 'vitest';

// Runs the script from a checkout against local repositories standing in for its origin
// and for GitHub, with stand-ins for Gradle, apksigner and gh that record what reaches them.
let directory = '';
let github = '';
/** The checkout the script runs in. Its origin is GitHub itself unless a test gives it another. */
let checkout = '';

const environment = () => ({
  PATH: `${join(directory, 'bin')}:${process.env.PATH}`,
  HOME: directory,
  TMPDIR: directory,
  GIT_CONFIG_NOSYSTEM: '1',
});

const git = (...args: string[]) => gitIn(github, ...args);
function gitIn(cwd: string, ...args: string[]) {
  const result = spawnSync('git', args, {
    cwd,
    encoding: 'utf8',
    env: environment(),
  });
  if (result.status !== 0)
    throw new Error(`git ${args.join(' ')} failed:\n${result.stderr}`);
  return result.stdout.trim();
}

async function write(path: string, content: string) {
  await mkdir(dirname(path), { recursive: true });
  await writeFile(path, content);
  if (content.startsWith('#!')) await chmod(path, 0o755);
}

async function commit(message: string, code = 1, name = '0.1.0') {
  await write(
    join(github, 'src/android/app/build.gradle.kts'),
    `        versionCode = ${code}\n        versionName = "${name}"\n`,
  );
  git('add', '-A');
  git('commit', '-q', '--allow-empty', '-m', message);
}

const changelog = (content: string) =>
  write(join(github, 'CHANGELOG.md'), `# Changelog\n\n${content}`);

const release = () =>
  spawnSync(join(checkout, 'scripts/release-android'), {
    cwd: directory,
    encoding: 'utf8',
    env: environment(),
  });
/** Gives the checkout an origin of its own: GitHub's files plus the private ones. */
async function privateOrigin(files: Record<string, string> = {}) {
  const origin = join(directory, 'origin');
  gitIn(directory, 'clone', '-q', github, origin);
  for (const [path, content] of Object.entries({
    'scripts/publish-github': 'private=(docs scripts/publish-github)\n',
    'docs/setup.md': 'private',
    ...files,
  }))
    await write(join(origin, path), content);
  gitIn(origin, 'add', '-A');
  gitIn(origin, 'commit', '-q', '-m', 'Private files');
  gitIn(checkout, 'remote', 'set-url', 'origin', origin);
}
const recorded = (name: string) =>
  readFile(join(directory, 'recorded', name), 'utf8');
const built = () => existsSync(join(directory, 'recorded/built'));
const drafted = () => existsSync(join(directory, 'recorded/arguments'));

beforeEach(async () => {
  directory = await mkdtemp(join(tmpdir(), 'release-android-'));
  github = join(directory, 'remote/grblv/phone-relay.git');
  await mkdir(github, { recursive: true });
  await mkdir(join(directory, 'recorded'));
  await write(
    join(directory, '.gitconfig'),
    `[user]\n  name = Owner\n  email = owner@example.com\n[init]\n  defaultBranch = master\n` +
      `[url "${directory}/remote/"]\n  insteadOf = https://github.com/\n`,
  );
  await write(join(directory, '.local/share/phone-relay/release.jks'), 'key');
  await write(
    join(directory, 'sdk/build-tools/35.0.0/apksigner'),
    `#!/usr/bin/env bash
[[ $1 == sign ]] || exit 0
while (($#)); do
  case $1 in --out) out=$2 ;; --ks) key=$2 ;; esac
  input=$1
  shift
done
{ echo "signed with $(<"$key")"; cat "$input"; } >"$out"
`,
  );
  await write(
    join(directory, 'bin/gh'),
    `#!/usr/bin/env bash
recorded=${directory}/recorded
if [[ $2 == list ]]; then cat "$recorded/releases" 2>/dev/null; exit 0; fi
printf '%s\\n' "$@" >"$recorded/arguments"
cat >"$recorded/notes"
for argument; do [[ $argument != *.apk ]] || cp "$argument" "$recorded/apk"; done
`,
  );
  git('init', '-q');
  await write(
    join(github, 'src/android/env.sh'),
    `export ANDROID_HOME=${directory}/sdk\n`,
  );
  await write(
    join(github, 'src/android/gradlew'),
    `#!/usr/bin/env bash
touch ${directory}/recorded/built
mkdir -p app/build/outputs/apk/release
git rev-parse HEAD >app/build/outputs/apk/release/app-release-unsigned.apk
`,
  );
  await changelog(
    '## 0.1.0 (2026-12-17)\n\n### 📱 App\n\n#### ✨ Features\n\n- First release\n',
  );
  await commit('Initial commit');
  checkout = join(directory, 'checkout');
  await mkdir(join(checkout, 'scripts'), { recursive: true });
  await copyFile(
    'scripts/release-android',
    join(checkout, 'scripts/release-android'),
  );
  gitIn(checkout, 'init', '-q');
  gitIn(checkout, 'remote', 'add', 'origin', github);
});

afterEach(() => rm(directory, { recursive: true, force: true }));

test('drafts a release of the signed APK built from GitHub master', async () => {
  const result = release();

  expect(result.stderr).toBe('');
  expect(result.status).toBe(0);
  const head = git('rev-parse', 'HEAD');
  const apk = await recorded('apk');
  expect(apk).toBe(`signed with key\n${head}\n`);
  const sent = (await recorded('arguments')).split('\n');
  expect(sent.slice(0, 3)).toEqual(['release', 'create', 'v0.1.0']);
  expect(sent).toContain('--draft');
  expect(sent[sent.indexOf('--target') + 1]).toBe(head);
  expect(sent[sent.indexOf('--repo') + 1]).toBe('grblv/phone-relay');
  expect(sent.some((value) => value.endsWith('/phone-relay-0.1.0.apk'))).toBe(
    true,
  );
  expect(await recorded('notes')).toContain(
    createHash('sha256').update(apk).digest('hex'),
  );
});

test('releases when GitHub holds the public part of what was pushed', async () => {
  await privateOrigin();

  const result = release();

  expect(result.stderr).toBe('');
  expect(drafted()).toBe(true);
});

test('refuses when GitHub is behind what was pushed', async () => {
  await privateOrigin({ 'src/app.kt': 'not published' });

  const result = release();

  expect(result.status).toBe(1);
  expect(result.stderr).toContain(
    "GitHub's master is not the public part of origin/master",
  );
  expect(built()).toBe(false);
});

test("uses the app's part of the version's changelog entry as the notes", async () => {
  git('tag', 'v0.1.0');
  const app =
    '### 📱 App\n\n#### ✨ Features\n\n- Add a screen\n\n#### 🐛 Bug fixes\n\n- Fix a label\n\n';
  const receiver =
    '### 🖥️ Receiver and dashboard\n\n#### ✨ Features\n\n- Add a card\n\n';
  const earlier = '## 0.1.0 (2026-12-17)\n\nFirst release.\n';
  for (const [index, entry] of [app + receiver, receiver + app].entries()) {
    await changelog(`## 0.2.0 (2026-12-20)\n\n${entry}${earlier}`);
    await commit('Add a screen', index + 2, '0.2.0');

    expect(release().status).toBe(0);
    const notes = await recorded('notes');
    expect(notes).toContain(
      '\n### ✨ Features\n\n- Add a screen\n\n### 🐛 Bug fixes\n\n- Fix a label\n',
    );
    expect(notes).not.toContain('Add a card');
    expect(notes).not.toContain('First release');
    expect(notes).not.toContain('0.2.0');
  }
});

test.each([
  ['no changelog entry', '## Unreleased\n\n### 📱 App\n\n- Add a screen\n'],
  [
    'an entry without an app part',
    '## 0.2.0 (2026-12-20)\n\n### 🖥️ Receiver and dashboard\n\n- Add a card\n\n' +
      '## 0.1.0 (2026-12-17)\n\n### 📱 App\n\n- First release\n',
  ],
])('refuses a version with %s', async (_, content) => {
  git('tag', 'v0.1.0');
  await changelog(content);
  await commit('Add a screen', 2, '0.2.0');

  const result = release();

  expect(result.status).toBe(1);
  expect(result.stderr).toContain('no app entry for 0.2.0 in CHANGELOG.md');
  expect(built()).toBe(false);
});

test('refuses a version that already has a release or a draft', async () => {
  await writeFile(join(directory, 'recorded/releases'), 'v0.1.0\n');

  const result = release();

  expect(result.status).toBe(1);
  expect(result.stderr).toContain('v0.1.0 already exists');
  expect(built()).toBe(false);
});

test('refuses a versionCode no higher than the last release', async () => {
  git('tag', 'v0.1.0');
  await commit('Change the name only', 1, '0.2.0');

  const result = release();

  expect(result.status).toBe(1);
  expect(result.stderr).toContain('versionCode 1 is not higher than in v0.1.0');
  expect(built()).toBe(false);
});

test('refuses to build without the release key', async () => {
  await rm(join(directory, '.local/share/phone-relay/release.jks'));

  const result = release();

  expect(result.status).toBe(1);
  expect(result.stderr).toContain('release.jks is missing');
  expect(built()).toBe(false);
});

test('drafts nothing when the build fails', async () => {
  await write(
    join(github, 'src/android/gradlew'),
    '#!/usr/bin/env bash\necho "BUILD FAILED" >&2\nexit 1\n',
  );
  await commit('Break the build');

  const result = release();

  expect(result.status).not.toBe(0);
  expect(result.stderr).toContain('BUILD FAILED');
  expect(drafted()).toBe(false);
});
