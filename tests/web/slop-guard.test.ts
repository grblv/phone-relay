import { readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { expect, test } from 'vitest';

// The dashboard's own files: its source next to the HTML entry, not its dependencies or build output.
const root = join(import.meta.dirname, '../../src/web');
const files = readdirSync(root)
  .filter((name) => /\.(tsx?|css|html)$/.test(name))
  .map((name) => ({ name, source: readFileSync(join(root, name), 'utf8') }));

// The modules that hold owner-facing copy. The connection debug panel keeps its technical wording.
const copy = files.filter(
  ({ name }) =>
    (name.endsWith('.tsx') && name !== 'ConnectionDebug.tsx') ||
    name === 'dashboardStatus.ts',
);

const banned = [
  'operator',
  'registered',
  'listener',
  'snapshot',
  'acknowledgement',
  'backoff',
  'publication',
  'capture',
  'envelope',
  'codepoint',
  'not assumed',
  'is assumed',
  'not confirmed',
  'not proof',
  'does not prove',
  'later slice',
  'Keystore',
];

// shortcut: matches whole words in code, not parsed strings, so an identifier spelt as a banned word fails; parse strings if that bites.
const bannedWord = new RegExp(`\\b(${banned.join('|')})s?\\b`, 'gi');
const withoutComments = (source: string) =>
  source
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/^\s*\/\/.*$/gm, '')
    .replace(/^import .*$/gm, '');

test('owner-facing copy uses none of the banned vocabulary', () => {
  const found = copy.flatMap(({ name, source }) =>
    [...withoutComments(source).matchAll(bannedWord)].map(
      ([word]) => `${name}: ${word}`,
    ),
  );
  expect(found).toEqual([]);
});

// Browser IDs and the connection debug log stay monospace; nothing else does.
const monospaceAllowed = ['BrowserId', 'Events'];

test('monospace appears only on browser IDs and the connection debug log', () => {
  const found = files
    .filter(({ source }) =>
      source
        .replace(/--font-mono:[^;]*;/g, '')
        .replace(/const (\w+) = styled[^;]*/g, (block, component) =>
          monospaceAllowed.includes(component) ? '' : block,
        )
        .includes('--font-mono'),
    )
    .map(({ name }) => name);
  expect(found).toEqual([]);
});

test('no text is forced to lowercase', () => {
  const found = files
    .filter(({ source }) => /text-?transform\W+lowercase/i.test(source))
    .map(({ name }) => name);
  expect(found).toEqual([]);
});

test('the dashboard loads no font from a remote host', () => {
  const found = files
    .filter(
      ({ name, source }) =>
        /fonts\.(googleapis|gstatic)\.com|@font-face/i.test(source) ||
        (/\.(css|html)$/.test(name) && /https?:\/\//.test(source)),
    )
    .map(({ name }) => name);
  expect(found).toEqual([]);
});
