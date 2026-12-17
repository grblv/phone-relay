import { expect, test } from 'vitest';
import type { NotificationContent } from '../../src/tailnet/contracts';
import { arrivals, dismissing, listedItems } from '../../src/web/listedItems';

const record = (
  id: string,
  changes: Partial<NotificationContent> = {},
): NotificationContent => ({
  protocol: 'phone-relay-pairing/1',
  owner: 'owner',
  origin: 'https://test.example.ts.net',
  installation: 'phone',
  epoch: 1,
  revision: 1,
  id,
  appName: 'Chat',
  title: `Title ${id}`,
  body: `Body ${id}`,
  notificationTime: 0,
  truncated: false,
  ...changes,
});
const list = (...records: NotificationContent[]) =>
  listedItems({ status: 'synced', records }, null);
const ids = (items: readonly { id: string }[]) => items.map(({ id }) => id);

test('items are listed newest first, then by ID, with an unavailable time last; the records keep their order', () => {
  const records = [
    record('z', { notificationTime: 10 }),
    record('b', { notificationTime: 20 }),
    record('a', { notificationTime: 20 }),
    record('unavailable-time'),
  ];
  expect(ids(list(...records).items)).toEqual([
    'a',
    'b',
    'z',
    'unavailable-time',
  ]);
  expect(ids(records)).toEqual(['z', 'b', 'a', 'unavailable-time']);
});

const summary = {
  appName: 'WhatsApp',
  appId: 'whatsapp',
  groupId: 'group',
  groupSummary: true,
};
const chat = { ...summary, groupSummary: false };

// WhatsApp posts one group summary over its conversations; the phone's drawer shows only the conversations.
test('a group summary is listed only while its own app and Android group has no notification, as in the phone’s drawer', () => {
  const { items, dismissed } = list(
    record('alice', chat),
    record('bob', chat),
    record('covered', summary),
    record('other-app', { ...summary, appId: 'other' }),
    record('other-group', { ...summary, groupId: 'other' }),
    record('no-group', { ...summary, groupId: null }),
  );
  expect(ids(items)).toEqual([
    'alice',
    'bob',
    'no-group',
    'other-app',
    'other-group',
  ]);
  expect(dismissed).toBe(0);
});

test('nothing is listed unless the records are synced or kept through an outage', () => {
  const records = [record('a')];
  expect(
    listedItems({ status: 'unavailable', records }, null).items,
  ).toHaveLength(1);
  expect(listedItems({ status: 'stopped', records }, null).items).toEqual([]);
});

test('the newest notifications the phone had room for exclude the pushed texts', () => {
  const { omitted, newest } = listedItems(
    {
      status: 'synced',
      records: [record('a'), record('b', { pushedText: true })],
      omitted: 3,
    },
    null,
  );
  expect([omitted, newest]).toEqual([3, 199]);
});

test('a pushed text for another browser is not listed, dismissed or news, but takes a notification’s place', () => {
  const other = record('other', {
    appName: '',
    title: '',
    body: '',
    pushedText: true,
    otherBrowser: true,
  });
  const marks = dismissing('other', [other], null);
  for (const marked of [null, marks])
    expect(
      listedItems({ status: 'synced', records: [other], omitted: 3 }, marked),
    ).toEqual({ items: [], dismissed: 0, omitted: 3, newest: 199 });
  const records = [record('a'), other];
  expect(ids(arrivals(list(...records).items, records, []))).toEqual(['a']);
});

test('an item keeps its mark while later syncs reuse it, and returns once republished or sent by another phone', () => {
  const records = [record('a'), record('b')];
  const marks = dismissing('a', records, null);
  const shown = (...next: NotificationContent[]) => {
    const { items, dismissed } = listedItems(
      { status: 'synced', records: next },
      marks,
    );
    return [ids(items), dismissed];
  };
  expect(shown(...records)).toEqual([['b'], 1]);
  expect(shown(record('a'), record('b', { revision: 2 }))).toEqual([['b'], 1]);
  expect(shown(record('a', { revision: 3 }))).toEqual([['a'], 0]);
  expect(shown(record('a', { installation: 'replacement' }))).toEqual([
    ['a'],
    0,
  ]);
});

