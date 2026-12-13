import { test, expect } from '@playwright/test';
import fs from 'node:fs';

test('SVG export previews and downloads the rendered map', async ({ page }) => {
  const pageErrors: string[] = [];
  page.on('pageerror', error => pageErrors.push(String(error)));

  await page.goto('/index.html');

  // The export uses the map's current view and style, so wait until the map
  // has loaded its style and tiles.
  await page.waitForFunction(() => (window as any).map != null, null, { timeout: 30_000 });
  await page.waitForFunction(() => {
    const map = (window as any).map;
    return (typeof map.isIdle === 'function' && map.isIdle() === true)
      || (map.areTilesLoaded() === true && map.isStyleLoaded() === true);
  }, null, { timeout: 90_000 });
  await page.waitForTimeout(1_000);

  await page.locator('.svg-export-btn').click();
  await expect(page.locator('.svg-export-panel')).toBeVisible();

  // The preview finishes either with an iframe containing the SVG or with an
  // "Error: …" message in place of the loading text.
  await page.waitForFunction(() => {
    const container = document.querySelector('.preview-container');
    return container?.querySelector('iframe') != null
      || container?.querySelector('.preview-loading')?.textContent?.startsWith('Error:') === true;
  }, null, { timeout: 60_000 });

  const previewText = await page.locator('.preview-container').innerText();
  expect(previewText, 'SVG export should not fail').not.toContain('Error:');

  const warnings = await page.locator('.preview-warnings li').allTextContents();
  expect(
    warnings.filter(warning => /PMTiles|Failed to load|could not be loaded/i.test(warning)),
    'SVG export should load the map data',
  ).toEqual([]);

  const frame = page.frameLocator('.preview-container iframe');
  await expect(frame.locator('svg')).toBeVisible();
  expect(await frame.locator('svg path').count()).toBeGreaterThan(10);

  const downloadButton = page.locator('.btn-download');
  await expect(downloadButton).toBeEnabled();

  const [download] = await Promise.all([
    page.waitForEvent('download'),
    downloadButton.click(),
  ]);
  expect(download.suggestedFilename()).toBe('map-export.svg');

  const path = await download.path();
  expect(path).not.toBeNull();
  const svg = fs.readFileSync(path!, 'utf8');
  fs.mkdirSync('test-results', { recursive: true });
  fs.writeFileSync('test-results/export.svg', svg);

  expect(svg).toMatch(/^<svg\b/);
  expect(svg).toContain('viewBox=');
  expect(svg.length).toBeGreaterThan(10_000);
  expect((svg.match(/<path\b/g) ?? []).length).toBeGreaterThan(10);
  expect(pageErrors, `Uncaught page errors: ${pageErrors.join(' | ')}`).toEqual([]);
});
