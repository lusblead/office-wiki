import { defineConfig } from 'vitest/config';

export default defineConfig({
  base: '/ui/',
  build: { outDir: 'dist', emptyOutDir: true, sourcemap: false },
  test: { environment: 'jsdom', include: ['tests/**/*.test.ts'] },
});
