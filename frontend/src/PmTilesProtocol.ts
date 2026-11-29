import type { AddProtocolAction, AddProtocolResponseData } from "maplibre-gl";
import type { Protocol } from "pmtiles";

// The PMTiles protocol answers a tile that is missing from the archive with an
// empty array (or, with errorOnMissingTile, a plain Error without a status).
// MapLibre's sparse vector source only falls back to an ancestor tile when the
// request rejects with err.status === 404, so turn missing tiles into a 404.
// The error is created once: reusing it avoids allocating and capturing a stack
// for every missing tile, and MapLibre's worker transport only needs its status.
const missingTileError = Object.assign(new Error("Tile not found"), { status: 404 });

export function createPmtilesProtocol(protocol: Protocol): AddProtocolAction {
  return async (params, abortController) => {
    const response = await protocol.tilev4(params, abortController);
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
