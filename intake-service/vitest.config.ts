import { defineConfig } from 'vitest/config';

export default defineConfig({
  test: {
    // Starting Postgres and loading the embedding model take a while the first time.
    testTimeout: 300_000,
    hookTimeout: 300_000,
  },
});
