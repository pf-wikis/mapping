import type { Map as MapLibreMap, StyleSpecification, VectorTileSource } from "maplibre-gl";
import { SVGExportControl } from "@versatiles/maplibre-svg-export";
import { getPmtilesProtocol } from "../pm/PmTilesProtocol";

const PMTILES_PREFIX = "pmtiles://";

/**
 * The compiler splits the PMTiles archive into numbered chunks, so the style
 * points at a logical `golarion.pmtiles` that only the app's pmtiles protocol
 * knows how to assemble. The SVG renderer does not use that protocol: it
 * fetches tiles itself. Replace the archive URL with a tile template that our
 * fetch shim can recognise and serve through the app's protocol.
 */
function styleForExport(map: MapLibreMap): StyleSpecification {
  const style = map.getStyle();
  const sources = { ...style.sources };

  for (const [id, source] of Object.entries(sources)) {
    if (source.type !== "vector" || typeof source.url !== "string" || !source.url.startsWith(PMTILES_PREFIX))
      continue;

    const archiveUrl = source.url.slice(PMTILES_PREFIX.length);
    const liveSource = map.getSource(id) as VectorTileSource | undefined;
    const { url: _url, ...rest } = source;

    sources[id] = {
      ...rest,
      tiles: [`${archiveUrl}/{z}/{x}/{y}`],
      minzoom: liveSource?.minzoom ?? source.minzoom ?? 0,
      maxzoom: liveSource?.maxzoom ?? source.maxzoom ?? 22,
      bounds: liveSource?.bounds ?? source.bounds,
      scheme: "xyz",
    };
  }

  return { ...style, sources };
}

function tileUrl(url: string, archiveUrl: string): { z: number; x: number; y: number } | undefined {
  const prefix = `${archiveUrl}/`;
  if (!url.startsWith(prefix))
    return;

  const [z, x, y, ...rest] = url.slice(prefix.length).split("/");
  if (rest.length > 0 || !/^\d+$/.test(z) || !/^\d+$/.test(x) || !/^\d+$/.test(y))
    return;

  return { z: Number(z), x: Number(x), y: Number(y) };
}

/**
 * Serves the SVG renderer's tile requests through the app's split-aware
 * pmtiles protocol. The renderer's own PMTiles reader cannot handle our
 * chunks or the archive's raw-DEFLATE tiles.
 */
function installTileFetch(archiveUrl: string): void {
  const global = globalThis as typeof globalThis & { __splitPmtilesFetch?: string };
  if (global.__splitPmtilesFetch === archiveUrl)
    return;

  const originalFetch = globalThis.fetch.bind(globalThis);
  const pmtiles = getPmtilesProtocol();

  globalThis.fetch = async (input, init) => {
    const url = typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
    if (tileUrl(url, archiveUrl)) {
      try {
        const response = await pmtiles(
          { type: "arrayBuffer", url: `${PMTILES_PREFIX}${url}` } as Parameters<typeof pmtiles>[0],
          new AbortController(),
        );
        return new Response(response.data as BodyInit, {
          headers: { "Content-Type": "application/octet-stream" },
        });
      }
      catch (error) {
        if ((error as { status?: number }).status === 404)
          return new Response(null, { status: 404 });
        throw error;
      }
    }
    return originalFetch(input, init);
  };
  global.__splitPmtilesFetch = archiveUrl;
}

export class SplitPmtilesSVGExportControl extends SVGExportControl {
  override onAdd(map: MapLibreMap): HTMLElement {
    for (const source of Object.values(map.getStyle().sources)) {
      if (source.type === "vector" && typeof source.url === "string" && source.url.startsWith(PMTILES_PREFIX)) {
        installTileFetch(source.url.slice(PMTILES_PREFIX.length));
        break;
      }
    }

    // The control reads the style from the map, so hand it a map whose
    // getStyle() returns the export-ready copy. Everything else is forwarded
    // to the real map.
    const exportMap = new Proxy(map, {
      get(target, property) {
        if (property === "getStyle")
          return () => styleForExport(target);
        const value = Reflect.get(target, property, target);
        return typeof value === "function" ? value.bind(target) : value;
      },
    });

    return super.onAdd(exportMap as MapLibreMap);
  }
}
