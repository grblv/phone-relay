import { expect, test } from 'vitest';
import { listedItems } from '../../src/web/listedItems';
import type { NotificationContent } from '../../src/tailnet/contracts';

function codeIn(title: string, body = '', more = {}) {
  const record: NotificationContent = {
    protocol: 'phone-relay-pairing/1',
    owner: 'owner',
    origin: 'https://test.example.ts.net',
    installation: 'phone',
    epoch: 1,
    revision: 1,
    id: 'message',
    appName: 'Messages',
    title,
    body,
    notificationTime: 1,
    truncated: false,
    ...more,
  };
  return listedItems({ status: 'synced', records: [record] }).items[0]!.code;
}

test.each([
  ['Google', 'G-482913 is your Google verification code.', '482913'],
  ['Monzo', 'Your code is 4821. It expires in 10 minutes.', '4821'],
  ['Bank', 'OTP:48291376', '48291376'],
  ['Bank', 'Your one-time passcode is 482 913', '482913'],
  ['Chat', 'Your code: 482-913. Don’t share it.', '482913'],
  ['Your PIN is 4821', '', '4821'],
  [
    '482913 is your verification code',
    '482913 is your verification code',
    '482913',
  ],
  [
    'Shop',
    'Code 482913 to pay £1200.00 at 14:05 on 22 December 2026',
    '482913',
  ],
  ['Shop', 'Your code is 482913. Order 1204417, card ending 9921.', '482913'],
  ['Shop', 'Code 482913. Not you? Call 0800 1111.', '482913'],
  ['Shop', '482913 is your code.\n\n@shop.example #482913', '482913'],
  ['Shop', 'Use code 482913 or open https://shop.example/v/771204', '482913'],
  ['Shop', 'Your code to sign in to your account is 482913', '482913'],
  ['Shop', 'Your code is 482913.Do not share it', '482913'],
  ['Shop', 'Your code is 482913. Reply STOP to 78787', '482913'],
])('offers the one code in "%s: %s"', (title, body, code) => {
  expect(codeIn(title, body)).toBe(code);
});

test.each([
  ['Royal Mail', 'Your parcel 48291376 arrives today'],
  ['Mum', 'Dinner at 1930? Bring 4821 crisps'],
  ['Bank', 'You paid £1200. PIN entered.'],
  ['Bank', 'PIN used for 1200 GBP'],
  ['Bank', 'PIN used for € 1200'],
  ['Bank', 'Code expires 22/12/2026 at 14:05'],
  ['Bank', 'New PIN rules from December 2027'],
  ['Bank', 'Your code lasts 1440 minutes'],
  ['Bank', 'Lost your PIN? Call 0800 1111'],
  ['Bank', 'Lost your PIN? Ring us on +44 20 7946 0958'],
  ['Bank', 'PIN changed on card ending 4821'],
  ['Shop', 'Verification of order no. 482913 is done'],
  ['Shop', 'Pickup code AB482913'],
  ['Shop', 'Pickup code 4829-1376-5521'],
  ['Shop', 'Pickup code 482913765521'],
  ['Shop', 'Your code: https://shop.example/482913'],
  ['Shop', 'Your code is in shop.example/482913'],
  ['Shop', 'Your code is 482913 or 771204'],
  ['Shop', 'Your code is 123'],
  ['Encoder', 'Encoding 4821 done'],
  ['Bank', 'PIN trouble? Contact us on 0800 1111'],
  ['Bank', 'Your PIN helpdesk: 0800 1111'],
  ['Shop', 'New codes every week. Reply STOP to 78787'],
  ['Bank', 'PIN used for 1500 CHF'],
  ['Bank', 'PIN used for 1500 lv'],
  ['Bank', 'PIN used for 1500 лв'],
  ['Bank', 'PIN changed 23122026'],
  ['Bank', 'PIN changed at 1430'],
  ['Bank', 'PIN changed for account 48291376'],
])('offers none in "%s: %s"', (title, body) => {
  expect(codeIn(title, body)).toBeUndefined();
});

test('a sender’s number is not a second code', () => {
  expect(codeIn('60066', 'Your code is 482913', { sender: '60066' })).toBe(
    '482913',
  );
});

test('a pushed text and a hidden notification offer none', () => {
  expect(codeIn('', 'My code is 482913', { pushedText: true })).toBeUndefined();
  expect(
    codeIn('Bank', 'Sensitive notification content hidden', { redacted: true }),
  ).toBeUndefined();
});

test.each([
  ['dotted words', 'a.'.repeat(480)],
  ['dots', '.'.repeat(960)],
  ['slashes', 'a/'.repeat(480)],
  ['at signs', '@'.repeat(960)],
  ['digits', '1'.repeat(960)],
  ['spaced digits', '1 '.repeat(480)],
  ['numbers', '12 '.repeat(320)],
])('looking for a code among 960 characters of %s takes no time', (_, body) => {
  const took = Array.from({ length: 10 }, () => {
    const startedAt = performance.now();
    codeIn('Your code', body);
    return performance.now() - startedAt;
  });
  // The fastest one: the others may have shared the processor with another test.
  expect(Math.min(...took)).toBeLessThan(5);
});
