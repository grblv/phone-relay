import { expect, test } from 'vitest';
import { browserDescription } from '../../src/web/mirroringPairing';

test('a browser describes itself by its browser and operating system', () => {
  const brands = (...names: string[]) => names.map((brand) => ({ brand }));
  expect(
    browserDescription({
      userAgentData: {
        brands: brands('Not)A;Brand', 'Chromium', 'Google Chrome'),
        platform: 'Linux',
      },
      userAgent: '',
    }),
  ).toBe('Chrome on Linux');
  expect(
    browserDescription({
      userAgentData: {
        brands: brands('Chromium', 'Microsoft Edge'),
        platform: 'Windows',
      },
      userAgent: '',
    }),
  ).toBe('Edge on Windows');
  expect(
    browserDescription({
      userAgentData: { brands: brands('Chromium'), platform: 'macOS' },
      userAgent: '',
    }),
  ).toBe('Chromium on macOS');
  expect(
    browserDescription({
      userAgent:
        'Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0',
    }),
  ).toBe('Firefox on Linux');
  expect(
    browserDescription({
      userAgent:
        'Mozilla/5.0 (Macintosh; Intel Mac OS X 15_1) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Safari/605.1.15',
    }),
  ).toBe('Safari on macOS');
  expect(
    browserDescription({
      userAgent:
        'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36',
    }),
  ).toBe('Chrome on Windows');
  expect(
    browserDescription({
      userAgent:
        'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0',
    }),
  ).toBe('Edge on Windows');
  expect(browserDescription({ userAgent: 'Unknown/1.0' })).toBe('Browser');
});
