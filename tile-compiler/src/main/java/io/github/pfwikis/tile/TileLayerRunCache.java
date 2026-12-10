package io.github.pfwikis.tile;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Persistent cache of the spill run and fill files that {@link TileStore}
 * produces per layer. Lets an unchanged layer skip the {@link FeatureTiler}
 * phase entirely: its cached files are replayed through the unchanged merge and
 * encode pipeline.
 *
 * <p>Implementations store files content-addressed and must mark every file
 * read or written with the run cache's garbage collector so untouched entries
 * are removed after a successful run.</p>
 */
public interface TileLayerRunCache {

	/** One interned attribute map of the cached layer, with its process-global id. */
	record AttrsEntry(int id, Map<String, Object> attrs) {}

	/** A cache hit: the layer's id, its attribute maps and the cached files. */
	record CachedLayer(int layerId, List<AttrsEntry> attrs, List<Path> runs, List<Path> fillRuns) {}

	/** Run and fill files rewritten for the live process's dictionaries. */
	record LoadedRuns(List<Path> runs, List<Path> fillRuns) {}

	/**
	 * Returns the cached layer, or {@code null} on a miss. Implementations must
	 * mark all returned files as touched.
	 */
	CachedLayer load(String layerName, String cacheKey);

	/**
	 * Persists a freshly tiled layer. The run and fill files are still on local
	 * disk and may be large, so implementations must stream instead of reading
	 * them into memory.
	 */
	void store(String layerName, String cacheKey, int layerId,
		List<AttrsEntry> attrs, List<Path> runs, List<Path> fillRuns);
}