test('marks are kept only for records still synced from the same phone', () => {
  const marks = dismissing('a', [record('a'), record('b')], null);
  expect(dismissing('b', [record('a'), record('b')], marks)?.marks).toEqual([
    'a:1',
    'b:1',
  ]);
  expect(dismissing('b', [record('b')], marks)?.marks).toEqual(['b:1']);
  const replacement = { installation: 'replacement' };
  expect(
    dismissing(
      'b',
      [record('a', replacement), record('b', replacement)],
      marks,
    ),
  ).toEqual({ ...replacement, marks: ['b:1'] });
});

test('a dismissed notification still covers its group summary', () => {
  const records = [record('alice', chat), record('summary', summary)];
  const { items, dismissed } = listedItems(
    { status: 'synced', records },
    dismissing('alice', records, null),
  );
  expect([items, dismissed]).toEqual([[], 1]);
});

const only = (changes: Partial<NotificationContent>) =>
  list(record('a', changes)).items[0]!;

// A chat message reaches the phone as title, sender, body and a "sender: text" message line at once.
test('a chat message shows its sender and text once', () => {
  expect(
    only({
      title: 'Carl',
      sender: 'Carl',
      body: 'Second',
      lines: ['Carl: First', 'Carl: Second'],
    }),
  ).toMatchObject({
    titles: ['Carl'],
    paragraphs: ['Second', 'Carl: First'],
    copyText: 'Second\nCarl: First',
    desktop: { title: 'Carl', body: 'Second\nCarl: First' },
  });
});

// Android titles a chat message that has a conversation name "conversation: sender".
test('a chat message in a named conversation reads as it does on the phone', () => {
  expect(
    only({
      title: 'Session paused: Claude',
      conversation: 'Session paused',
      sender: 'Claude',
      body: 'Go to your computer',
      lines: ['Claude: Go to your computer'],
    }),
  ).toMatchObject({
    label: 'Session paused',
    titles: ['Session paused'],
    paragraphs: ['Claude', 'Go to your computer'],
    copyText: 'Go to your computer',
    desktop: { title: 'Session paused', body: 'Claude: Go to your computer' },
  });
});

// Gmail sends the subject as the body, and the subject plus the mail's text as the expanded text.
test('expanded text that starts with the body shows the body once', () => {
  expect(
    only({ body: 'Refund issued ', expandedText: 'Refund issued\nOn its way.' })
      .paragraphs,
  ).toEqual(['Refund issued\nOn its way.']);
});

test('Copy falls back to the title, and an item without any text says so and copies nothing', () => {
  expect(only({ body: '' })).toMatchObject({
    paragraphs: [],
    copyText: 'Title a',
  });
  expect(only({ appName: '', title: '', body: '' })).toMatchObject({
    name: 'Unknown app',
    label: 'notification',
    paragraphs: ['Content unavailable'],
    copyText: '',
  });
});

test('pushed text goes by its own name and keeps its exact text', () => {
  const exact = '  line one\n\tline two  ';
  expect(
    only({ appName: '', title: '', body: exact, pushedText: true }),
  ).toMatchObject({
    name: 'Pushed text',
    label: 'pushed text',
    titles: [],
    paragraphs: [exact],
    copyText: exact,
    desktop: { title: 'Pushed text', body: exact },
  });
});

/** What is news on the desktop after one sync replaces another. */
const news = (
  previous: NotificationContent[],
  records: NotificationContent[],
) => ids(arrivals(list(...records).items, records, previous));

test('a new record and a chat’s next message are news; other changes are not', () => {
  const message = { title: 'Team', sender: 'Alice', body: 'Hi' };
  expect(
    news(
      [record('chat', message), record('quiet', message), record('download')],
      [
        record('chat', { ...message, body: 'Coming?', revision: 2 }),
        record('quiet', { ...message, revision: 2 }),
        record('download', { body: '40%', revision: 2 }),
        record('new'),
      ],
    ),
  ).toEqual(['chat', 'new']);
});

test('a group summary is not news while covered, nor once its notifications are gone', () => {
  const both = [record('alice', chat), record('summary', summary)];
  expect(news([], both)).toEqual(['alice']);
  expect(news(both, [record('summary', summary)])).toEqual([]);
});
