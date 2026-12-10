package io.github.pfwikis.layercompiler.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.pfwikis.CLIOptions;
import io.github.pfwikis.layercompiler.description.Ctx;
import io.github.pfwikis.model.Feature;
import io.github.pfwikis.model.FeatureCollection;
import io.github.pfwikis.model.Geometry;
import io.github.pfwikis.model.LngLat;
import io.github.pfwikis.model.Properties;
import io.github.pfwikis.tile.MltPmtilesCompiler;

/**
 * Compiles small synthetic layers twice through the real pipeline and asserts
 * that the second run is served from the tile-run cache and produces
 * byte-identical output.
 */
class TileRunCacheCompileTest {

	@TempDir
	Path directory;

	@Test
	void secondRunHitsCacheAndProducesIdenticalOutput() throws Exception {
		Ctx.INSTANCE.setOptions(new CLIOptions());
		CacheManager.INSTANCE.initialize(directory.resolve("cache").toFile(), false);
		try {
			var cache = new TileRunCache();
			var layers = layers("alpha", "beta");

			var out1 = directory.resolve("run1.pmtiles");
			compile(layers, out1, cache);
			assertThat(cache.getHits()).isZero();

			// Second run: identical content, fresh compiler instance.
			var cache2 = new TileRunCache();
			var out2 = directory.resolve("run2.pmtiles");
			compile(layers("alpha", "beta"), out2, cache2);
			assertThat(cache2.getHits()).isEqualTo(2);
			assertThat(cache2.getMisses()).isZero();
			assertThat(Files.readAllBytes(out2)).isEqualTo(Files.readAllBytes(out1));

			// Third run: one layer changed; only that layer re-tiles.
			var cache3 = new TileRunCache();
			var out3 = directory.resolve("run3.pmtiles");
			var changed = layers("alpha", "beta");
			changed.get("beta").getFeatures().getFirst().getProperties().setColor("green");
			compile(changed, out3, cache3);
			assertThat(cache3.getHits()).isEqualTo(1);
			assertThat(cache3.getMisses()).isEqualTo(1);
			assertThat(Files.readAllBytes(out3)).isNotEqualTo(Files.readAllBytes(out1));
		} finally {
			CacheManager.INSTANCE.initialize(null, true);
		}
	}

	private void compile(Map<String, FeatureCollection> layers, Path output, TileRunCache cache) throws Exception {
		var keys = new LinkedHashMap<String, String>();
		layers.forEach((name, layer) ->
			keys.put(name, cache.keyFor(name, io.github.pfwikis.util.Jackson.JSON.writeValueAsBytes(layer))));
		new MltPmtilesCompiler().compile(layers, 8, output, keys, cache);
	}

	private Map<String, FeatureCollection> layers(String... names) {
		var result = new LinkedHashMap<String, FeatureCollection>();
		for(var i=0;i<names.length;i++) {
			var features = new ArrayList<Feature>();
			var pointGeometry = new Geometry.Point();
			pointGeometry.setCoordinates(new LngLat(10 + i, 20 + i));
			var point = new Feature();
			point.setGeometry(pointGeometry);
			point.getProperties().setColor(i == 0 ? "red" : "blue");
			point.getProperties().setType("city");
			features.add(point);

			var line = new Feature();
			line.setGeometry(Geometry.LineString.from(List.of(
				new LngLat(5 + i, 5 + i), new LngLat(15 + i, 25 + i))));
			line.getProperties().setColor("black");
			features.add(line);

			var fc = new FeatureCollection();
			fc.setFeatures(features);
			result.put(names[i], fc);
		}
		return result;
	}
}
