import occupancyData from '../../gen/hillshade-occupancy.bin?inline';
import { hillshadeMaxZoom } from '../../gen/hillshade-bounds';

const base64 = occupancyData.includes(',') ? occupancyData.slice(occupancyData.indexOf(',') + 1) : occupancyData;
const occupancy = Uint8Array.from(atob(base64), c => c.charCodeAt(0));
const tilesPerAxis = 1 << hillshadeMaxZoom;

function hasMaxZoomTile(x: number, y: number): boolean {
    if (x < 0 || y < 0 || x >= tilesPerAxis || y >= tilesPerAxis) {
        return false;
    }
    const index = y * tilesPerAxis + x;
    return (occupancy[index >> 3] & (1 << (index & 7))) !== 0;
}

/**
 * Whether this hillshade tile has terrain. Empty parent tiles are derived from
 * their max-zoom descendants, so the generated metadata only stores the
 * max-zoom bitmap.
 */
export function hasHillshadeTile(z: number, x: number, y: number): boolean {
    if (!Number.isFinite(z) || !Number.isFinite(x) || !Number.isFinite(y) || z < 0) {
        return false;
    }

    if (z > hillshadeMaxZoom) {
        const shift = z - hillshadeMaxZoom;
        x = Math.floor(x / (1 << shift));
        y = Math.floor(y / (1 << shift));
        z = hillshadeMaxZoom;
    }

    if (z === hillshadeMaxZoom) {
        return hasMaxZoomTile(x, y);
    }

    const scale = 1 << (hillshadeMaxZoom - z);
    const x0 = x * scale;
    const y0 = y * scale;
    if (x0 < 0 || y0 < 0 || x0 + scale > tilesPerAxis || y0 + scale > tilesPerAxis) {
        return false;
    }

    for (let yy = y0; yy < y0 + scale; yy++) {
        for (let xx = x0; xx < x0 + scale; xx++) {
            if (hasMaxZoomTile(xx, yy)) {
                return true;
            }
        }
    }
    return false;
}
