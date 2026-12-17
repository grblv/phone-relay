import { defineConfig } from 'vitest/config';

// `npm run test:image`: builds the receiver image with a container engine.
export default defineConfig({
  test: {
    include: ['tests/image/**/*.test.ts'],
    fileParallelism: false,
    testTimeout: 60_000,
    hookTimeout: 900_000,
  },
});
