import type { AddProtocolAction, AddProtocolResponseData } from "maplibre-gl";
import { FetchSource, PMTiles, Protocol, Source } from "pmtiles";
import { SplitPmtilesSource } from "./SplitPmtilesSource";
import style from "virtual:style";
import { CachedSource } from "./CachedPmTiles";
import { pmtilesDecompress } from "./PmTilesDecompress";

// The PMTiles protocol answers a tile that is missing from the archive with an
// empty array (or, with errorOnMissingTile, a plain Error without a status).
// MapLibre's sparse vector source only falls back to an ancestor tile when the
// request rejects with err.status === 404, so turn missing tiles into a 404.
// The error is created once: reusing it avoids allocating and capturing a stack
// for every missing tile, and MapLibre's worker transport only needs its status.
const missingTileError = Object.assign(new Error("Tile not found"), { status: 404 });

let sharedProtocol: AddProtocolAction | undefined;

/** The pmtiles protocol used by MapLibre; also used by tools that read tiles themselves. */
export function getPmtilesProtocol(): AddProtocolAction {
  sharedProtocol ??= createPmtilesProtocol();
  return sharedProtocol;
}

export function createPmtilesProtocol(): AddProtocolAction {
  let pmtilesProt = new Protocol({errorOnMissingTile: false});
  // The compiler writes the archive as numbered chunks below this URL, with
  // names and sizes generated into frontend/gen. SplitPmtilesSource assembles
  // them over HTTP; CachedSource then optionally caches the logical ranges.
  let sourceUrl: string = style.sources.golarion.url;
  let pmtilesSource: Source = new SplitPmtilesSource(
    sourceUrl,
    url => new FetchSource(url)
  );
  if(indexedDB) {
    try {
      pmtilesSource = new CachedSource(pmtilesSource);
    } catch(e) {
      console.log("Failed to initialize IndexDB cache")
      console.log(e)
    }
  }
  pmtilesProt.add(new PMTiles(pmtilesSource, undefined, pmtilesDecompress));


  return async (params, abortController) => {
    const response = await pmtilesProt.tilev4(params, abortController);
    const data = response.data as AddProtocolResponseData;
    const emptyTile = params.type === "arrayBuffer"
      && (data == null
        || (data instanceof ArrayBuffer && data.byteLength === 0)
        || (ArrayBuffer.isView(data) && data.byteLength === 0));
    if(emptyTile)
      throw missingTileError;
    return { ...response, data };
  };
}
