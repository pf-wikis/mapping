package io.github.pfwikis.layercompiler.cache;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import io.github.pfwikis.layercompiler.description.Ctx;
import io.github.pfwikis.tile.TileLayerRunCache;
import io.github.pfwikis.util.Jackson;
import lombok.extern.slf4j.Slf4j;

/**
 * Persistent cache of the tile run files that {@link MltPmtilesCompiler} spills
 * per layer. The key covers the compiler code and tool fingerprints plus the
 * layer's input content, so any change invalidates exactly the affected layers.
 * Run files are stored content-addressed and shared between entries; the
 * per-layer dictionary (attribute maps) is part of the entry metadata.
 */
@Slf4j
public class TileRunCache implements TileLayerRunCache {

	private static final String FORMAT = "tile-run-1";

	private final AtomicLong hits = new AtomicLong();
	private final AtomicLong misses = new AtomicLong();

	/** Cache key for a layer's input content, or {@code null} if the cache is disabled. */
	public String keyFor(String layerName, byte[] layerBytes) {
		var mgr = CacheManager.INSTANCE;
		if(!mgr.isEnabled())
			return null;
		try {
			var digest = sha256();
			updateString(digest, FORMAT);
			updateString(digest, mgr.codeHash());
			updateString(digest, mgr.toolHash());
			updateString(digest, layerName);
			updateString(digest, Integer.toString(Ctx.INSTANCE.getOptions().getMaxZoom()));
			updateString(digest, Boolean.toString(Ctx.INSTANCE.getOptions().isProdDetail()));
			updateBytes(digest, layerBytes);
			return HexFormat.of().formatHex(digest.digest());
		} catch(Exception e) {
			log.warn("Could not compute tile-run cache key for layer {}: {}", layerName, e.getMessage());
			return null;
		}
	}

	@Override
	public CachedLayer load(String layerName, String cacheKey) {
		var mgr = CacheManager.INSTANCE;
		var entry = mgr.tileRunEntryPath(cacheKey);
		if(!Files.isRegularFile(entry)) {
			misses.incrementAndGet();
			return null;
		}
		try {
			var cached = Jackson.JSON.readValue(entry.toFile(), CachedEntry.class);
			if(cached == null || !FORMAT.equals(cached.format()))
				throw new IOException("Invalid cache metadata");

			var runs = new ArrayList<Path>(cached.runs().size());
			for(var hash : cached.runs())
				runs.add(resolveBlob(mgr, hash));
			var fillRuns = new ArrayList<Path>(cached.fillRuns().size());
			for(var hash : cached.fillRuns())
				fillRuns.add(resolveBlob(mgr, hash));

			mgr.mark(entry);
			hits.incrementAndGet();
			return new CachedLayer(cached.layerId(), cached.attrs(), runs, fillRuns);
		} catch(Exception e) {
			misses.incrementAndGet();
			log.warn("Ignoring invalid tile-run cache entry for layer {}: {}", layerName, e.getMessage());
			return null;
		}
	}

	@Override
	public void store(String layerName, String cacheKey, int layerId,
		List<AttrsEntry> attrs, List<Path> runs, List<Path> fillRuns) {
		var mgr = CacheManager.INSTANCE;
		try {
			var runHashes = new ArrayList<String>(runs.size());
			for(var run : runs)
				runHashes.add(copyBlob(mgr, run));
			var fillHashes = new ArrayList<String>(fillRuns.size());
			for(var fill : fillRuns)
				fillHashes.add(copyBlob(mgr, fill));

			var cached = new CachedEntry(FORMAT, layerId, attrs, runHashes, fillHashes);
			var entry = mgr.tileRunEntryPath(cacheKey);
			mgr.writeJsonAtomically(entry, cached);
			mgr.mark(entry);
			log.debug("Stored tile-run cache entry for layer {} ({} runs, {} fill runs)",
				layerName, runHashes.size(), fillHashes.size());
		} catch(Exception e) {
			log.warn("Could not store tile-run cache entry for layer {}: {}", layerName, e.getMessage());
		}
	}

	public long getHits() {
		return hits.get();
	}

	public long getMisses() {
		return misses.get();
	}

	private Path resolveBlob(CacheManager mgr, String hash) throws IOException {
		var blob = mgr.tileRunBlobPath(hash);
		if(!Files.isRegularFile(blob))
			throw new IOException("Missing tile-run cache blob "+hash);
		mgr.mark(blob);
		return blob;
	}

	/** Copies a run file into the content-addressed blob store, streaming. */
	private String copyBlob(CacheManager mgr, Path file) throws IOException {
		var hash = HexFormat.of().formatHex(mgr.hashFile(file));
		var blob = mgr.tileRunBlobPath(hash);
		if(Files.isRegularFile(blob)) {
			mgr.mark(blob);
			return hash;
		}
		var tmp = Files.createTempFile(blob.getParent(), ".tmp-", ".blob");
		boolean moved = false;
		try {
			try(var in = Files.newInputStream(file)) {
				Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
			}
			moveAtomically(tmp, blob);
			moved = true;
		} catch(java.nio.file.FileAlreadyExistsException e) {
			// Another writer created the same content in the meantime.
		} finally {
			if(!moved)
				Files.deleteIfExists(tmp);
		}
		mgr.mark(blob);
		return hash;
	}

	private static void moveAtomically(Path from, Path to) throws IOException {
		try {
			Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
		} catch(java.nio.file.AtomicMoveNotSupportedException | java.nio.file.FileAlreadyExistsException e) {
			Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch(NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static void updateString(MessageDigest digest, String value) {
		updateBytes(digest, value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	private static void updateBytes(MessageDigest digest, byte[] bytes) {
		digest.update((byte)(bytes.length >>> 24));
		digest.update((byte)(bytes.length >>> 16));
		digest.update((byte)(bytes.length >>> 8));
		digest.update((byte)bytes.length);
		digest.update(bytes);
	}

	private record CachedEntry(
		String format,
		int layerId,
		List<TileLayerRunCache.AttrsEntry> attrs,
		List<String> runs,
		List<String> fillRuns
	) {}
}
