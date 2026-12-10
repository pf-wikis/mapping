package io.github.pfwikis.tile;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.pfwikis.tile.TileGeometryCodec.GeometryType;

class TileRunRewriterTest {

	@TempDir
	Path tempDir;

	@Test
	void roundTripsRunAndFillFilesWithRemappedIds() throws Exception {
		// Context A produces the "cached" files, with sparse attrs ids.
		var contextA = new TileContext();
		int layerIdA = contextA.layerId("test");
		// Decoy intern for another layer so the ids of the test layer are sparse.
		contextA.attrsId(Map.of("other", "value"));
		int attrsRed = contextA.attrsId(Map.of("color", "red"));
		int attrsBlue = contextA.attrsId(Map.of("color", "blue", "size", 5));
		contextA.addFields("test", attrsRed, contextA.attrs(attrsRed));
		contextA.addFields("test", attrsBlue, contextA.attrs(attrsBlue));

		var storeDir = tempDir.resolve("store-a");
		try(var store = new TileStore(storeDir)) {
			store.add(100L, new TileStore.TileFeature(layerIdA, 0, attrsRed, GeometryType.POINT,
				new int[] {9, 12, 12}, false));
			store.add(100L, new TileStore.TileFeature(layerIdA, 1, attrsBlue, GeometryType.LINE,
				new int[] {9, 8, 8, 4, 4}, false));
			store.add(200L, new TileStore.TileFeature(layerIdA, 2, attrsRed, GeometryType.POLYGON,
				new int[0], true));
			store.addFillChunk(
				new TileStore.TileFeature(layerIdA, 2, attrsRed, GeometryType.POLYGON, new int[0], true),
				new long[] {300L, 5L});
			var runs = store.finish();

			var exported = TileRunRewriter.exportAttrs("test", contextA);
			assertThat(exported).extracting(TileLayerRunCache.AttrsEntry::id)
				.containsExactly(attrsRed, attrsBlue);

			// Context B has unrelated state, so its ids are shifted by one.
			var contextB = new TileContext();
			contextB.layerId("unrelated");
			int unrelatedAttrs = contextB.attrsId(Map.of("unrelated", "x"));
			contextB.addFields("unrelated", unrelatedAttrs, contextB.attrs(unrelatedAttrs));
			int layerIdB = contextB.layerId("test");

			var cached = new TileLayerRunCache.CachedLayer(layerIdA, exported,
				List.copyOf(runs), List.copyOf(store.fillRuns()));
			var loaded = TileRunRewriter.materialize(cached, "test", layerIdB, contextB,
				tempDir.resolve("restored"));

			// Re-interned attrs get new ids; the fields metadata is repopulated.
			int newRed = contextB.attrsId(Map.of("color", "red"));
			int newBlue = contextB.attrsId(Map.of("color", "blue", "size", 5));
			assertThat(newRed).isEqualTo(unrelatedAttrs + 1);
			assertThat(newBlue).isEqualTo(unrelatedAttrs + 2);
			assertThat(contextB.seenAttrIdsFor("test")).containsExactlyInAnyOrder(newRed, newBlue);
			assertThat(contextB.fields().get("test"))
				.containsExactlyInAnyOrder("color", "size");

			assertRunMatches(loaded.runs().getFirst(), layerIdB, newRed, newBlue);
			assertFillMatches(loaded.fillRuns().getFirst(), layerIdB, newRed);
		}
	}

	private void assertRunMatches(Path run, int layerIdB, int newRed, int newBlue) throws Exception {
		try(var reader = new TileStore.RunReader(run)) {
			assertThat(reader.advance()).isTrue();
			assertThat(reader.tileId()).isEqualTo(100L);
			var features = reader.features();
			assertThat(features).hasSize(2);
			assertThat(features.get(0).layer()).isEqualTo(layerIdB);
			assertThat(features.get(0).attrs()).isEqualTo(newRed);
			assertThat(features.get(0).order()).isEqualTo(0);
			assertThat(features.get(0).commands()).containsExactly(9, 12, 12);
			assertThat(features.get(0).fill()).isFalse();
			assertThat(features.get(1).attrs()).isEqualTo(newBlue);
			assertThat(features.get(1).order()).isEqualTo(1);
			assertThat(features.get(1).commands()).containsExactly(9, 8, 8, 4, 4);

			assertThat(reader.advance()).isTrue();
			assertThat(reader.tileId()).isEqualTo(200L);
			assertThat(reader.features().getFirst().attrs()).isEqualTo(newRed);
			assertThat(reader.features().getFirst().order()).isEqualTo(2);
			assertThat(reader.features().getFirst().fill()).isTrue();
			assertThat(reader.advance()).isFalse();
		}
	}

	private void assertFillMatches(Path fill, int layerIdB, int newRed) throws Exception {
		// Fill files are read back through the merger; assert the raw bytes instead.
		try(var in = new java.io.DataInputStream(new java.io.BufferedInputStream(
				java.nio.file.Files.newInputStream(fill)))) {
			assertThat(TileStore.readVarInt(in)).isEqualTo(layerIdB);
			assertThat(TileStore.readVarLong(in)).isEqualTo(2); // order preserved
			assertThat(TileStore.readVarInt(in)).isEqualTo(newRed);
			in.readUnsignedByte(); // type
			int length = TileStore.readVarInt(in);
			for(int i=0;i<length;i++)
				TileStore.readVarInt(in);
			int numRuns = TileStore.readVarInt(in);
			assertThat(numRuns).isEqualTo(1);
			assertThat(TileStore.readVarLong(in)).isEqualTo(300L); // start delta
			assertThat(TileStore.readVarLong(in)).isEqualTo(5L); // length
		}
	}
}
