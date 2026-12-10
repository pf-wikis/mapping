package io.github.pfwikis.layercompiler.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.pfwikis.CLIOptions;
import io.github.pfwikis.layercompiler.description.Ctx;
import io.github.pfwikis.tile.TileLayerRunCache;

class TileRunCacheTest {

	@Test
	void storesLoadsAndSweepsUnusedFiles(@TempDir Path directory) throws Exception {
		Ctx.INSTANCE.setOptions(new CLIOptions());
		CacheManager.INSTANCE.initialize(directory.toFile(), false);
		try {
			var cache = new TileRunCache();
			var key = cache.keyFor("test", new byte[] {1, 2, 3});
			assertThat(key).isNotBlank();

			var runFile = Files.createTempFile(directory, "run-", ".bin");
			Files.write(runFile, new byte[] {9, 8, 7});
			var attrs = List.of(new TileLayerRunCache.AttrsEntry(0, Map.of("color", "red")));

			cache.store("test", key, 2, attrs, List.of(runFile), List.of());

			var entry = directory.resolve("tile-run-entries").resolve(key+".json");
			assertThat(entry).exists();
			assertThat(directory.resolve("tile-runs")).isNotEmptyDirectory();

			var loaded = cache.load("test", key);
			assertThat(loaded).isNotNull();
			assertThat(loaded.layerId()).isEqualTo(2);
			assertThat(loaded.attrs()).isEqualTo(attrs);
			assertThat(loaded.runs()).hasSize(1);
			assertThat(Files.readAllBytes(loaded.runs().getFirst())).containsExactly(9, 8, 7);
			assertThat(loaded.fillRuns()).isEmpty();
			assertThat(cache.getHits()).isEqualTo(1);

			// Stale entries and blobs are swept; touched files survive.
			Files.writeString(directory.resolve("tile-run-entries").resolve("stale.json"), "{}");
			Files.write(directory.resolve("tile-runs").resolve("stale.bin"), new byte[] {1});
			CacheManager.INSTANCE.sweep();

			assertThat(directory.resolve("tile-run-entries").resolve("stale.json")).doesNotExist();
			assertThat(directory.resolve("tile-runs").resolve("stale.bin")).doesNotExist();
			assertThat(entry).exists();
			assertThat(loaded.runs().getFirst()).exists();
		} finally {
			CacheManager.INSTANCE.initialize(null, true);
		}
	}

	@Test
	void keysAreDeterministicAndContentSensitive(@TempDir Path directory) throws Exception {
		Ctx.INSTANCE.setOptions(new CLIOptions());
		CacheManager.INSTANCE.initialize(directory.toFile(), false);
		try {
			var cache = new TileRunCache();
			assertThat(cache.keyFor("a", new byte[] {1}))
				.isEqualTo(cache.keyFor("a", new byte[] {1}))
				.isNotEqualTo(cache.keyFor("a", new byte[] {2}))
				.isNotEqualTo(cache.keyFor("b", new byte[] {1}));
		} finally {
			CacheManager.INSTANCE.initialize(null, true);
		}
	}

	@Test
	void disabledCacheHasNoKeysAndStoresNothing(@TempDir Path directory) throws Exception {
		Ctx.INSTANCE.setOptions(new CLIOptions());
		CacheManager.INSTANCE.initialize(directory.toFile(), true);
		try {
			var cache = new TileRunCache();
			assertThat(cache.keyFor("test", new byte[] {1})).isNull();

			cache.store("test", "ignored", 0, List.of(), List.of(), List.of());
			assertThat(directory).isEmptyDirectory();
		} finally {
			CacheManager.INSTANCE.initialize(null, true);
		}
	}
}
