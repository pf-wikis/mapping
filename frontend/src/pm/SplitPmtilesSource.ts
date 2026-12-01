import { EtagMismatch, FetchSource, type RangeResponse, type Source } from 'pmtiles';
import { pmtilesChunks, pmtilesChunkSizes } from '../../gen/pmtiles-meta-golarion.ts';

type SourceFactory = (url: string) => Source;

function stripProtocol(url: string): string {
  return url.startsWith('pmtiles://') ? url.substring('pmtiles://'.length) : url;
}

function chunkIndex(starts: number[], offset: number): number {
  let lo = 0;
  let hi = starts.length - 1;
  while (lo < hi) {
    const mid = Math.ceil((lo + hi) / 2);
    if (starts[mid] <= offset)
      lo = mid;
    else
      hi = mid - 1;
  }
  return starts[lo] <= offset ? lo : -1;
}

/**
 * Makes the compiler's numbered PMTiles chunks look like the single logical
 * archive expected by the pmtiles library. Chunk names and sizes come from the
 * generated metadata in frontend/gen. PMTiles offsets are relative to the
 * archive start; here they are relative to chunk 0, and a request spanning a
 * chunk boundary is assembled from several HTTP range requests.
 */
export class SplitPmtilesSource implements Source {
  private readonly archiveUrl: string;
  private readonly factory: SourceFactory;
  private readonly starts: number[];
  private readonly totalLength: number;
  private readonly sources = new Map<string, Source>();
  private readonly etags = new Map<string, string>();

  constructor(
    url: string,
    factory: SourceFactory = archiveUrl => new FetchSource(archiveUrl),
  ) {
    this.archiveUrl = stripProtocol(url);
    this.factory = factory;
    this.starts = [0];
    for (const size of pmtilesChunkSizes) {
      this.starts.push(this.starts[this.starts.length - 1] + size);
    }
    this.totalLength = this.starts[this.starts.length - 1];
  }

  getKey(): string {
    return this.archiveUrl;
  }

  async getBytes(
    offset: number,
    length: number,
    signal?: AbortSignal,
    etag?: string,
  ): Promise<RangeResponse> {
    if (length === 0)
      return { data: new ArrayBuffer(0) };
    if (offset < 0 || offset + length > this.totalLength)
      throw new Error(`PMTiles range ${offset}-${offset + length} exceeds archive length ${this.totalLength}`);

    const data = new Uint8Array(length);
    let written = 0;
    let position = offset;
    let responseEtag: string | undefined;
    let cacheControl: string | undefined;
    let expires: string | undefined;

    while (written < length) {
      const index = chunkIndex(this.starts, position);
      if (index < 0 || index >= pmtilesChunks.length)
        throw new Error(`No PMTiles chunk contains offset ${position}`);
      const chunkUrl = this.resolveChunk(pmtilesChunks[index]);
      const chunkOffset = position - this.starts[index];
      const take = Math.min(length - written, this.starts[index + 1] - position);

      let response: RangeResponse;
      try {
        response = await this.source(chunkUrl).getBytes(
          chunkOffset,
          take,
          signal,
          this.etags.get(chunkUrl),
        );
      } catch (e) {
        if (e instanceof EtagMismatch)
          this.etags.delete(chunkUrl);
        throw e;
      }

      if (response.etag)
        this.etags.set(chunkUrl, response.etag);
      const bytes = new Uint8Array(response.data);
      if (bytes.byteLength !== take)
        throw new Error(`PMTiles chunk ${chunkUrl} returned ${bytes.byteLength} bytes instead of ${take}`);
      data.set(bytes, written);
      if (written === 0) {
        responseEtag = response.etag;
        cacheControl = response.cacheControl;
        expires = response.expires;
      }
      written += take;
      position += take;
    }

    return {
      data: data.buffer,
      etag: offset === 0 ? responseEtag : undefined,
      cacheControl,
      expires,
    };
  }

  private resolveChunk(name: string): string {
    if (/^[a-z][a-z0-9+.-]*:/i.test(name))
      return name;
    return new URL(name, this.archiveUrl).href;
  }

  private source(url: string): Source {
    let source = this.sources.get(url);
    if (source === undefined) {
      source = this.factory(url);
      this.sources.set(url, source);
    }
    return source;
  }
}
