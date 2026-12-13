import { test, expect } from '@playwright/test';
import fs from 'node:fs';
import { colors } from '../gen/props-meta-golarion.ts';

// Background water color set by the style's background layer
// (src/ml-style/style.ts, colors.waterDeep from gen/props-meta-golarion.ts).
function hexToRgb(hex: string): { r: number; g: number; b: number } {
  const value = Number.parseInt(hex.slice(1), 16);
  return { r: (value >> 16) & 0xff, g: (value >> 8) & 0xff, b: value & 0xff };
}
const WATER_DEEP = hexToRgb(colors.waterDeep);
// Per-channel tolerance: antialiasing and compression shift colors slightly.
const TOLERANCE = 40;
// Minimum share of pixels that must differ from the water color for the map
// to count as "more than just blue". The default view (center [-7,35],
// zoom 4.5, Avistan) is majority land; 10% leaves headroom for view changes.
const MIN_NON_WATER_SHARE = 0.10;

declare global {
  interface Window {
    map: import('maplibre-gl').Map;
  }
}

test('map renders without errors and more than just blue', async ({ page }) => {
  const pageErrors: string[] = [];
  const consoleErrors: string[] = [];
  const mapErrors: string[] = [];

  page.on('pageerror', err => pageErrors.push(String(err)));
  page.on('console', msg => {
    if (msg.type() === 'error')
      consoleErrors.push(msg.text());
  });

  await page.addInitScript(() => {
    // main.ts only attaches its own console.log handler for map errors; we
    // capture them before app code runs so nothing is swallowed. The map
    // object is exposed on window in debug mode (which test mode enables).
    (window as any).__mapErrors = [];
    const attach = () => {
      const m = (window as any).map;
      if (!m) { setTimeout(attach, 10); return; }
      if ((m as any).__errHooked) return;
      (m as any).__errHooked = true;
      m.on('error', (e: any) => {
        (window as any).__mapErrors.push(String(e?.error?.message ?? e?.error ?? e));
      });
    };
    attach();
  });

  await page.goto('/index.html');

  // Wait for the MapLibre map object to appear (main.ts sets window.map in
  // debug mode). The error hook above attaches as soon as it does.
  await page.waitForFunction(() => (window as any).map != null, null, { timeout: 30_000 });

  // Wait until the map has finished loading all tiles and is idle. The `idle`
  // event is MapLibre's canonical "rendering settled" signal; `loaded()` is
  // only a snapshot and returns false while any tile is in flight. As a
  // fallback for maps where `idle` never fires (e.g. a continuous fade), also
  // poll areTilesLoaded + isStyleLoaded. Bound the whole wait at 90s.
  await page.waitForFunction(() => {
    const m = (window as any).map;
    return (typeof m.isIdle === 'function' && m.isIdle() === true)
      || (m.areTilesLoaded() === true && m.isStyleLoaded() === true);
  }, null, { timeout: 90_000 });

  // Small settle delay for label fade-in transitions (style transition
  // duration is 300ms).
  await page.waitForTimeout(1_000);

  const collectedMapErrors = await page.evaluate(() => (window as any).__mapErrors as string[]);
  mapErrors.push(...collectedMapErrors);

  // --- assertion 1: no errors anywhere ---
  expect(pageErrors, `Uncaught page errors: ${pageErrors.join(' | ')}`).toEqual([]);
  expect(consoleErrors, `Console errors: ${consoleErrors.join(' | ')}`).toEqual([]);
  expect(mapErrors, `MapLibre errors: ${mapErrors.join(' | ')}`).toEqual([]);

  // --- assertion 2: more than just the blue water background ---
  const canvas = page.locator('#map-container canvas');
  await expect(canvas).toBeVisible();
  fs.mkdirSync('test-results', { recursive: true });
  const screenshot = await canvas.screenshot();
  fs.writeFileSync('test-results/map.png', screenshot);

  const share = await page.evaluate(({ tolerance, water }) => {
    const c = document.querySelector('#map-container canvas') as HTMLCanvasElement;
    // preserveDrawingBuffer is enabled in debug/test mode (main.ts), so the
    // WebGL buffer can be read. Drawing the WebGL canvas onto a 2D canvas is
    // the most portable way to access its pixels.
    const shot = document.createElement('canvas');
    shot.width = c.width;
    shot.height = c.height;
    const ctx = shot.getContext('2d', { willReadFrequently: true })!;
    ctx.drawImage(c, 0, 0);
    const data = ctx.getImageData(0, 0, shot.width, shot.height).data;
    let different = 0;
    const total = shot.width * shot.height;
    for (let i = 0; i < data.length; i += 4) {
      if (
        Math.abs(data[i] - water.r) > tolerance ||
        Math.abs(data[i + 1] - water.g) > tolerance ||
        Math.abs(data[i + 2] - water.b) > tolerance
      ) {
        different++;
      }
    }
    return different / total;
  }, { tolerance: TOLERANCE, water: WATER_DEEP });

  expect(
    share,
    `Only ${(share * 100).toFixed(1)}% of pixels differ from the water background; expected at least ${MIN_NON_WATER_SHARE * 100}%. Screenshot saved to test-results/map.png`
  ).toBeGreaterThanOrEqual(MIN_NON_WATER_SHARE);
});
