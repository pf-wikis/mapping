import { defineConfig } from '@playwright/test';

// Render smoke test against the test-mode build (dist/latest). The build and
// the preview server are started separately by `npm run test:render` callers:
// compile.sh runs `npm run build:test && npm run test:render` so the tests
// exercise the artifacts a real compilation just produced. Playwright manages
// the preview server itself (webServer below), but the test-mode build must
// already exist in dist/latest.
export default defineConfig({
  testDir: './e2e',
  timeout: 120_000,
  retries: 0,
  workers: 1,
  use: {
    // Headless Chromium renders WebGL via SwiftShader.
    headless: true,
    viewport: { width: 1280, height: 800 },
    baseURL: 'http://localhost:4173',
    trace: 'retain-on-failure',
  },
  expect: {
    timeout: 30_000,
  },
  webServer: {
    command: 'npm run preview:test',
    url: 'http://localhost:4173/index.html',
    reuseExistingServer: false,
    timeout: 60_000,
  },
  reporter: [['list']],
});
