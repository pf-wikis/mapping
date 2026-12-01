package io.github.pfwikis.tile;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.pfwikis.tile.PmtilesSplitter.SplitResult;

class PmtilesWriterSplitTest {
	@Test
	void splitsFinishedArchiveIntoConsecutiveChunks(@TempDir Path temp) throws IOException {
		var archive = temp.resolve("golarion.pmtiles");
		var data = pattern(1000);
		Files.write(archive, data);
		Files.write(archive.resolveSibling("golarion-9.pmtiles"), new byte[] { 1 });

		var result = PmtilesSplitter.split(archive, 300);

		assertThat(Files.exists(archive)).isFalse();
		assertThat(result.archive()).isEqualTo("golarion.pmtiles");
		assertThat(result.chunks()).containsExactly(
			"golarion-0.pmtiles",
			"golarion-1.pmtiles",
			"golarion-2.pmtiles",
			"golarion-3.pmtiles"
		);
		assertThat(result.sizes()).containsExactly(300L, 300L, 300L, 100L);
		assertThat(result.totalLength()).isEqualTo(data.length);
		assertThat(concatChunks(temp, result)).isEqualTo(data);
		assertThat(Files.exists(temp.resolve("golarion-9.pmtiles"))).isFalse();
	}

	@Test
	void splitsSmallArchiveIntoSingleChunk(@TempDir Path temp) throws IOException {
		var archive = temp.resolve("golarion.pmtiles");
		var data = pattern(100);
		Files.write(archive, data);
		Files.write(archive.resolveSibling("golarion-9.pmtiles"), new byte[] { 1 });

		var result = PmtilesSplitter.split(archive, 300);

		assertThat(Files.exists(archive)).isFalse();
		assertThat(result.chunks()).containsExactly("golarion-0.pmtiles");
		assertThat(result.sizes()).containsExactly(100L);
		assertThat(result.totalLength()).isEqualTo(data.length);
		assertThat(concatChunks(temp, result)).isEqualTo(data);
		assertThat(Files.exists(temp.resolve("golarion-9.pmtiles"))).isFalse();
	}

	@Test
	void writesGeneratedFrontendMetadata(@TempDir Path temp) throws IOException {
		var result = new SplitResult(
			"golarion.pmtiles",
			List.of("golarion-0.pmtiles", "golarion-1.pmtiles"),
			List.of(300L, 25L),
			325L
		);
		var metadata = temp.resolve("nested/pmtiles-meta-golarion.ts");

		PmtilesSplitter.writeTypescriptMetadata(metadata, result);

		var content = Files.readString(metadata);
		assertThat(content)
			.contains("export const pmtilesChunks = [\"golarion-0.pmtiles\",\"golarion-1.pmtiles\"] as const;")
			.contains("export const pmtilesChunkSizes = [300,25] as const;")
			.contains("export const pmtilesTotalLength = 325;");
	}

	private static byte[] pattern(int length) {
		var data = new byte[length];
		for(int i=0; i<data.length; i++)
			data[i] = (byte)(i % 251);
		return data;
	}

	private static byte[] concatChunks(Path dir, SplitResult result) throws IOException {
		var output = new ByteArrayOutputStream();
		for(String name : result.chunks())
			output.writeBytes(Files.readAllBytes(dir.resolve(name)));
		return output.toByteArray();
	}
}
